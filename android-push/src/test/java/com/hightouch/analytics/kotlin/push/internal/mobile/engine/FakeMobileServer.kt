package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileBodies
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileTransport
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An independent model of the Mobile API, not a sequence of canned successful responses.
 * A Call belongs to the server after dispatch. In particular neither cancellation nor
 * throwing away a test dispatcher rolls back a commit or prevents a later commit.
 */
internal class FakeMobileServer(
    private val cuts: CrashPoints,
    private val time: () -> Long,
    private val beforeSend: (MobileRequest, JsonObject) -> Unit,
) : MobileTransport {
    enum class Policy { OFF, WARN, ENFORCE }

    class Device(val credential: InstallationCredential, var token: String) {
        var seq = 1L
        var tokenVersion = 1L
        var linkVersion = 0L
        var provider = "active"
        var user: String? = null
        var intent: String? = null
        var link: String? = null
        var verified = false
        var revoked = false
        val cancelled = mutableSetOf<String>()
        val choices = mutableMapOf<String, Choice>()
        val state get() = when {
            link != null -> "linked"
            intent != null -> "link_pending"
            else -> "guest"
        }

        fun rotate(value: String) {
            if (value != token) {
                tokenVersion++
                token = value
                provider = "active"
            }
            seq++
        }

        fun identity(newIntent: String?, newLink: String?, subject: String?, verified: Boolean) {
            intent = newIntent
            link = newLink
            user = subject
            this.verified = verified
            choices.clear()
            linkVersion++
            seq++
        }
    }

    class Choice {
        var version = UUID.randomUUID().toString()
        var status = "subscribed"
        var writes = 0
        fun change(value: String) {
            status = value
            version = UUID.randomUUID().toString()
            writes++
        }
    }

    class Call(val request: MobileRequest, val fields: JsonObject, val at: Long) {
        val op get() = request.operation
        val key get() = request.idempotencyKey
        val deviceId get() = request.credential?.deviceId
        val digest = run {
            // An omitted flag and explicit false are the same registration.
            val body = if (op == REGISTER && fields.flag("startLinkIntent") == false) {
                JsonObject(fields - "startLinkIntent")
            } else fields
            MobileHash.sha256(listOf(op, body, deviceId, request.linkVersion, request.cancelIntent).joinToString("\n"))
        }
        var answer: MobileResponse? = null
        var delivered: MobileResponse? = null
        val release = CompletableDeferred<Unit>()
        var rejection: MobileResponse? = null
        var held = false
        var drop = false
        override fun toString() = "$op@$at"
    }

    private class Receipt(val call: Call, val at: Long, val effect: String)
    private class Fault(val reject: MobileResponse? = null, val hold: Boolean = false, val drop: Boolean = false)
    private val faults = mutableMapOf<Operation, ArrayDeque<Fault>>()
    private val receipts = mutableMapOf<Pair<String, String>, Receipt>()
    private val profiles = mutableMapOf<Pair<String, String>, Choice>()
    private val devices = mutableMapOf<String, Device>()
    val calls = mutableListOf<Call>()
    val expired = mutableSetOf<String>()
    var policy = Policy.ENFORCE

    fun device(id: String) = devices.getValue(id)
    fun profile(id: String, topic: String) = profiles.getOrPut(id to topic) { Choice() }
    fun calls(op: Operation) = calls.filter { it.op == op }
    fun reject(op: Operation, status: Int, code: String, seconds: Long? = null, count: Int = 1) {
        repeat(count) {
            queue(op, Fault(reject = MobileResponse(status, code, retryAfterSeconds = seconds)))
        }
    }

    fun hold(op: Operation) = queue(op, Fault(hold = true))
    fun drop(op: Operation) = queue(op, Fault(drop = true))
    private fun queue(op: Operation, fault: Fault) {
        faults.getOrPut(op) { ArrayDeque() }.addLast(fault)
    }

    override suspend fun send(request: MobileRequest): MobileResponse {
        val call = cuts.step("dispatch ${request.operation}") {
            val fields = if (request.operation.method == "DELETE") {
                check(request.body == null && request.linkVersion != null)
                JsonObject(emptyMap())
            } else MobileBodies.parse(request.operation, checkNotNull(request.body))
            check(request.operation.profile == (request.credential == null))
            check(request.jwt == null || request.operation == LINK || request.operation.profile)
            check(request.cancelIntent == null || request.operation == UNLINK)
            check(request.operation.requiresKey == (request.idempotencyKey != null))
            request.idempotencyKey?.let { check(MobileValidation.lowercaseUuid(it)) }
            request.jwt?.let { check(MobileValidation.jwt(it)) }
            request.credential?.let {
                if (request.body != null) check(it.deviceId == fields.text("deviceId"))
            }
            beforeSend(request, fields)
            check(calls.size < 80) { "Request loop: $calls" }
            val fault = faults[request.operation]?.removeFirstOrNull()
            Call(request, fields, time()).also {
                it.held = fault?.hold == true
                it.drop = fault?.drop == true
                it.rejection = fault?.reject
                calls += it
            }
        }
        if (call.held) call.release.await()
        val answer = commit(call)
        return cuts.step("deliver ${call.op}") {
            (if (call.drop) MobileResponse(0) else answer).also { call.delivered = it }
        }
    }

    /** Commit even if the coroutine waiting for release no longer exists. */
    fun complete(call: Call): MobileResponse {
        val result = commit(call)
        call.release.complete(Unit)
        return result
    }

    private fun commit(call: Call): MobileResponse =
        call.answer ?: cuts.step("commit ${call.op}") {
            (call.rejection ?: execute(call)).also { call.answer = it }
        }

    private fun execute(call: Call): MobileResponse = with(call) {
        val subject = fields.text(if (op == LINK) "userId" else "profileId")
        val fullRead = op == PROFILE_READ && fields.flag("intentOnly") != true
        val verify = fullRead || policy != Policy.OFF
        val error = when {
            subject == null || !verify -> null
            request.jwt == null -> "jwt_missing"
            request.jwt != jwt(subject) -> "jwt_subject_mismatch"
            request.jwt in expired -> "jwt_expired"
            else -> null
        }
        // Authorization precedes receipt lookup, including on an otherwise exact replay.
        if (error != null && (fullRead || policy == Policy.ENFORCE)) {
            return failure(if (error == "jwt_subject_mismatch") 403 else 401, error)
        }
        val verified = verify && error == null
        if (op.profile) return consent(null, verified, error)
        val credential = checkNotNull(request.credential)
        val id = credential.deviceId
        val existing = devices[id]
        if (existing != null && !existing.credential.secret.contentEquals(credential.secret)) {
            return failure(401, "installation_invalid")
        }
        val probeKey = key ?: fields.text("requestId")
        val receipt = probeKey?.let { receipts[id to it] }?.takeIf {
            time() - it.at < if (it.call.op == WIPE) 30 * DAY else DAY
        }
        if (op == WIPE && receipt?.call?.op == WIPE && digest == receipt.call.digest) {
            return revoked("duplicate")
        }
        if (existing?.revoked == true || existing == null && op != REGISTER) {
            return failure(401, "installation_invalid")
        }
        if (op == STATE) return snapshot(checkNotNull(existing), receipt, "unchanged")
        if (receipt != null) {
            if (receipt.call.digest != digest) return failure(409, "idempotency_conflict")
            return snapshot(checkNotNull(existing), receipt, "duplicate", error)
        }
        val token = fields.text("token")
        val owner = devices.values.firstOrNull { !it.revoked && it.token == token && it !== existing }
        val device = existing ?: Device(credential, checkNotNull(token))
        if ((request.linkVersion ?: fields.version("expectedLinkVersion") ?: device.linkVersion) != device.linkVersion) {
            return failure(409, "stale_link")
        }
        var noop = false
        when (op) {
            REGISTER -> {
                if (existing != null) return failure(409, "device_occupied")
                if (owner != null) {
                    owner.revoked = true
                    device.provider = owner.provider
                }
                // Registration creates the intent at version zero; it is not a separate hold.
                if (fields.flag("startLinkIntent") == true) device.intent = checkNotNull(key)
                devices[id] = device
            }
            TOKEN -> {
                if (device.tokenVersion != fields.version("expectedTokenVersion")) return failure(409, "stale_token")
                if (owner != null) return failure(409, "token_occupied")
                device.rotate(checkNotNull(token))
            }
            LINK_INTENT -> {
                if (key in device.cancelled) return failure(409, "stale_link")
                device.identity(key, null, null, false)
            }
            LINK -> {
                if (device.state != "link_pending" || fields.text("intentRequestId") != device.intent) {
                    return failure(409, "stale_link")
                }
                device.identity(device.intent, key, subject, verified)
            }
            UNLINK -> {
                val cancel = request.cancelIntent
                if (device.state == "guest") {
                    if (cancel != null && cancel !in device.cancelled && device.cancelled.size >= 1024) {
                        return failure(409, "guest_unavailable")
                    }
                    noop = true
                } else {
                    if ((cancel != null || device.state == "link_pending") && cancel != device.intent) {
                        return failure(409, "stale_link")
                    }
                    device.identity(null, null, null, false)
                }
                if (cancel != null) device.cancelled += cancel
            }
            WIPE -> device.revoked = true
            GUEST_READ, GUEST_UPDATE -> {
                if (device.state != "guest") return failure(409, "stale_link")
                return consent(device, true, null)
            }
            else -> error("Unexpected operation $op")
        }
        val saved = Receipt(call, time(), if (noop) "noop" else "applied")
        receipts[id to checkNotNull(key)] = saved
        if (op == WIPE) return revoked("applied")
        return snapshot(device, saved, if (noop) "unchanged" else if (error != null) "warning" else "applied", error)
    }

    private fun Call.consent(device: Device?, verified: Boolean, warning: String?): MobileResponse {
        val topic = checkNotNull(fields.text("topicId"))
        val choice = device?.choices?.getOrPut(topic) { Choice() }
            ?: profile(checkNotNull(fields.text("profileId")), topic)
        if (fields.flag("intentOnly") == true) {
            return success("accepted", buildJsonObject { put("consentVersion", choice.version) }, warning)
        }
        val status = fields.text("consentStatus")
        val unchanged = status == null || status == choice.status
        if (status != null) {
            if (fields.text("expectedConsentVersion") != choice.version) return failure(409, "stale_consent")
            choice.change(status)
            if (!verified) return success("accepted", JsonObject(emptyMap()), warning)
        }
        return success(if (unchanged) "unchanged" else "applied", buildJsonObject {
            put("topicId", topic)
            put("consentVersion", choice.version)
            put("consentStatus", choice.status)
            put("source", if (choice.writes == 0) "default" else "explicit")
        })
    }

    private fun Call.snapshot(device: Device, receipt: Receipt?, outcome: String, warning: String? = null) =
        success(outcome, buildJsonObject {
            put("deviceId", device.credential.deviceId)
            put("linkVersion", device.linkVersion)
            put("tokenVersion", device.tokenVersion)
            put("stateSeq", device.seq)
            put("linkState", device.state)
            put("providerStatus", device.provider)
            put("linkVerified", device.verified)
            device.intent?.let { put("intentRequestId", it) }
            device.link?.let { put("linkRequestId", it) }
            if (receipt != null) {
                put("requestId", receipt.call.key)
                put("outcome", receipt.effect)
            }
        }, warning)

    private fun Call.revoked(outcome: String) = success(outcome, buildJsonObject { put("revoked", true) })

    private fun Call.success(outcome: String, data: JsonObject, warning: String? = null): MobileResponse {
        val envelope = buildJsonObject {
            put("requestId", key ?: UUID.randomUUID().toString())
            put("outcome", outcome)
            put("data", data)
            if (warning != null) put("warning", warning)
        }
        return MobileResponse.decode(request, 200, envelope.toString()).also {
            check(it.success) { "Invalid fake response for $op" }
        }
    }

    private fun Call.failure(status: Int, code: String) =
        MobileResponse.decode(request, status, """{"code":"$code"}""")

    companion object {
        const val DAY = 86_400_000L
        fun jwt(subject: String) = "header.$subject.signature"
    }
}
