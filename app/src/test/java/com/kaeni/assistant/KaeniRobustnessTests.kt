package com.kaeni.assistant

import com.kaeni.assistant.ai.NoKeyRouting
import com.kaeni.assistant.ai.AiClient
import com.kaeni.assistant.model.AiProvider
import com.kaeni.assistant.speech.OfflineStt
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * Regression tests for the voice/hearing/brain robustness fixes:
 * pure logic only, no Android runtime needed.
 */
class KaeniRobustnessTests {

    // ---- Spoken numbers (used to crash at >= 100_000) ----

    @Test
    fun numberWordsCoverSmallAndHundreds() {
        assertEquals(listOf("صفر"), OfflineEgyptianVoice.numberWords(0))
        assertEquals(listOf("خمسة"), OfflineEgyptianVoice.numberWords(5))
        assertEquals(
            listOf("خمسة وعشرين"),
            OfflineEgyptianVoice.numberWords(25)
        )
        assertEquals(listOf("مية"), OfflineEgyptianVoice.numberWords(100))
        assertEquals(
            listOf("تلتمية", "خمسة وأربعين"),
            OfflineEgyptianVoice.numberWords(345)
        )
    }

    @Test
    fun numberWordsCoverThousandsWithoutCrashing() {
        assertEquals(listOf("ألف"), OfflineEgyptianVoice.numberWords(1_000))
        assertEquals(
            listOf("ألفين"), OfflineEgyptianVoice.numberWords(2_000)
        )
        assertEquals(
            listOf("خمسة", "آلاف"), OfflineEgyptianVoice.numberWords(5_000)
        )
        // The original crash: tens[10] via smallNumberWord(100).
        assertEquals(
            listOf("مية", "ألف"), OfflineEgyptianVoice.numberWords(100_000)
        )
        assertEquals(
            listOf(
                "مية", "تلاتة وعشرين", "ألف",
                "ربعمية", "ستة وخمسين"
            ),
            OfflineEgyptianVoice.numberWords(123_456)
        )
        assertEquals(
            listOf("تسعمية", "تسعة وتسعين", "ألف"),
            OfflineEgyptianVoice.numberWords(999_000)
        )
    }

    @Test
    fun numberWordsCoverMillionsAndBeyond() {
        assertEquals(
            listOf("مليون"), OfflineEgyptianVoice.numberWords(1_000_000)
        )
        assertEquals(
            listOf("مليونين", "خمسمية", "ألف"),
            OfflineEgyptianVoice.numberWords(2_500_000)
        )
        assertEquals(
            listOf("مليار"), OfflineEgyptianVoice.numberWords(1_000_000_000)
        )
        // Beyond the named scales: digit by digit, never a crash.
        val huge = OfflineEgyptianVoice.numberWords(Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE.toString().length, huge.size)
        assertEquals(listOf("صفر"), OfflineEgyptianVoice.numberWords(-5))
    }

    // ---- SentencePiece tokenizer parser (corrupt file safety) ----

    private fun pieceMessage(piece: String): ByteArray {
        val inner = byteArrayOf(0x0A, piece.toByteArray().size.toByte()) +
            piece.toByteArray(Charsets.UTF_8)
        return byteArrayOf(0x0A, inner.size.toByte()) + inner
    }

    @Test
    fun tokenizerParserReadsValidPieces() {
        val bytes = pieceMessage("▁أهلا") + pieceMessage("بيك")
        assertEquals(
            listOf("▁أهلا", "بيك"),
            OfflineStt.parseSentencePieceModel(bytes)
        )
        assertEquals(
            emptyList<String>(),
            OfflineStt.parseSentencePieceModel(ByteArray(0))
        )
    }

    @Test
    fun tokenizerParserRejectsCorruptLengthsInsteadOfLooping() {
        // Length varint claiming far more bytes than remain.
        val hugeLength = byteArrayOf(
            0x0A, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0x7F
        )
        assertCorrupt(hugeLength)
        // Unterminated varint.
        assertCorrupt(byteArrayOf(0x0A, 0x80.toByte()))
        // Inner piece length past the outer message end.
        assertCorrupt(byteArrayOf(0x0A, 0x03, 0x0A, 0x7F, 0x41))
        // Bad wire type.
        assertCorrupt(byteArrayOf(0x0B, 0x00))
        // Fixed64 field truncated.
        assertCorrupt(byteArrayOf(0x09, 0x01, 0x02))
    }

    private fun assertCorrupt(bytes: ByteArray) {
        try {
            OfflineStt.parseSentencePieceModel(bytes)
            fail("corrupt tokenizer must throw, not loop or parse")
        } catch (expected: IllegalStateException) {
            // expected
        }
    }

    // ---- AiClient cooldown / dedupe / response cap ----

    @Test
    fun httpCooldownCoversLimitAndAuthButNotServerErrors() {
        assertTrue(AiClient.httpCooldownMs(429, "") > 0)
        assertTrue(AiClient.httpCooldownMs(401, "") > 0)
        assertTrue(AiClient.httpCooldownMs(403, "") > 0)
        assertTrue(AiClient.httpCooldownMs(404, "") > 0)
        assertTrue(
            AiClient.httpCooldownMs(400, "API_KEY_INVALID") > 0
        )
        assertEquals(0L, AiClient.httpCooldownMs(400, "bad request"))
        assertEquals(0L, AiClient.httpCooldownMs(500, ""))
        assertEquals(0L, AiClient.httpCooldownMs(503, ""))
        // Auth cooldown is longer than the rate-limit one.
        assertTrue(
            AiClient.httpCooldownMs(401, "") >
                AiClient.httpCooldownMs(429, "")
        )
    }

    @Test
    fun brainDistinctKeyKeepsDifferentModels() {
        val a = AiClient.brainDistinctKey(
            AiProvider.OPENAI_COMPATIBLE,
            "https://api.groq.com/openai/v1",
            "model-a", "key123"
        )
        val b = AiClient.brainDistinctKey(
            AiProvider.OPENAI_COMPATIBLE,
            "https://api.groq.com/openai/v1/",
            "model-b", "key123"
        )
        val sameAsA = AiClient.brainDistinctKey(
            AiProvider.OPENAI_COMPATIBLE,
            "https://api.groq.com/openai/v1/",
            "model-a", "key123"
        )
        assertNotEquals(a, b)
        assertEquals(a, sameAsA)
    }

    @Test
    fun readCappedEnforcesLimit() {
        assertEquals(
            "hello",
            AiClient.readCapped(
                ByteArrayInputStream("hello".toByteArray()), 10
            )
        )
        try {
            AiClient.readCapped(
                ByteArrayInputStream(ByteArray(100)), 10
            )
            fail("oversized response must throw")
        } catch (expected: IOException) {
            // expected
        }
    }

    @Test
    fun noKeyDownloadedBrainAnswersDespiteStaleToggles() {
        // Downloaded before auto-activation: toggle off + choice
        // small must not silence the downloaded Egyptian brain.
        assertEquals(
            NoKeyRouting.Route.OFFLINE_FIRST,
            NoKeyRouting.route(
                hasKey = false, offlineEnabledToggle = false,
                masryDownloaded = true, smallDownloaded = true,
                hardQuestion = true
            )
        )
        assertEquals(
            listOf(NoKeyRouting.Brain.MASRY, NoKeyRouting.Brain.SMALL),
            NoKeyRouting.brainOrder(
                hasKey = false, choice = "small",
                masryDownloaded = true, smallDownloaded = true
            )
        )
        assertEquals(
            NoKeyRouting.Route.LOCAL_ONLY,
            NoKeyRouting.route(
                hasKey = false, offlineEnabledToggle = true,
                masryDownloaded = false, smallDownloaded = false,
                hardQuestion = false
            )
        )
    }

    @Test
    fun extractOpenAiMessageTextHandlesStringAndArrayContent() {
        val strMsg = org.json.JSONObject().put("content", "  أهلاً يا صاحبي  ")
        assertEquals("أهلاً يا صاحبي", AiClient.extractOpenAiMessageText(strMsg))

        val arr = org.json.JSONArray()
            .put(org.json.JSONObject().put("type", "text").put("text", "أهلاً"))
            .put(org.json.JSONObject().put("type", "text").put("text", "بيك"))
        val arrMsg = org.json.JSONObject().put("content", arr)
        assertEquals("أهلاً بيك", AiClient.extractOpenAiMessageText(arrMsg))

        assertEquals("", AiClient.extractOpenAiMessageText(org.json.JSONObject()))
        assertEquals("", AiClient.extractOpenAiMessageText(null))
    }

    @Test
    fun faceStylesPreserveExistingAndIncludeNewStyles() {
        val names = com.kaeni.assistant.model.FaceStyle.entries.map { it.name }
        assertTrue(names.containsAll(listOf("ROBOT", "CAT", "OWL", "MOON", "MINIMAL", "SUN")))
        assertTrue(names.containsAll(listOf("ORB", "CYBER", "GHOST")))
        assertEquals(9, names.size)
    }
}