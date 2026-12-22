package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure
import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtCallback
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ConsentFixture(scope: CoroutineScope) : ConsentHost, HightouchPushAuthHandler {
    val topic = "abcdeabc-0000-0000-0000-000000000000"
    val credential = InstallationCredential("12345678-1234-4234-8234-123456789012", ByteArray(32), "gen", 1)
    var state = ConsentSnapshot(
        MobileEnvironment("12345678-1234-4234-8234-123456789012", "https://api.hightouch.com/v1/mobile"),
        engineGeneration = 1, identityEpoch = 2, installationGeneration = "gen",
        credential = credential, guestLinkVersion = 8_000_000_001L,
    )
    var now = 100_000L
    var handler: HightouchPushAuthHandler? = this
    val reports = mutableListOf<String>()
    val failures = mutableListOf<HightouchPushAuthFailure>()
    val requests = mutableListOf<MobileRequest>()
    val pools = mutableListOf<Boolean>()
    val subjects = mutableListOf<String>()
    val reasons = mutableListOf<HightouchPushJwtRequestReason>()
    val callbacks = mutableListOf<HightouchPushJwtCallback>()
    var answer: (HightouchPushJwtCallback) -> Unit = { it.onJwt(null) }
    var post: (() -> Unit) -> Unit = { it() }
    val cache = JwtCache(this, { now }, scope, { post(it) }, { handler }, reports::add)
    val consent = ConsentCoordinator(this, scope, cache)
    val slot = Mutex()
    var atSlot: suspend () -> Unit = {}
    var onWait: suspend (Boolean) -> Unit = {}
    var respond: suspend (MobileRequest) -> MobileResponse = { success(it) }

    fun session() {
        state = state.copy(userId = "U", sessionId = "session", guestLinkVersion = null, linkPending = true)
    }

    override fun consentSnapshot() = state
    override suspend fun awaitConsentReady(guest: Boolean) = onWait(guest)

    override suspend fun sendConsent(request: MobileRequest, safety: Boolean, beforeSend: () -> Boolean) =
        slot.withLock {
            atSlot()
            if (!beforeSend()) return@withLock null
            requests.add(request)
            pools.add(safety)
            respond(request)
        }

    fun success(request: MobileRequest): MobileResponse {
        val body = requireNotNull(request.body?.jsonObjectOrNull())
        val prepare = body.flag("intentOnly") == true
        val outcome = if (prepare) "accepted" else "applied"
        val status = body.text("consentStatus") ?: "subscribed"
        val fields = when {
            prepare -> ""
            request.operation == Operation.GUEST_READ -> ""","topicId":"$topic","consentStatus":"unsubscribed","source":"default""""
            else -> ""","topicId":"$topic","consentStatus":"$status","source":"explicit""""
        }
        return MobileResponse.decode(
            request, 200,
            """{"requestId":"r","outcome":"$outcome","data":{"consentVersion":"v${requests.size}"$fields}}""",
        )
    }

    override fun onJwtRequested(userId: String, reason: HightouchPushJwtRequestReason, callback: HightouchPushJwtCallback) {
        subjects.add(userId)
        reasons.add(reason)
        callbacks.add(callback)
        answer(callback)
    }

    override fun onAuthenticationFailed(failure: HightouchPushAuthFailure) {
        failures.add(failure)
    }
}
