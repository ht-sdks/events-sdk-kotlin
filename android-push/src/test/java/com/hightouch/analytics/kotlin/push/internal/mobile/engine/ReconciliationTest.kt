package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushJwtError
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.api.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReconciliationTest {
    private val env = MobileEnvironment("aaaaaaaa-1111-4111-8111-111111111111", "https://api.us-east-1.hightouch.com/v1/mobile")
    private val id = "11111111-1111-4111-8111-111111111111"
    private val key = "22222222-1111-4111-8111-111111111111"
    private val fresh = Address.fromProvider("address", null)
    private val now = 5 * DAY
    private val guest = State(env, deviceId = id, ack = fresh, ackAt = now,
        server = Snapshot(LinkStatus.GUEST, 0, 1, 1, ProviderStatus.ACTIVE, false))
    private val pending = guest.want("A").copy(mine = key,
        server = guest.server!!.copy(linkState = LinkStatus.LINK_PENDING, intentRequestId = key))
    private val linked = pending.copy(server = Snapshot(LinkStatus.LINKED, 1, 1, 2, ProviderStatus.ACTIVE, true, linkRequestId = key))

    @Test
    fun `persisted addresses contain only hashes and snapshot labels retain their wire spelling`() {
        val metadata = buildJsonObject { put("timezone", "private-zone") }
        val address = Address.fromProvider("private-token", metadata)
        val saved = pending.copy(ack = address)
        val text = Json.encodeToString(saved)
        assertFalse("private-token" in text || "private-zone" in text)
        assertTrue("\"token\":\"${address.tokenHash}\"" in text)
        assertTrue("\"metadata\":\"${address.metadataHash}\"" in text)
        assertTrue("\"linkState\":\"link_pending\"" in text)
        assertTrue("\"providerStatus\":\"active\"" in text)
        assertEquals(saved, Json.decodeFromString<State>(text))
    }

    @Test
    fun `the next request depends only on intent, current ownership and available budgets`() {
        fun check(state: State, op: Operation?, address: Address? = fresh) {
            assertEquals(op, state.next(address, now, DAY), state.toString())
        }
        check(State(env), null, null)
        check(State(env), REGISTER)
        check(State(env, collectionOff = true), null)
        check(guest, null)
        check(guest.copy(ackAt = now - DAY), TOKEN)
        check(guest.want("A"), LINK_INTENT)
        check(pending, LINK)
        check(pending.copy(mine = null), LINK_INTENT)
        check(pending.copy(authBlock = HightouchPushJwtError.MISSING), null)
        check(pending.copy(collectionOff = true), null)
        check(pending.want(null).copy(collectionOff = true), UNLINK)
        check(linked, null)
        check(linked.want("B"), LINK_INTENT)
        check(linked.want("B").want("A"), LINK_INTENT)
        check(linked.copy(probe = true), STATE)
        val logout = linked.want(null).copy(probe = true)
        check(logout, UNLINK)
        check(logout.copy(conflict = true), STATE)
        check(logout.copy(wipe = true), WIPE)
        check(logout.copy(wipe = true, inFlight = InFlight(TOKEN, key, now)), STATE)
        check(linked.want(null).copy(wipe = true, collectionOff = true), WIPE)
        check(linked.want(null).copy(retryAt = mapOf(Pool.HOLD to now + DAY)), UNLINK)
        check(linked.want("B").copy(retryAt = mapOf(Pool.HOLD to now + DAY)), null, Address.fromProvider("new", null))
        check(pending.copy(retryAt = mapOf(Pool.VERIFICATION to now + DAY)), TOKEN, Address.fromProvider("new", null))
        check(pending.copy(retryAt = mapOf(Pool.VERIFICATION to now + DAY)), null)
    }

    @Test
    fun `a registration receipt proves its address independently of who now owns the intent`() {
        val registering = State(env, deviceId = id).want("A").copy(inFlight = InFlight(REGISTER, key, now, 1, fresh))
        fun resolve(s: State, intent: String = key) = s.accept(
            MobileSuccess.Device(id, pending.server!!.copy(intentRequestId = intent), Receipt(key, applied = true)), now,
        )
        assertTrue(resolve(registering).ownsIntent)
        assertFalse(resolve(registering, id).ownsIntent)
        assertFalse(resolve(registering.want("B")).ownsIntent)
        val logout = registering.want(null)
        assertTrue(logout.unlinking)
        assertEquals(STATE, logout.next(null, now, DAY))
        assertEquals(UNLINK, resolve(logout).next(null, now, DAY))
        assertEquals(fresh, resolve(logout).ack)
        assertEquals(linked.server, resolve(linked).server)
    }
}
