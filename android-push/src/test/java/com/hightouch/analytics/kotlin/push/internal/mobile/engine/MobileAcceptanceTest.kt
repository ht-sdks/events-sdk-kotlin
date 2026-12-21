package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Disposition
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushInstallationResetReason as Reset
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as Link
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.*
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolver
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.DAY
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Policy
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.ROTATED
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.ORIGINAL
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.TOPIC
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InaccessibleReason
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentKey
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MobileAcceptanceTest {
    private fun handset(script: MobileAcceptanceHarness.() -> Unit) {
        MobileAcceptanceHarness().apply { script(); finish() }
    }

    private fun MobileAcceptanceHarness.assertCredentialLostReset() {
        // Death may discard a posted notification, but must not deliver it twice.
        if (!cuts.crashed || resets.isNotEmpty()) assertEquals(listOf(Reset.CREDENTIAL_LOST), resets)
    }

    /** Discover actual effects, then cut both sides of each. Each run has a fresh server and
     * disk; within that run they survive death. No assertion on the terminal state is skipped. */
    private fun sweep(
        prepare: MobileAcceptanceHarness.() -> Unit = {},
        script: MobileAcceptanceHarness.() -> Unit,
    ) {
        // Some starting conditions (external corruption, an already dispatched request)
        // must exist before the first cut. Recreate those fixtures for every run.
        val reference = MobileAcceptanceHarness().apply(prepare)
        val first = reference.cuts.trace.size
        val baseline = reference.apply { script(); finish() }.cuts.trace
        check(baseline.size > first && baseline.size % 2 == 0)
        for (target in first until baseline.size) {
            val effect = baseline[target]
            val phone = MobileAcceptanceHarness(target)
            try {
                phone.prepare()
                check(phone.cuts.trace.size == first)
                phone.script()
                phone.finish()
                check(phone.cuts.crashed && phone.cuts.trace.take(target + 1) == baseline.take(target + 1))
            } catch (t: Throwable) {
                throw AssertionError("Crash #$target $effect, calls=${phone.calls}, trace=${phone.cuts.trace.takeLast(8)}", t)
            }
        }
    }

    @Test fun `a signed-in first registration goes directly to link`() = handset {
        providerToken = null
        start()
        turn { identify("A") }
        turn { rotate() }
        assertEquals(Link.Linked("A", true), state.linkState)
        val registration = server.calls(REGISTER).single()
        assertEquals(true, registration.fields.flag("startLinkIntent"))
        assertTrue(server.calls(LINK_INTENT).isEmpty())
        assertEquals(registration.key, server.calls(LINK).single().fields.text("intentRequestId"))
    }

    @Test fun `first mint, link, rotate, switch and logout survive every cut`() = sweep {
        start()
        turn { identify("A") }
        assertEquals(Link.Linked("A", true), state.linkState)
        turn { rotate() }
        turn { identify("B") }
        assertEquals("B", device.user)
        assertEquals(ROTATED, device.token)
        assertNotNull(state.inboxFence)
        turn { logout() }
        advance(60_000)
        assertEquals(Link.Guest, state.linkState)
        assertEquals("guest", device.state)
        assertNull(state.inboxFence)
        assertEquals(1, calls.mapNotNull { it.deviceId }.distinct().size)
    }

    @Test fun `missing JWT parks only the link - heartbeat, unsubscribe and B still run`() = handset {
        answer = { null }
        start()
        assertEquals(Identify.AuthenticationFailed(JwtError.MISSING), result(identify("A", null)))
        assertEquals(Link.Pending("A", JwtError.MISSING), state.linkState)
        val version = (result(consent("A", prepare = true)) as Subscription.Prepared).version
        assertTrue(result(consent("A", status = UNSUBSCRIBED, version = version)) is Subscription.Saved)
        advance(DAY)
        turn { engine.wake() }
        assertEquals(1, server.calls(TOKEN).size)
        assertEquals(1, server.calls(LINK).size)
        assertEquals(Identify.Linked(true), result(identify("B")))
        assertEquals("B", device.user)
    }

    @Test fun `parked link cannot obstruct logout or wipe across crashes`() = sweep {
        answer = { null }
        start()
        turn { identify("A", null) }
        assertEquals(Link.Pending("A", JwtError.MISSING), state.linkState)
        turn { logout() }
        assertEquals("guest", device.state)
        turn { identify("B", null) }
        turn { wipe() }
        advance(600_000)
        assertEquals(Deletion.Confirmed, state.deletion)
        assertTrue(device.revoked)
        assertFalse(collecting)
    }

    @Test fun `timeout followed by logout never replays the old link`() = sweep(prepare = {
        start()
        server.reject(LINK, 408, "timeout")
        assertEquals(Identify.Deferred("retry"), result(identify("A")))
    }) {
        turn { logout() }
        advance(120_000)
        assertEquals(1, server.calls(LINK).size)
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
    }

    @Test fun `uncertain link and later logout converge after process replacement`() = sweep {
        start()
        server.drop(LINK)
        turn { identify("A") }
        turn { logout() }
        advance(120_000)
        assertEquals(Link.Guest, state.linkState)
        assertEquals("guest", device.state)
        assertTrue(record.outstanding.isEmpty())
        assertNull(state.session)
    }

    @Test fun `guest cancel suppresses even an intent that commits after process replacement`() = sweep(prepare = {
        start()
        server.hold(LINK_INTENT)
        turn { identify("A") }
        logout()
    }) {
        val late = server.calls(LINK_INTENT).single()
        start()
        val cancels = server.calls(UNLINK)
        assertEquals(listOf(late.key), cancels.map { it.request.cancelIntent }.distinct())
        assertEquals(1, cancels.count { it.answer?.outcome == "unchanged" })
        assertTrue(cancels.all { it.answer?.data?.text("outcome") == "noop" })
        turn { assertEquals("stale_link", server.complete(late).code) }
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
    }

    @Test fun `intent winning the guest cancel race forces probe and new DELETE version`() = handset {
        start()
        server.hold(LINK_INTENT)
        turn { identify("A") }
        val intent = server.calls(LINK_INTENT).single()
        server.hold(UNLINK)
        turn { logout() }
        val cancel = server.calls(UNLINK).single()
        assertEquals(intent.key, cancel.request.cancelIntent)
        assertTrue(server.complete(intent).success)
        assertEquals("stale_link", server.complete(cancel).code)
        drain()
        advance(60_000)
        val deletes = server.calls(UNLINK)
        assertEquals(listOf(0L, 1L), deletes.map { it.request.linkVersion })
        assertNotEquals(cancel.key, deletes.last().key)
        assertEquals(listOf(STATE, UNLINK), calls.takeLast(2).map { it.op })
        assertEquals("guest", device.state)
    }

    @Test fun `link receipt beats expiry after a lost response`() = sweep(prepare = {
        start()
        server.drop(LINK)
        turn { identify("A") }
        assertEquals("A", device.user)
        server.expired += jwt("A")
    }) {
        advance(1_000)
        assertEquals(server.calls(LINK).single().key, calls.last().fields.text("requestId"))
        assertEquals(STATE, calls.last().op)
        assertEquals(Link.Linked("A", true), state.linkState)
        assertTrue(failures.isEmpty())
    }

    @Test fun `first POST may commit after the restarted client probed a missing installation`() = sweep(prepare = {
        server.hold(REGISTER)
        start()
        providerToken = null
    }) {
        val original = calls.single()
        start()
        assertEquals(STATE, calls.last().op)
        assertEquals("installation_invalid", calls.last().answer?.code)
        assertEquals(1, server.calls(REGISTER).size)
        turn { assertTrue(server.complete(original).success) }
        turn { rotate(ORIGINAL) }
        val replay = server.calls(REGISTER).last()
        if (!cuts.crashed || replay !== original) assertEquals("duplicate", replay.answer?.outcome)
        assertEquals(original.key, replay.key)
        assertEquals(original.request.body, replay.request.body)
        assertEquals(1, installations.mints.size)
        assertEquals(Phase.CONFIRMED, record.phase)
    }

    @Test fun `unconfirmed wipe rechecks once without registering even if first POST arrives late`() = sweep(prepare = {
        server.hold(REGISTER)
        start()
        providerToken = null
    }) {
        val original = calls.single()
        turn { wipe() }
        advance(599_999)
        assertEquals(Deletion.Pending, state.deletion)
        assertEquals(listOf(0L), server.calls(WIPE).map { it.at }.distinct())
        turn { assertTrue(server.complete(original).success) }
        advance(1)
        assertEquals(1, server.calls(REGISTER).size)
        assertEquals(listOf(0L, 600_000L), server.calls(WIPE).map { it.at }.distinct())
        if (!cuts.crashed) assertEquals(listOf(REGISTER, WIPE, WIPE), calls.map { it.op })
        assertEquals(Deletion.Confirmed, state.deletion)
        assertTrue(device.revoked)
    }

    @Test fun `lost wipe response recovers the exact revocation receipt across every cut`() = sweep {
        start()
        server.drop(WIPE)
        turn { wipe() }
        advance(600_000)
        assertEquals(Deletion.Confirmed, state.deletion)
        assertTrue(device.revoked)
        assertEquals(Phase.REVOKED, record.phase)
        val deletes = server.calls(WIPE)
        assertEquals(1, deletes.map { it.digest }.distinct().size)
        assertEquals(1, deletes.map { it.key }.distinct().size)
        // A request abandoned just after dispatch can commit *after* its replay.
        assertTrue(deletes.size >= 2)
        assertEquals(1, deletes.count { it.answer?.outcome == "applied" })
        assertEquals(deletes.size - 1, deletes.count { it.answer?.outcome == "duplicate" })
        assertTrue(deletes.last().delivered?.success == true)
        assertTrue(calls.dropWhile { it.op != WIPE }.all { it.op == WIPE })
        assertEquals(CredentialResult.NotFound, installations.read())
    }

    @Test fun `unchanged conflicts exhaust a bounded budget without reminting`() {
        for ((op, code) in listOf(TOKEN to "stale_token", TOKEN to "token_occupied", LINK_INTENT to "stale_link")) {
            sweep(prepare = { start() }) {
                val original = record.deviceId
                server.reject(op, 409, code, count = 10)
                turn { if (op == LINK_INTENT) identify("A") else rotate() }
                advance(600_000)
                repeat(3) { turn { engine.wake() } }
                // One refusal may be lost before the budget is persisted.
                assertTrue(server.calls(op).size in 3..(if (cuts.crashed) 4 else 3))
                assertTrue(code in record.blocked.values)
                assertEquals(original, record.deviceId)
                assertEquals(1, server.calls(REGISTER).size)
                assertEquals(1, installations.mints.size)
            }
        }
    }

    @Test fun `bad metadata omitted once then suppressed on later rotation`() = sweep {
        server.reject(REGISTER, 400, "invalid_request")
        start()
        advance(60_000)
        assertEquals(Phase.CONFIRMED, record.phase)
        turn { rotate() }
        assertEquals(ROTATED, device.token)
        // If the process lost the rejection before journaling it, it cannot know to omit.
        if (!cuts.crashed) {
            assertEquals(listOf(true, false), server.calls(REGISTER).map { "metadata" in it.fields })
            assertNotNull(record.suppressedMetadataHash)
            assertFalse("metadata" in server.calls(TOKEN).single().fields)
        }
    }

    @Test fun `A logout A fences the previous handler and continuation`() = handset {
        start()
        holdAuth = true
        val first = identify("A", null)
        drain()
        val old = callbacks.single()
        val oldSession = state.session!!.id
        logout()
        old.onJwt(jwt("stale"))
        drain()
        assertEquals(Identify.Superseded, result(first))
        assertEquals(Identify.Linked(true), result(identify("A")))
        old.onJwt(jwt("stale"))
        drain()
        assertNotEquals(oldSession, state.session!!.id)
        assertEquals(jwt("A"), server.calls(LINK).single().request.jwt)
        assertTrue(failures.isEmpty())
    }

    @Test fun `even after death a second sign-in of the same user owns a distinct link`() = sweep {
        start()
        turn { identify("A") }
        val first = state.session!!.id
        val link = device.link
        turn { logout() }
        turn { identify("A") }
        advance(60_000)
        assertNotEquals(first, state.session?.id)
        assertNotEquals(link, device.link)
        assertEquals(Link.Linked("A", true), state.linkState)
        assertEquals(state.session?.id, record.linkedSession)
    }

    @Test fun `policy change needs an explicit new JWT and reverifies only once`() = handset {
        server.policy = Policy.OFF
        answer = { null }
        start()
        assertEquals(Identify.Linked(false), result(identify("A", null)))
        server.policy = Policy.ENFORCE
        turn { engine.foreground() }
        assertEquals(1, server.calls(LINK).size)
        repeat(2) { assertEquals(Identify.Linked(true), result(identify("A"))) }
        assertTrue(device.verified)
        assertEquals(2, server.calls(LINK_INTENT).size)
        assertEquals(2, server.calls(LINK).size)
    }

    @Test fun `warning completes once and never causes an automatic link retry`() = handset {
        server.policy = Policy.WARN
        answer = { null }
        start()
        assertEquals(Identify.Linked(false, JwtError.MISSING), result(identify("A", null)))
        turn { engine.foreground() }
        assertEquals(Disposition.ACCEPTED_WITH_WARNING, failures.single().disposition)
        assertEquals(1, server.calls(LINK).size)
        assertFalse(device.verified)
    }

    @Test fun `competing screens cannot overwrite newer consent`() = handset {
        start()
        val first = (result(consent()) as Subscription.Loaded).subscription.version
        val other = (result(consent()) as Subscription.Loaded).subscription.version
        assertTrue(result(consent(status = UNSUBSCRIBED, version = other)) is Subscription.Saved)
        assertTrue(result(consent(status = SUBSCRIBED, version = first)) is Subscription.NeedsVersion)
        assertEquals(1, server.calls(GUEST_UPDATE).size)
        assertEquals("unsubscribed", device.choices.getValue(TOPIC).status)
        val stale = (result(consent("P")) as Subscription.Loaded).subscription.version
        server.profile("P", TOPIC).change("unsubscribed")
        assertEquals(Subscription.StaleConsent, result(consent("P", status = SUBSCRIBED, version = stale)))
        assertEquals(1, server.calls(PROFILE_UPDATE).size)
        assertEquals("unsubscribed", server.profile("P", TOPIC).status)
    }

    @Test fun `stale guest unsubscribe probes state with collection off without replaying the choice`() = handset {
        start()
        turn { collection(false) }
        val version = (result(consent()) as Subscription.Loaded).subscription.version
        server.reject(GUEST_UPDATE, 409, "stale_link")
        assertEquals(Subscription.NotGuest, result(consent(status = UNSUBSCRIBED, version = version)))
        assertEquals(listOf(GUEST_UPDATE, STATE), calls.takeLast(2).map { it.op })
        assertFalse(record.stateReadOwed)
        assertFalse(record.unsubscribeProbeOwed)
        assertEquals(1, server.calls(GUEST_UPDATE).size)
    }

    @Test fun `ambiguous guest choice gets one display read and no replay on restart`() = handset {
        start()
        val version = (result(consent()) as Subscription.Loaded).subscription.version
        server.drop(GUEST_UPDATE)
        val result = result(consent(status = UNSUBSCRIBED, version = version)) as Subscription.Indeterminate
        assertEquals(UNSUBSCRIBED, result.current?.status)
        start()
        advance(DAY)
        assertEquals(1, server.calls(GUEST_UPDATE).size)
        assertEquals(2, server.calls(GUEST_READ).size)
        assertEquals(1, device.choices.getValue(TOPIC).writes)
    }

    @Test fun `a killed consent writer never schedules a second write`() = sweep {
        start()
        val choice = server.profile("P", TOPIC)
        val version = HightouchPushConsentVersion.fromExternal(choice.version)
        server.drop(PROFILE_UPDATE)
        turn { consent("P", status = UNSUBSCRIBED, version = version) }
        start()
        advance(60_000)
        val dispatched = server.calls(PROFILE_UPDATE)
        if (dispatched.isEmpty()) {
            // Only a cut before handoff can leave this caller's choice unapplied.
            assertTrue(cuts.crashed)
            assertEquals(0, choice.writes)
            assertEquals("subscribed", choice.status)
        } else {
            assertEquals(1, dispatched.size)
            assertEquals(1, choice.writes)
            assertEquals("unsubscribed", choice.status)
        }
    }

    @Test fun `collection off permits unsubscribe but refuses subscribe and display without consuming version`() = handset {
        start()
        turn { collection(false) }
        val prepared = (result(consent("P", true)) as Subscription.Prepared).version
        val refused = Subscription.Unavailable(Reason.DATA_COLLECTION_DISABLED)
        assertEquals(refused, result(consent("P")))
        assertEquals(refused, result(consent("P", status = SUBSCRIBED, version = prepared)))
        server.drop(PROFILE_UPDATE)
        assertEquals(Subscription.Indeterminate(), result(consent("P", status = UNSUBSCRIBED, version = prepared)))
        assertEquals(1, server.calls(PROFILE_READ).size)
        assertEquals("unsubscribed", server.profile("P", TOPIC).status)
        val guest = (result(consent()) as Subscription.Loaded).subscription.version
        assertEquals(refused, result(consent(status = SUBSCRIBED, version = guest)))
        assertTrue(result(consent(status = UNSUBSCRIBED, version = guest)) is Subscription.Saved)
        enabled = false
        assertEquals(Subscription.Unavailable(Reason.SDK_DISABLED), result(consent()))
    }

    @Test fun `explicit profile has separate JWT requests and late failures respect logout`() = handset {
        start()
        result(identify("U"))
        assertTrue(result(consent("P", token = null)) is Subscription.Loaded)
        assertTrue(result(consent("U", token = null)) is Subscription.Loaded)
        assertEquals(listOf("P"), authRequests)
        assertEquals(listOf(jwt("P"), jwt("U")), server.calls(PROFILE_READ).map { it.request.jwt })
        server.hold(PROFILE_READ)
        val pending = consent("P", token = jwt("wrong"))
        drain()
        val held = calls.last()
        logout()
        server.complete(held)
        assertEquals(Subscription.Superseded, result(pending))
        assertTrue(failures.isEmpty())
        assertEquals("guest", device.state)
    }

    @Test fun `restored token is not evidence even on a second launch until provider rotates`() = sweep {
        evidence = evidence.copy(cachedToken = ORIGINAL, analyticsUser = "A", firstInstallEqualsLastUpdate = true)
        start()
        start()
        assertTrue(calls.isEmpty())
        assertNull(state.session)
        turn { rotate() }
        assertEquals(ROTATED, device.token)
        assertEquals("guest", device.state)
        assertTrue(server.calls(REGISTER).all { it.fields.text("token") == ROTATED })
    }

    @Test fun `legacy cleanup uses legacy ID when present and otherwise only proven token`() {
        for (id in listOf("legacy-id", null)) sweep {
            evidence = evidence.copy(legacyDeviceId = id, cachedToken = ORIGINAL, analyticsUser = "A")
            if (id == null) providerToken = ROTATED
            start()
            // Include the second five-second window if the first process dies on
            // the write that would have marked cleanup done.
            advance(10_001)
            assertEquals(Phase.CONFIRMED, record.phase)
            assertEquals(if (id == null) null else "A", device.user)
            assertTrue(server.calls(REGISTER).all { (it.fields.flag("startLinkIntent") == true) == (id != null) })
            assertTrue(cleanups.isNotEmpty())
            for ((migration, token) in cleanups) {
                assertEquals(id, migration.legacyDeviceId)
                assertEquals(if (id == null) ROTATED else ORIGINAL, token)
                assertEquals(env.appId.uppercase(), migration.appIdOriginal)
            }
            assertEquals("done", record.legacyCleanup.state)
        }
    }

    @Test fun `logout or wipe before first mint supersedes the legacy seed on disk`() {
        for (erase in listOf(false, true)) sweep(prepare = {
            evidence = evidence.copy(legacyDeviceId = "legacy-id", cachedToken = ORIGINAL, analyticsUser = "A")
            start(drain = false)
            assertEquals("A", state.session?.userId)
            if (erase) wipe() else logout()
            collecting = true // core's asynchronous preference write was lost
        }) {
            start()
            assertNull(state.session)
            if (erase) {
                assertFalse(collecting)
                assertTrue(calls.isEmpty())
                assertEquals(Deletion.Confirmed, state.deletion)
                turn { collection(true) }
            }
            assertEquals("guest", device.state)
            assertEquals(1, server.calls(REGISTER).count { it.answer?.outcome == "applied" })
            assertTrue(server.calls(REGISTER).all { it.fields.flag("startLinkIntent") == null })
            assertTrue(calls.all { it.op == REGISTER || it.op == STATE })
        }
    }

    @Test fun `write denial never dispatches a request or publishes a credential`() {
        for (denied in listOf("intent.json", "record.json", "credential.bin")) {
            val phone = MobileAcceptanceHarness()
            with(phone) {
                files.denied += "${env.key}/$denied"
                if (denied == "intent.json") {
                    assertTrue(EnvironmentResolver(files).resolve(env, true) { evidence } is EnvironmentResolution.Unavailable)
                } else {
                    start()
                    turn { engine.provider(ORIGINAL) }
                    finish()
                }
                assertTrue(calls.isEmpty())
                assertTrue(installations.mints.isEmpty())
                assertEquals(ReadResult.Missing, files.read("${env.key}/credential.bin"))
            }
        }
    }

    @Test fun `failed switch renames intent and restart detaches A without resuming it`() = sweep(prepare = {
        start()
        result(identify("A"))
        files.denied += "${env.key}/intent.json"
        assertEquals(Identify.Deferred("storage"), result(identify("B")))
        assertTrue(intents.inspect().stale)
        files.denied.clear()
    }) {
        start()
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
        assertEquals(1, server.calls(LINK).size)
        assertFalse(intents.inspect().stale)
    }

    @Test fun `stale intent repair survives cuts during rename replace and marker removal`() = sweep {
        start()
        turn { identify("A") }
        // A failed intent replace does not imply a failed directory rename. Exercise
        // IntentStore's lost-intent path, including a second death during its repair.
        turn { intents.markStale(wipe = false) }
        start()
        advance(60_000)
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
        assertFalse(intents.inspect().stale)
        assertFalse(intents.inspect().needsCleanup)
    }

    @Test fun `inaccessible Keystore preserves the session and retries on foreground`() = sweep(prepare = {
        start()
        installations.unavailable = CredentialResult.Inaccessible(InaccessibleReason.TRANSIENT)
        start()
        assertEquals(Identify.Deferred("credential_storage"), result(identify("B")))
        assertEquals(1, calls.size)
        assertTrue(result(consent("B")) is Subscription.Loaded)
        assertNull(calls.last().request.credential)
        assertTrue(result(consent()) is Subscription.Unavailable)
    }) {
        installations.unavailable = null
        turn { engine.foreground() }
        assertEquals(1, installations.mints.size)
        assertEquals(Link.Linked("B", true), state.linkState)
    }

    @Test fun `corrupt unconfirmed blob is replaced only after reserving a new device identity`() = sweep {
        providerToken = null
        start()
        turn { identify("A") }
        assertEquals(Link.RegistrationRequired, state.linkState)
        val first = record.deviceId
        files.inject("${env.key}/credential.bin", "corrupt".encodeToByteArray())
        providerToken = ORIGINAL
        start()
        assertNotEquals(first, record.deviceId)
        assertEquals(listOf(record.deviceId), server.calls(REGISTER).map { it.deviceId }.distinct())
        assertEquals(listOf(first, record.deviceId), installations.mints.map { it.deviceId })
        assertEquals(Link.Linked("A", true), state.linkState)
        assertTrue(resets.isEmpty())
    }

    @Test fun `corrupt record and absent or lost credential retire directly even across crashes`() {
        for (missing in listOf(true, false)) for (wiping in listOf(true, false)) sweep(prepare = {
            start()
            result(identify("A"))
            if (wiping) wipe() // Journal the barrier, then lose the process before the engine sees it.
            files.inject("${env.key}/record.json", "corrupt".encodeToByteArray())
            if (missing) installations.delete() else installations.forgetKey()
            providerToken = null
        }) {
            val before = calls.size
            val revision = state.intent.revision
            start()
            start()
            assertEquals(before, calls.size)
            assertEquals(1, installations.mints.size)
            assertEquals(if (wiping) Phase.REVOKED else Phase.INVALIDATED, record.phase)
            assertEquals(if (wiping) Deletion.Failed("credential_lost") else Deletion.NotRequested, state.deletion)
            assertEquals(revision, record.sessionFloor)
            assertNull(state.session)
            assertEquals(CredentialResult.NotFound, installations.read())
            assertArrayEquals("corrupt".encodeToByteArray(),
                (files.read("${env.key}/record.corrupt") as ReadResult.Ok).value)
            assertCredentialLostReset()
        }
    }

    @Test fun `three launches over a day escalate a persistently inaccessible alias`() = sweep {
        start()
        turn { identify("A") }
        val first = record.deviceId
        installations.unavailable = CredentialResult.Inaccessible(InaccessibleReason.KEY_LOOKUP_NEGATIVE)
        start()
        start()
        assertTrue(resets.isEmpty())
        advance(DAY)
        start()
        assertCredentialLostReset()
        assertEquals(Phase.INVALIDATED, record.phase)
        installations.unavailable = null
        turn { engine.foreground() }
        assertNotEquals(first, record.deviceId)
        assertEquals("guest", device.state)
    }

    @Test fun `missing alias never reuses the old device ID with a different secret`() = sweep(prepare = {
        start()
        result(identify("A"))
        installations.forgetKey()
        providerToken = null
    }) {
        val first = record.deviceId
        start()
        assertCredentialLostReset()
        assertEquals(Phase.INVALIDATED, record.phase)
        turn { rotate() }
        assertNotEquals(first, record.deviceId)
        assertEquals("guest", device.state)
    }

    @Test fun `key loss and re-enrollment cannot revive a retired session across cuts`() = sweep {
        start()
        turn { identify("A") }
        val old = record.deviceId
        turn { installations.forgetKey() }
        start()
        turn { rotate() }
        advance(60_000)
        assertNotEquals(old, record.deviceId)
        assertEquals(Link.Guest, state.linkState)
        assertEquals("guest", device.state)
        assertEquals(ROTATED, device.token)
        assertEquals(2, server.calls(REGISTER).map { it.deviceId }.distinct().size)
        assertTrue(resets.size <= 1)
    }

    @Test fun `invalidation ignores a pre-retirement fetch and limits automatic re-enrollment`() = handset {
        start()
        result(identify("A"))
        repeat(3) { n ->
            val fetchCount = fetches.size
            val oldFetch = fetches.last()
            device.revoked = true
            turn { engine.provider(if (n == 1) ORIGINAL else ROTATED) }
            assertEquals(Phase.INVALIDATED, record.phase)
            assertEquals(fetchCount, fetches.size)
            turn { oldFetch("stale-fetch") }
            assertEquals(Phase.INVALIDATED, record.phase)
            providerToken = if (n == 1) ORIGINAL else ROTATED
            turn { engine.foreground() }
            if (n < 2) assertEquals("guest", device.state)
        }
        assertEquals(Phase.INVALIDATED, record.phase)
        assertEquals(3, server.calls(REGISTER).size)
        assertEquals(List(3) { Reset.INVALID_CREDENTIAL }, resets)
        turn { engine.provider(ROTATED, explicit = true) }
        assertEquals(Phase.CONFIRMED, record.phase)
    }

    @Test fun `refresh arriving before startup finishes supersedes buffered provider token`() = handset {
        providerToken = null
        start(drain = false)
        engine.provider(ROTATED)
        engine.start(preInitToken = ORIGINAL)
        drain()
        assertEquals(ROTATED, device.token)
        assertEquals(listOf(REGISTER), calls.map { it.op })
    }

    @Test fun `fetch overtaken by onNewToken cannot undo rotation`() = sweep {
        providerToken = null
        start()
        val old = fetches.single()
        turn { rotate() }
        turn { old(ORIGINAL) }
        assertEquals(ROTATED, device.token)
        assertEquals(1, server.calls(REGISTER).count { it.answer?.outcome == "applied" })
        assertTrue(server.calls(REGISTER).all { it.fields.text("token") == ROTATED })
        assertTrue(server.calls(TOKEN).isEmpty())
    }

    @Test fun `pending auth prompts once on cold start and not on immediate foreground or wakes`() = handset {
        answer = { null }
        start()
        result(identify("A", null))
        authRequests.clear()
        start()
        turn { engine.foreground() }
        repeat(3) { turn { engine.wake() } }
        assertEquals(listOf("A"), authRequests)
        advance(60_000)
        turn { engine.foreground() }
        assertEquals(listOf("A", "A"), authRequests)
    }

    @Test fun `registration and rotation receipts survive a new session before the restart probe`() {
        for (op in listOf(REGISTER, TOKEN)) sweep(prepare = {
            server.hold(op)
            start()
            if (op == TOKEN) turn { rotate() }
            identify("A")
            assertTrue(server.complete(server.calls(op).single()).success)
            providerToken = null
        }) {
            start()
            assertEquals(Link.Linked("A", true), state.linkState)
            assertEquals(MobileHash.sha256(device.token), record.ack?.hash)
            assertEquals(device.tokenVersion, record.ack?.tokenVersion)
            assertNotNull(state.inboxFence)
            turn { engine.provider(device.token) }
            assertEquals(1, server.calls(REGISTER).size)
            assertEquals(if (op == TOKEN) 1 else 0, server.calls(TOKEN).size)
        }
    }

    @Test fun `higher token version alongside receipt does not acknowledge or open inbox`() = handset {
        start()
        result(identify("A"))
        server.drop(TOKEN)
        turn { rotate() }
        assertNull(state.inboxFence)
        device.rotate("competing-address")
        server.hold(TOKEN)
        advance(1_000)
        val retry = calls.last()
        assertEquals(TOKEN, retry.op)
        assertEquals(3L, retry.fields.version("expectedTokenVersion"))
        assertNull(state.inboxFence)
        assertNotEquals(MobileHash.sha256(ROTATED), record.ack?.hash)
        server.complete(retry)
        drain()
        assertEquals(device.tokenVersion, record.ack?.tokenVersion)
        assertEquals(ROTATED, device.token)
        assertNotNull(state.inboxFence)
    }

    @Test fun `link arriving during rotation cannot publish an inbox fence for the old token`() = handset {
        start()
        server.hold(LINK)
        turn { identify("A") }
        val link = calls.last()
        assertEquals(LINK, link.op)
        server.hold(TOKEN)
        turn { rotate() }
        server.complete(link)
        drain()
        assertEquals("A", device.user)
        assertEquals(ORIGINAL, device.token)
        assertNull(state.inboxFence)
        assertTrue(fences.isEmpty())
        server.complete(server.calls(TOKEN).single())
        drain()
        assertEquals(ROTATED, device.token)
        assertEquals(state.inboxFence, fences.single())
    }

    @Test fun `invalid provider status requires a new address and suppresses heartbeats`() = handset {
        start()
        device.provider = "invalid"
        device.seq++
        turn { identify("A") }
        assertNull(state.inboxFence)
        assertEquals(2, fetches.size)
        advance(DAY)
        repeat(3) { turn { engine.wake() } }
        assertEquals(2, fetches.size)
        assertTrue(server.calls(TOKEN).isEmpty())
        turn { rotate() }
        assertEquals("active", device.provider)
        assertNotNull(state.inboxFence)
    }

    @Test fun `future intent or record prevents bootstrap without rewriting files`() {
        for (name in listOf("intent.json", "record.json")) sweep {
            start()
            val path = "${env.key}/$name"
            val future = """{"v":99}""".encodeToByteArray()
            files.inject(path, future)
            val before = cuts.trace.size
            val blocked = EnvironmentResolver(files).resolve(env, true) { error("Must not seed") }
            assertTrue(blocked is EnvironmentResolution.Unavailable && blocked.futureVersion)
            assertEquals(before, cuts.trace.size)
            assertArrayEquals(future, (files.read(path) as ReadResult.Ok).value)
            assertEquals(1, server.calls(REGISTER).count { it.answer?.outcome == "applied" })
        }
    }

    @Test fun `disabled gates persist barriers and rotation only resumes on enable`() = sweep {
        start()
        turn { identify("A") }
        turn { collection(false) }
        turn { rotate() }
        assertEquals(ORIGINAL, device.token)
        enabled = false
        turn { logout() }
        assertEquals("A", device.user)
        enabled = true
        turn { engine.wake() }
        assertEquals("guest", device.state)
        assertEquals(ORIGINAL, device.token)
        turn { collection(true) }
        assertEquals(ROTATED, device.token)
    }

    @Test fun `two hour standard floor blocks link and token but neither detach nor logout`() = sweep(prepare = {
        start()
        server.reject(TOKEN, 429, "rate_limited", 7200)
        turn { rotate() }
        turn { identify("A") }
        assertEquals("link_pending", device.state)
    }) {
        turn { logout() }
        assertEquals("guest", device.state)
        turn { identify("B") }
        start()
        advance(7_199_999)
        assertTrue(server.calls(LINK).isEmpty())
        assertEquals(1, server.calls(TOKEN).size)
        advance(1)
        assertEquals(ROTATED, device.token)
        assertEquals("B", device.user)
    }

    @Test fun `stale fast path DELETE waits for standard floor before probing`() = handset {
        start()
        server.drop(LINK)
        turn { identify("A") }
        turn { logout() }
        assertEquals(1, server.calls(UNLINK).size)
        assertEquals("stale_link", calls.last().answer?.code)
        assertTrue(server.calls(STATE).isEmpty())
        advance(999)
        assertTrue(server.calls(STATE).isEmpty())
        advance(1)
        assertEquals(listOf(STATE, UNLINK), calls.takeLast(2).map { it.op })
        assertEquals("guest", device.state)
    }

    @Test fun `backward wall clock rebases floor once and does not postpone heartbeat`() = handset {
        start()
        boot = null
        wallOffset -= DAY
        server.reject(TOKEN, 429, "rate_limited", 60)
        start()
        assertEquals(1, server.calls(TOKEN).size)
        wallOffset -= DAY
        start()
        val anchor = record.floors.getValue(Pool.STANDARD).setAt
        advance(30_000)
        start()
        assertEquals(anchor, record.floors.getValue(Pool.STANDARD).setAt)
        advance(29_999)
        assertEquals(1, server.calls(TOKEN).size)
        advance(1)
        assertEquals(2, server.calls(TOKEN).size)
    }

    @Test fun `B durable before death detaches A before sending changed address`() = sweep(prepare = {
        start()
        result(identify("A"))
        identify("B")
    }) {
        val before = calls.size
        providerToken = ROTATED
        start()
        val writes = calls.drop(before).filter { it.op != STATE }
        assertEquals(listOf(LINK_INTENT, TOKEN, LINK), writes.map { it.op }.distinct())
        assertEquals(3, writes.count { it.answer?.outcome == "applied" })
        assertEquals("B", device.user)
        assertEquals(ROTATED, device.token)
    }

    @Test fun `credential reconciliation preserves safety work backoff after the initial replacement`() = handset {
        start()
        result(identify("A"))
        installations.unavailable = CredentialResult.Inaccessible(InaccessibleReason.TRANSIENT)
        start()
        turn { logout() }
        assertEquals(listOf(true), enqueues)
        enqueues.clear()
        start()
        turn { engine.foreground() }
        assertEquals(listOf(false, false), enqueues)
        installations.unavailable = null
        turn { engine.foreground() }
        assertEquals(listOf(false, false, false), enqueues)
        assertEquals("guest", device.state)
    }

    @Test fun `safety-only wake after logout death obeys kill switch and never fetches a token`() = handset {
        start()
        result(identify("A"))
        val count = calls.size
        logout() // die before running the dispatcher
        enabled = false
        start(safetyOnly = true)
        assertTrue(state.logout)
        assertEquals(count, calls.size)
        assertEquals("A", device.user)
        enabled = true
        turn { engine.safetyWake() }
        assertEquals(listOf(UNLINK), calls.drop(count).map { it.op })
        assertTrue(fetches.isEmpty())
        assertEquals(Link.Guest, state.linkState)
        assertEquals("guest", device.state)
    }

    @Test fun `backed off B detach never rotates onto A`() = sweep(prepare = {
        start()
        result(identify("A"))
        server.reject(LINK_INTENT, 503, "policy_unavailable", 60)
        turn { identify("B") }
    }) {
        turn { rotate() }
        advance(59_999)
        assertEquals("A", device.user)
        assertEquals(ORIGINAL, device.token)
        assertTrue(server.calls(TOKEN).isEmpty())
        advance(1)
        val writes = calls.filter { it.at == 60_000L && it.answer?.outcome == "applied" }
        assertEquals(listOf(LINK_INTENT, TOKEN, LINK), writes.map { it.op })
        assertEquals("B", device.user)
        assertEquals(ROTATED, device.token)
    }

    @Test fun `backoff and detach survive cuts before a new token is assigned to B`() = sweep {
        start()
        turn { identify("A") }
        server.reject(LINK_INTENT, 503, "policy_unavailable", 60)
        turn { identify("B") }
        turn { rotate() }
        advance(120_000)
        val changed = calls.indexOfFirst { it.op == TOKEN && it.fields.text("token") == ROTATED }
        assertTrue(changed >= 0)
        assertTrue(calls.take(changed).any { it.op == LINK_INTENT && it.answer?.success == true &&
            it.fields.version("expectedLinkVersion") == 2L })
        assertEquals("B", device.user)
        assertEquals(ROTATED, device.token)
    }

    @Test fun `first registration collision preserves session and second refusal blocks`() {
        for (persistent in listOf(false, true)) sweep {
            providerToken = null
            start()
            turn { identify("A") }
            server.reject(REGISTER, 401, "installation_invalid", count = if (persistent) 8 else 1)
            turn { rotate() }
            val ids = server.calls(REGISTER).map { it.deviceId }.distinct()
            assertEquals(ids, installations.mints.map { it.deviceId })
            // A one-off rejection lost before journaling permits a successful replay
            // of the first ID. A persistent collision must stop after one replacement.
            if (cuts.crashed && !persistent) assertTrue(ids.size in 1..2) else assertEquals(2, ids.size)
            assertEquals("A", state.session?.userId)
            if (persistent) {
                assertTrue("device_occupied" in record.blocked.values)
                if (!cuts.crashed) assertEquals(2, server.calls(REGISTER).size)
            } else assertEquals("A", device.user)
        }
    }

    @Test fun `unsupported region leaves terminal wipe failure and notifies host`() = handset {
        start()
        turn { wipe() }
        assertEquals(Deletion.Confirmed, state.deletion)
        turn { collection(true) }
        server.reject(WIPE, 400, "unsupported_region")
        turn { wipe() }
        assertEquals(Phase.REVOKED, record.phase)
        assertEquals(Deletion.Failed("unsupported_region"), state.deletion)
        assertEquals(state.deletion, deletions.last())
        assertEquals(2, server.calls(WIPE).size)
    }

    @Test fun `terminal wipe outcomes remain distinct after cuts and relaunch`() {
        for (missing in listOf(true, false)) sweep {
            start()
            turn { identify("A") }
            if (missing) device.revoked = true
            else server.reject(WIPE, 400, "unsupported_region", count = 8)
            turn { wipe() }
            start()
            val expected = if (missing) Deletion.NoServerRecord else Deletion.Failed("unsupported_region")
            assertEquals(expected, state.deletion)
            assertEquals(Phase.REVOKED, record.phase)
            assertFalse(collecting)
            assertEquals(CredentialResult.NotFound, installations.read())
            assertTrue(server.calls(WIPE).isNotEmpty())
        }
    }

    @Test fun `leaving environment bounds disabled responses before handing off removal`() = sweep {
        start()
        server.reject(WIPE, 403, "mobile_not_enabled", count = 20)
        start(leaving = true)
        advance(DAY)
        // At most one extra refusal can be lost before its counter is durable.
        assertTrue(server.calls(WIPE).size in 12..(if (cuts.crashed) 13 else 12))
        assertTrue(record.removing)
        assertEquals("mobile_not_enabled", removals.last())
    }

    @Test fun `corrupt intent decommissions using the recorded installation before handing off`() = sweep {
        start()
        turn { identify("A") }
        val id = record.deviceId
        files.inject("${env.key}/intent.json", "corrupt".encodeToByteArray())
        start()
        assertTrue(server.device(id).revoked)
        assertEquals(listOf(id), server.calls(WIPE).map { it.deviceId }.distinct())
        assertEquals(1, server.calls(WIPE).count { it.answer?.outcome == "applied" })
        assertTrue(record.removing)
        assertEquals("confirmed", removals.last())
    }

    @Test fun `two guest cancel IDs, second hits cancellation capacity and waits sixty seconds`() = sweep(prepare = {
        start()
        repeat(1023) { device.cancelled += "previous-$it" }
        val live = List(2) { UUID.randomUUID().toString() }
        val sentAt = record.ack!!.at
        assertTrue(records.write(record.copy(outstanding = live.associateWith { IntentKey(0, sentAt) })))
        start(drain = false)
    }) {
        val live = record.outstanding.keys.toList()
        turn { logout() }
        assertEquals(live, server.calls(UNLINK).map { it.request.cancelIntent }.distinct())
        assertEquals("guest_unavailable", server.calls(UNLINK).last().answer?.code)
        advance(59_999)
        assertEquals(Link.Unlinking, state.linkState)
        advance(1)
        assertEquals(STATE, calls.last().op)
        assertEquals(60_000L, calls.last().at)
        assertEquals(Link.Guest, state.linkState)
        assertTrue(record.outstanding.isEmpty())
    }

    @Test fun `record missing with readable credential probes then deletes before re-enrollment`() = sweep(prepare = {
        start()
        result(identify("A"))
        files.delete("${env.key}/record.json")
        providerToken = null
    }) {
        val old = record.deviceId
        val before = calls.size
        start()
        assertEquals(listOf(STATE, WIPE), calls.drop(before).map { it.op }.distinct())
        assertEquals(1, server.calls(WIPE).count { it.answer?.outcome == "applied" })
        assertCredentialLostReset()
        assertTrue(server.device(old).revoked)
        turn { rotate() }
        assertNotEquals(old, record.deviceId)
        assertEquals("guest", device.state)
    }
}
