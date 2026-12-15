package com.hightouch.analytics.kotlin.core.platform.plugins

import com.hightouch.analytics.kotlin.core.*
import com.hightouch.analytics.kotlin.core.platform.Timeline

import com.hightouch.analytics.kotlin.core.platform.plugins.logger.*
import com.hightouch.analytics.kotlin.core.utils.testAnalytics
import io.mockk.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.*


@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserInfoPluginTests {

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val testDispatcher = UnconfinedTestDispatcher()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val testScope = TestScope(testDispatcher)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val config = Configuration(
        writeKey = "123",
        application = "Test",
        autoAddSegmentDestination = false
    )

    private val testAnalytics = testAnalytics(config, testScope, testDispatcher)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val timeline: Timeline

    init {
        timeline = Timeline().also { it.analytics = testAnalytics }
        mockkStatic(Instant::class)
        every { Instant.now() } returns Date(0).toInstant()
        mockkStatic(UUID::class)
        every { UUID.randomUUID().toString() } returns "qwerty-qwerty-123"
    }

    @Test
    fun `Test Execute Identify`() {
        val identifyEvent = IdentifyEvent("MrUser", emptyJsonObject)
        identifyEvent.anonymousId = "MrAnonymous"
        val userInfoPlugin = UserInfoPlugin()
        testAnalytics.userInfo = UserInfo("MrAnonBefore", "MrBefore", null)
        userInfoPlugin.setup(testAnalytics)
        val result = userInfoPlugin.execute(identifyEvent) as IdentifyEvent
        assertEquals("MrBefore", testAnalytics.userInfo.userId)
        assertEquals("MrAnonBefore", testAnalytics.userInfo.anonymousId)
        assertEquals("MrUser", result.userId)
        assertEquals("MrAnonymous", result.anonymousId)
    }


    @Test
    fun `Test Execute Alias`() {
        val aliasEvent = AliasEvent("MrNewUser", "MrPrevious")
        aliasEvent.anonymousId = "MrAnonNew"
        val userInfoPlugin = UserInfoPlugin()
        testAnalytics.userInfo = UserInfo("MrAnonBefore", "MrBefore", null)
        userInfoPlugin.setup(testAnalytics)
        val result = userInfoPlugin.execute(aliasEvent) as AliasEvent
        assertEquals("MrBefore", testAnalytics.userInfo.userId)
        assertEquals("MrAnonBefore", testAnalytics.userInfo.anonymousId)
        assertEquals("MrNewUser", result.userId)
        assertEquals("MrAnonNew", result.anonymousId)
    }

    @Test
    fun `Test Execute Other`() {
        var groupEvent: GroupEvent = GroupEvent("MrGroup", emptyJsonObject)
        val userInfoPlugin = UserInfoPlugin()
        testAnalytics.userInfo.userId = "MrBefore"
        testAnalytics.userInfo.anonymousId = "MrAnonBefore"
        userInfoPlugin.setup(testAnalytics)
        groupEvent = userInfoPlugin.execute(groupEvent) as GroupEvent
        assertEquals("MrBefore", groupEvent.userId)
        assertEquals("MrAnonBefore", groupEvent.anonymousId)
    }

}

