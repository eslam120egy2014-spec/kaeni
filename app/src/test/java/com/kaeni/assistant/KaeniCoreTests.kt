package com.kaeni.assistant

import com.kaeni.assistant.actions.PhoneActionExecutor
import com.kaeni.assistant.ai.AiClient
import com.kaeni.assistant.ai.FocusManager
import com.kaeni.assistant.ai.LocalReplies
import com.kaeni.assistant.ai.NoKeyRouting
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.util.ArabicText
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.wake.WakeMatchPolicy
import com.kaeni.assistant.wake.WakeTemplateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaeniCoreTests {

    @Test
    fun arabicNormalizationUnifiesDigitsAndLetters() {
        val norm = ArabicText.normalize("أهلاً إسلام! الساعة ٥ ونص — إزاى؟")
        assertEquals("اهلا اسلام الساعه 5 ونص — ازاي", norm)
    }

    @Test
    fun stripWakePhraseHandlesVariants() {
        assertEquals("الساعه كام", ArabicText.stripWakePhrase("يا كائني الساعه كام"))
        assertEquals("افتح يوتيوب", ArabicText.stripWakePhrase("اصحى يا كائني افتح يوتيوب"))
        assertEquals("", ArabicText.stripWakePhrase("يا كائني"))
    }

    @Test
    fun numberExtractionRespectsWordBoundaries() {
        assertEquals(6, ArabicText.extractNumber("الساعه ست الصبح"))
        // "استنى" contains "ست" as a substring — must NOT return 6!
        assertNull(ArabicText.extractNumber("استني لحظه"))
        assertEquals(1, ArabicText.extractNumber("الساعه واحده بالليل"))
    }

    @Test
    fun durationParsingHandlesEgyptianDualAndFractions() {
        assertEquals(150 * 60, ArabicText.parseDurationSeconds("ساعتين ونص"))
        assertEquals(90 * 60, ArabicText.parseDurationSeconds("ساعه ونص"))
        assertEquals(75 * 60, ArabicText.parseDurationSeconds("ساعه وربع"))
        assertEquals(30 * 60, ArabicText.parseDurationSeconds("نص ساعه"))
        assertEquals(15 * 60, ArabicText.parseDurationSeconds("ربع ساعه"))
        assertEquals(120, ArabicText.parseDurationSeconds("دقيقتين"))
        assertEquals(600, ArabicText.parseDurationSeconds("10 دقايق"))
    }

    @Test
    fun reminderTriggerScopesUnitsAfterBaad() {
        val base = 1_767_000_000_000L
        // "اشحن الساعة" after minutes must NOT confuse unit parser into hours
        val ts = LocalReplies.parseReminderTrigger("فكرني بعد عشر دقايق اشحن الساعه", nowMs = base)
        assertNotNull(ts)
        assertEquals(base + 10 * 60_000L, ts)
    }

    @Test
    fun parseTagsExtractsMoodAndActionCleanly() {
        val raw = "حاضر يا صاحبي، هشغلك الكشاف دلوقتي! [[MOOD:happy]] [[ACTION:{\"type\":\"FLASHLIGHT\",\"on\":true}]]"
        val parsed = PhoneActionExecutor.parseTags(raw)
        assertEquals("حاضر يا صاحبي، هشغلك الكشاف دلوقتي!", parsed.cleanText)
        assertEquals(RobotMood.HAPPY, parsed.mood)
        assertNotNull(parsed.action)
        assertEquals("FLASHLIGHT", parsed.action?.type)
        assertTrue(parsed.action?.json?.optBoolean("on") == true)
    }

    @Test
    fun parseTagsHandlesMalformedJsonSafely() {
        val parsed = PhoneActionExecutor.parseTags("تمام [[MOOD:winking]] [[ACTION:{not valid json]]")
        assertEquals("تمام", parsed.cleanText)
        assertEquals(RobotMood.WINKING, parsed.mood)
        assertNull(parsed.action)
    }

    @Test
    fun aiClientSanitizesKeysAndStripsMoodTags() {
        assertEquals("AIza123", AiClient.sanitizeApiKey("  \"AIza\u200B123'\n "))
        val cleaned = AiClient.cleanForSpeech("أهلاً **صاحبي** [[MOOD:laughing]] [[ACTION:{\"type\":\"OPEN_APP\"}]]")
        assertEquals("أهلاً صاحبي", cleaned)
    }

    @Test
    fun aiClientInjectsLiveContextAndMoodHint() {
        val prompt = AiClient.buildEffectiveSystemPrompt(
            settings = KaeniSettings(),
            userPrompt = "شغل الكشاف",
            batteryPercent = 64,
            isCharging = true
        )
        assertTrue(prompt.contains("بطارية: 64%"))
        assertTrue(prompt.contains("بيشحن"))
        assertTrue(prompt.contains("[[MOOD:happy]]"))
        assertTrue(prompt.contains("FLASHLIGHT"))
    }

    @Test
    fun localRepliesCoverSmartSkillsAndMoods() {
        val focus = LocalReplies.tryLocalReply("ركز معايا 25 دقيقة")
        assertEquals("START_FOCUS", focus?.action?.type)
        assertEquals(RobotMood.FOCUSED, focus?.mood)

        val torch = LocalReplies.tryLocalReply("شغل الكشاف")
        assertEquals("FLASHLIGHT", torch?.action?.type)
        assertTrue(torch?.action?.json?.optBoolean("on") == true)

        val vol = LocalReplies.tryLocalReply("وطي الصوت")
        assertEquals("VOLUME", vol?.action?.type)
        assertEquals("down", vol?.action?.json?.optString("action"))

        val pct = LocalReplies.tryLocalReply("خصم 20% على 500")
        assertTrue(pct?.reply?.contains("400") == true)

        val conv = LocalReplies.tryLocalReply("5 كيلو كام جرام")
        assertTrue(conv?.reply?.contains("5000") == true)

        val split = LocalReplies.tryLocalReply("الحساب 450 على 3")
        assertTrue(split?.reply?.contains("150") == true)

        val love = LocalReplies.tryLocalReply("بحبك")
        assertEquals(RobotMood.LOVE, love?.mood)

        val joke = LocalReplies.tryLocalReply("قولي نكتة")
        assertEquals(RobotMood.LAUGHING, joke?.mood)

        val coin = LocalReplies.tryLocalReply("ارمي عملة")
        assertTrue(coin?.reply?.contains("ملك") == true || coin?.reply?.contains("كتابة") == true)

        val brief = LocalReplies.tryLocalReply("ملخص يومي", batteryPercent = 80, isCharging = false)
        assertTrue(brief?.reply?.contains("80") == true)
    }

    @Test
    fun quickNotesSplitsEgyptianSpokenList() {
        val items = QuickNotesStore.splitSpokenList("لبن وعيش وجبنة، بيض")
        assertEquals(listOf("لبن", "عيش", "جبنة", "بيض"), items)
    }

    @Test
    fun focusManagerTracksProgressAndCompletion() {
        FocusManager.stop()
        val t0 = 1_000_000L
        FocusManager.start(minutes = 10, isBreak = false, nowMs = t0)
        assertTrue(FocusManager.isActive(nowMs = t0 + 60_000L))
        val mid = FocusManager.snapshot(nowMs = t0 + 5 * 60_000L)
        assertEquals(0.5f, mid.progress, 0.01f)
        assertEquals("05:00", mid.remainingLabel)
        assertNull(FocusManager.checkAndConsumeCompletion(nowMs = t0 + 9 * 60_000L))
        val done = FocusManager.checkAndConsumeCompletion(nowMs = t0 + 10 * 60_000L)
        assertNotNull(done)
        assertFalse(done!!.first)
        assertFalse(FocusManager.isActive(nowMs = t0 + 11 * 60_000L))
    }

    @Test
    fun offlineVoiceSplitsSentencesAndBuildsEnvelope() {
        val parts = OfflineEgyptianVoice.splitSentences("أهلاً بيك. إزيك النهاردة؟ تمام الحمد لله!")
        assertEquals(3, parts.size)

        val wave = FloatArray(OfflineEgyptianVoice.SAMPLE_RATE) { if (it < OfflineEgyptianVoice.SAMPLE_RATE / 2) 0.5f else 0.0f }
        val env = OfflineEgyptianVoice.computeRmsEnvelope(wave)
        assertTrue(env.isNotEmpty())
        assertTrue(env.first() > 0.9f)
        assertTrue(env.last() < 0.05f)
    }

    @Test
    fun wakeTemplatesSurviveEncodeDecodeRoundTrip() {
        val template = Array(30) { frame -> FloatArray(24) { dim -> frame * 0.01f + dim } }
        val bytes = WakeTemplateCodec.encode(3.1f, listOf(template, template))
        val decoded = WakeTemplateCodec.decode(bytes, maxTemplates = 8)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.templates.size)
        assertEquals(30, decoded.templates[0].size)
        assertEquals(3.1f, decoded.threshold, 0.001f)
        // A truncated tail keeps the templates that decoded cleanly
        // instead of losing every enrolled sample.
        val truncated = WakeTemplateCodec.decode(bytes.copyOf(bytes.size - 40), maxTemplates = 8)
        assertNotNull(truncated)
        assertTrue(truncated!!.templates.size >= 1)
        assertNull(WakeTemplateCodec.decode(byteArrayOf(1, 2, 3), maxTemplates = 8))
    }

    @Test
    fun wakeMatchPolicyRejectsBorderlineAndNegative() {
        // Strong match wakes at once.
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            WakeMatchPolicy.decide(best = 2.0f, hits = 2, templateCount = 3, threshold = 3.0f, bestNegative = Float.MAX_VALUE)
        )
        // Borderline needs confirmation.
        assertEquals(
            WakeMatchPolicy.Decision.CONFIRM_NEEDED,
            WakeMatchPolicy.decide(best = 2.9f, hits = 2, templateCount = 3, threshold = 3.0f, bestNegative = Float.MAX_VALUE)
        )
        // Closer to a negative sample: rejected even if strong.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(best = 2.0f, hits = 3, templateCount = 3, threshold = 3.0f, bestNegative = 2.2f)
        )
        // One hit out of three templates is not enough.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(best = 2.0f, hits = 1, templateCount = 3, threshold = 3.0f, bestNegative = Float.MAX_VALUE)
        )
    }

    @Test
    fun noKeyModeAnswersFromDownloadedMasryBrain() {
        // No key + Masry downloaded + toggle left off + hard question:
        // still offline-first, Egyptian brain leads.
        assertEquals(
            NoKeyRouting.Route.OFFLINE_FIRST,
            NoKeyRouting.route(
                hasKey = false, offlineEnabledToggle = false,
                masryDownloaded = true, smallDownloaded = false,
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
    }

    @Test
    fun noKeyNoBrainIsLocalOnlyWithSpokenGuidance() {
        assertEquals(
            NoKeyRouting.Route.LOCAL_ONLY,
            NoKeyRouting.route(
                hasKey = false, offlineEnabledToggle = true,
                masryDownloaded = false, smallDownloaded = false,
                hardQuestion = false
            )
        )
        assertTrue(
            NoKeyRouting.spokenFailure(false, false, false).contains("المخ المصري")
        )
        assertTrue(
            NoKeyRouting.spokenFailure(false, true, false).contains("معرفش يرد")
        )
    }

    @Test
    fun withKeyHardQuestionsGoOnlineDailyGoesOffline() {
        assertEquals(
            NoKeyRouting.Route.ONLINE_FIRST,
            NoKeyRouting.route(true, true, true, false, hardQuestion = true)
        )
        assertEquals(
            NoKeyRouting.Route.OFFLINE_FIRST,
            NoKeyRouting.route(true, true, true, false, hardQuestion = false)
        )
        // Saved choice leads when a key exists.
        assertEquals(
            listOf(NoKeyRouting.Brain.SMALL, NoKeyRouting.Brain.MASRY),
            NoKeyRouting.brainOrder(true, "small", true, true)
        )
    }
}
