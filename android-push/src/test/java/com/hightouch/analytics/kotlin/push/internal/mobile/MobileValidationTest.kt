package com.hightouch.analytics.kotlin.push.internal.mobile

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MobileValidationTest {
    private val id = "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1"

    @Test
    fun identifyAndConsentAcceptExactUnicodeButNotBlankOrMalformedIds() {
        for (value in listOf(" a ", "\u200D", "e\u0301", "é", "🙂", "\uFEFFa", "a\u00A0b")) {
            assertTrue(MobileValidation.userId(value))
            assertTrue(MobileValidation.pkid(value))
        }
        for (value in listOf(
            "", " ", "\uFEFF", "\u00A0\uFEFF\u2028", "a\n", "a\u0000", "\u007Fb", "\u0085",
            "\uD800", "\uD800a", "a\uDC00", "\uDC00\uD800", "\uD800\uD800\uDC00",
        )) {
            assertFalse(MobileValidation.userId(value))
            assertFalse(MobileValidation.pkid(value))
        }
    }

    @Test
    fun identifierLimitsIncludeUtf8EscapingAndWireFields() {
        val emptyLink =
            """{"deviceId":"$id","expectedLinkVersion":9007199254740991,"intentRequestId":"$id","userId":""}"""
        val emptyRead = """{"profileId":"","topicId":"$id"}"""
        val linkLimit = 16 * 1024 - emptyLink.length
        val readLimit = 16 * 1024 - emptyRead.length
        assertTrue(MobileValidation.userId("a".repeat(linkLimit)))
        assertFalse(MobileValidation.userId("a".repeat(linkLimit + 1)))
        assertTrue(MobileValidation.pkid("a".repeat(readLimit)))
        assertFalse(MobileValidation.pkid("a".repeat(readLimit + 1)))
        for (value in listOf("\"", "\\", "é", "🙂")) {
            assertFalse(MobileValidation.userId(value.repeat(8192)))
            assertFalse(MobileValidation.pkid(value.repeat(8192)))
        }
    }

    @Test
    fun opaqueTokensHaveAByteLimitAndCannotContainWhitespace() {
        assertTrue(MobileValidation.token("fCM:Ab/C+_-="))
        assertTrue(MobileValidation.token("🙂".repeat(502) + "x"))
        assertFalse(MobileValidation.token("🙂".repeat(502) + "xx"))
        assertTrue(MobileValidation.token("a".repeat(2009)))
        assertFalse(MobileValidation.token("a".repeat(2010)))
        for (value in listOf("", " token", "a b", "a\u00A0b", "a\uFEFFb", "a\n", "\u009F", "a\uD800")) {
            assertFalse(MobileValidation.token(value))
        }
    }

    @Test
    fun metadataUsesUtf16UnitsAndRejectsControlAndMalformedText() {
        assertTrue(MobileValidation.metadata("🙂".repeat(128)))
        assertFalse(MobileValidation.metadata("🙂".repeat(128) + "a"))
        assertFalse(MobileValidation.metadata(""))
        assertFalse(MobileValidation.metadata("abc\u0080"))
        assertFalse(MobileValidation.metadata("abc\uD800"))
    }

    @Test
    fun inboxIdsMustSurviveHeaderEncodingAndServerTrimming() {
        assertTrue(MobileValidation.headerExact("! user ~"))
        for (value in listOf("", " a", "a ", "é", "\u007F", "a\tb", "a\nb")) {
            assertFalse(MobileValidation.headerExact(value))
        }
    }

    @Test
    fun topicIsAStrictLowercaseUuid() {
        assertTrue(MobileValidation.topicId(id))
        for (value in listOf(id.uppercase(), "1-1-1-1-1", id.replace("-", ""), "$id ", "$id\n")) {
            assertFalse(MobileValidation.topicId(value))
        }
    }

    @Test
    fun jwtChecksOnlyCompactShapeAndByteLimit() {
        assertTrue(MobileValidation.jwt("a.B0._-"))
        assertTrue(MobileValidation.jwt("a.b." + "c".repeat(4092)))
        assertFalse(MobileValidation.jwt("a.b." + "c".repeat(4093)))
        for (value in listOf("", "a.b", "a.b.c.d", ".b.c", "a..c", "a.b.", "a.b.c=", "a.b.c\n",
            "a.b. c", "a.b,c.d", "a.+.c", "a.b./", "a.b.é", "a.b.\u0000")) {
            assertFalse(MobileValidation.jwt(value))
        }
    }

    @Test
    fun sha256IsLowercaseHexOverUtf8() {
        assertEquals("7382f537af6a53054b6a72792df00fa0be0f5d2e8214db9cd6ebbcc3d57d02b9", MobileHash.sha256("é🙂"))
    }

    @Test
    fun base64UrlRfc4648AndSecretRoundTrip() {
        val vectors = listOf("", "Zg", "Zm8", "Zm9v", "Zm9vYg", "Zm9vYmE", "Zm9vYmFy")
        for ((length, encoded) in vectors.withIndex()) {
            val bytes = "foobar".take(length).encodeToByteArray()
            assertEquals(encoded, Base64Url.encode(bytes))
            assertArrayEquals(bytes, Base64Url.decode(encoded))
        }
        assertEquals("-_8", Base64Url.encode(byteArrayOf(-5, -1)))
        val secret = ByteArray(32) { it.toByte() }
        val encoded = Base64Url.encode(secret)
        assertEquals("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", encoded)
        assertEquals(43, encoded.length)
        assertArrayEquals(secret, Base64Url.decode(encoded))
        for (value in listOf("Z", "Zg=", "Zg==", "Zh", "Zm9", "Zg\n", "+/8", "Z g", "éé")) {
            assertNull(Base64Url.decode(value))
        }
    }
}
