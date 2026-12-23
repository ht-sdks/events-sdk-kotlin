package com.hightouch.analytics.kotlin.push.e2e

import androidx.test.platform.app.InstrumentationRegistry
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as JwtReason
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as LinkState
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Consent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/**
 * One process per install/launch. The desktop runner owns the catalog, controls the gateway
 * and can kill this process between two requests. No application component accepts commands.
 * Never put JWTs, write keys or FCM tokens in instrumentation arguments, assertions or logs.
 */
@OptIn(InternalHightouchApi::class)
class MobileCatalogTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private lateinit var analytics: com.hightouch.analytics.kotlin.core.Analytics
    private val versions = mutableMapOf<String, HightouchPushConsentVersion>()
    private val refresh = AtomicReference<Pair<String, String>?>(null)
    private val requested = AtomicReference<String>()
    private val failure = AtomicReference<String>()
    private val auth = object : HightouchPushAuthHandler {
        override fun onJwtRequested(
            userId: String,
            reason: JwtReason,
            callback: HightouchPushJwtCallback,
        ) {
            requested.set(reason.controllerLabel())
            callback.onJwt(refresh.getAndSet(null)?.takeIf { it.first == userId }?.second)
        }

        override fun onAuthenticationFailed(failure: HightouchPushAuthFailure) {
            this@MobileCatalogTest.failure.set(failure.error.code)
        }
    }

    @Test
    fun runCatalog() {
        val session = InstrumentationRegistry.getArguments().getString("session")
        assumeNotNull(session)
        require(session!!.matches(Regex("[a-f0-9-]{36}")))
        val url = URL("http://localhost:9779/$session")
        runBlocking {
            var reply = JSONObject().put("pid", android.os.Process.myPid())
            while (true) {
                val command = exchange(url, reply)
                when (command.getString("op")) {
                    "finish" -> break
                    "ping" -> reply = JSONObject()
                    else -> reply = execute(command)
                }
            }
        }
    }

    private fun exchange(url: URL, message: JSONObject): JSONObject {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = message.toString().toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun initialize(c: JSONObject) {
        val config = HightouchPushConfig.Builder(c.getString("appId"), HightouchMobileRegion.AWS_US_EAST_1)
            .setMobileBaseUrlOverride(c.getString("baseUrl"))
            .setAuthHandler(auth)
            .build()
        instrumentation.runOnMainSync {
            analytics = Analytics(c.getString("writeKey"), context) {
                apiHost = "localhost:7777/v1"
                flushAt = 1
            }
            analytics.enabled = c.optBoolean("enabled", true)
            HightouchPush.initialize(analytics, config)
            if (c.optBoolean("cancel")) HightouchPush.logout()
        }
    }

    private fun JwtReason.controllerLabel(): String = when (this) {
        JwtReason.Initial -> "Initial"
        JwtReason.Expiring -> "Expiring"
        is JwtReason.Rejected -> "Rejected"
    }

    private fun Deletion.controllerLabel(): String = when (this) {
        Deletion.NotRequested -> "NotRequested"
        Deletion.Pending -> "Pending"
        Deletion.Confirmed -> "Confirmed"
        Deletion.NoServerRecord -> "NoServerRecord"
        is Deletion.Failed -> "Failed"
        is Deletion.Unavailable -> "Unavailable"
    }

    private fun JSONObject.putLinkState(state: LinkState) {
        when (state) {
            is LinkState.Unavailable -> put("state", "Unavailable")
            LinkState.RegistrationRequired -> put("state", "RegistrationRequired")
            LinkState.Guest -> put("state", "Guest")
            LinkState.Unlinking -> put("state", "Unlinking")
            is LinkState.Pending -> put("state", "Pending")
            is LinkState.Linked -> put("state", "Linked").put("linkVerified", state.verified)
        }
    }

    private fun JSONObject.putIdentify(value: Identify) {
        when (value) {
            is Identify.Linked -> put("result", "Linked")
                .put("verified", value.verified).put("warning", value.warning?.code)
            // Only linkVerified describes the existing link; this call verified nothing.
            Identify.ReusedLink -> put("result", "ReusedLink")
            Identify.RegistrationRequired -> put("result", "RegistrationRequired")
            is Identify.AuthenticationFailed -> put("result", "AuthenticationFailed").put("code", value.error.code)
            is Identify.Deferred -> put("result", "Deferred").put("reason", value.reason)
            Identify.Superseded -> put("result", "Superseded")
            is Identify.Unavailable -> put("result", "Unavailable").put("reason", value.reason.name)
        }
    }

    private fun JSONObject.putConsent(value: Consent, save: String) {
        fun subscription(label: String, snapshot: HightouchPushSubscription) {
            versions[save] = snapshot.version
            put("result", label).put("status", snapshot.status.name).put("source", snapshot.source.name)
        }
        when (value) {
            is Consent.Loaded -> subscription("Loaded", value.subscription)
            is Consent.Prepared -> {
                versions[save] = value.version
                put("result", "Prepared")
            }
            is Consent.Saved -> subscription("Saved", value.subscription)
            is Consent.SavedUnverified -> put("result", "SavedUnverified").put("warning", value.warning?.code)
            is Consent.NeedsVersion -> put("result", "NeedsVersion").put("reason", value.reason.name)
            Consent.StaleConsent -> put("result", "StaleConsent")
            is Consent.Indeterminate -> put("result", "Indeterminate")
            Consent.NotGuest -> put("result", "NotGuest")
            is Consent.AuthenticationFailed -> put("result", "AuthenticationFailed").put("code", value.error.code)
            is Consent.Unavailable -> put("result", "Unavailable").put("reason", value.reason.name)
            is Consent.Deferred -> put("result", "Deferred").put("reason", value.reason)
            is Consent.Rejected -> put("result", "Rejected").put("code", value.code)
            Consent.Superseded -> put("result", "Superseded")
        }
    }

    private suspend fun execute(c: JSONObject): JSONObject {
        val result = JSONObject()
        val user = c.optString("user")
        val topic = c.optString("topic")
        val jwt = if (c.has("jwt")) c.getString("jwt") else null
        val version = versions[c.optString("slot", "current")]
        fun choice() = HightouchPushSubscriptionStatus.valueOf(c.getString("choice"))
        fun consent(value: Consent) = result.putConsent(value, c.optString("save", "current"))

        when (c.getString("op")) {
            "init" -> {
                initialize(c)
                if (analytics.enabled) result.put("health", HightouchPush.mobileHealthCheck())
            }
            "enabled" -> analytics.enabled = c.getBoolean("value")
            "collection" -> HightouchPush.setDataCollectionEnabled(c.getBoolean("value"))
            "register" -> HightouchPush.register(c.getString("token"))
            "permission" -> HightouchPush.refreshNotificationPermission()
            "signIn" -> HightouchPush.identify(user)
            "identify" -> {
                if (c.has("refresh")) refresh.set(user to c.getString("refresh"))
                result.putIdentify(HightouchPush.identify(user, jwt = jwt))
            }
            "setJwt" -> HightouchPush.setJwt(user, requireNotNull(jwt))
            "logout" -> HightouchPush.logout()
            "wipe" -> HightouchPush.wipeData()
            "guestRead" -> consent(HightouchPush.getGuestSubscription(topic))
            "guestWrite" -> consent(HightouchPush.updateGuestSubscription(topic, choice(), version))
            "importVersion" -> versions[c.optString("save", "current")] =
                HightouchPushConsentVersion.fromExternal(c.getString("consentVersion"))
            "read" -> consent(HightouchPush.getSubscription(user, topic, jwt))
            "prepare" -> consent(HightouchPush.prepareSubscriptionUpdate(user, topic, jwt))
            "write" -> consent(HightouchPush.updateSubscription(user, topic, choice(), version, jwt))
            "track" -> {
                val properties = Json.parseToJsonElement(c.getJSONObject("properties").toString()).jsonObject
                analytics.track(c.getString("event"), properties)
                analytics.flush()
            }
            "status" -> Unit
            else -> error("Unknown catalog operation")
        }
        result.putLinkState(HightouchPush.linkState)
        result.put("user", HightouchPush.userId)
        result.put("enabled", analytics.enabled)
        result.put("collection", HightouchPush.isDataCollectionEnabled)
        result.put("deletion", HightouchPush.dataDeletionStatus.controllerLabel())
        result.put("requested", requested.get()).put("failure", failure.get())
        result.put("diagnostics", JSONObject(HightouchPush.mobileDiagnostics))
        return result
    }
}
