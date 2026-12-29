package com.kaeni.assistant

import com.kaeni.assistant.actions.AppNicknames
import com.kaeni.assistant.actions.PhoneActionExecutor
import com.kaeni.assistant.ai.BrainCore
import com.kaeni.assistant.ai.NoKeyRouting
import com.kaeni.assistant.ai.ReplyQuality
import com.kaeni.assistant.ai.TaskPlanner
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.service.ReminderDeliveryPolicy
import com.kaeni.assistant.service.SpeechEnginePolicy
import com.kaeni.assistant.service.SpeechSequencePolicy
import com.kaeni.assistant.service.WakeFaceGate
import com.kaeni.assistant.util.ArabicText
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.wake.Dtw
import com.kaeni.assistant.wake.Mfcc
import com.kaeni.assistant.wake.WakeMatchPolicy
import com.kaeni.assistant.wake.WakeTemplateCodec
import com.kaeni.assistant.wake.WakeVadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.sin
import kotlin.random.Random

/**
 * Acceptance-gate tests for the exact behaviours rejected on the
 * user's phone (self-opening, broken Arabic pronunciation path,
 * cut-off speech, installed DiDi not opening, instability), plus
 * deterministic fuzz/property coverage of the critical pure logic.
 * See docs/ACCEPTANCE.md — these tests are necessary, not sufficient:
 * hardware items stay UNPROVEN until run on an emulator/device.
 */
class KaeniAcceptanceTests {

    // ---- A8: never self-open over unlocked use ----

    @Test
    fun wakeFaceGateNeverLaunchesOverUnlockedInteractivePhone() {
        for (wakeScreenOnCall in listOf(true, false)) {
            for (explicitTap in listOf(true, false)) {
                val decision = WakeFaceGate.decide(
                    wakeScreenOnCall = wakeScreenOnCall,
                    screenInteractive = true,
                    keyguardLocked = false,
                    explicitUserTap = explicitTap
                )
                assertTrue(
                    "face launched over unlocked use: wake=$wakeScreenOnCall tap=$explicitTap",
                    decision != WakeFaceGate.Decision.LAUNCH_FACE
                )
            }
        }
    }

    @Test
    fun wakeFaceGateLaunchesOnlyWhenLockedOrScreenOff() {
        assertEquals(
            WakeFaceGate.Decision.LAUNCH_FACE,
            WakeFaceGate.decide(true, screenInteractive = false, keyguardLocked = false)
        )
        assertEquals(
            WakeFaceGate.Decision.LAUNCH_FACE,
            WakeFaceGate.decide(true, screenInteractive = false, keyguardLocked = true)
        )
        assertEquals(
            WakeFaceGate.Decision.LAUNCH_FACE,
            WakeFaceGate.decide(true, screenInteractive = true, keyguardLocked = true)
        )
        assertEquals(
            WakeFaceGate.Decision.LISTEN_ONLY,
            WakeFaceGate.decide(true, screenInteractive = true, keyguardLocked = false)
        )
        assertEquals(
            WakeFaceGate.Decision.NO_LAUNCH,
            WakeFaceGate.decide(false, screenInteractive = false, keyguardLocked = true)
        )
    }

    // ---- A12/A13: Egyptian TTS choice, one-way fallback, no cut ----

    @Test
    fun speechEnginePrefersDownloadedEgyptianOverMsaDeviceVoice() {
        // The reported defect: device voice was ar-SA MSA reading
        // Egyptian words («العربي بايظ في النطق»).
        assertEquals(
            SpeechEnginePolicy.Engine.OFFLINE_EGYPTIAN,
            SpeechEnginePolicy.decide(
                requested = VoiceEngine.DEVICE,
                offlineDownloaded = true,
                offlineFailedThisUtterance = false,
                deviceReady = true,
                deviceArabicAvailable = true,
                deviceIsEgyptian = false
            )
        )
        // A genuinely Egyptian device voice may be used when chosen.
        assertEquals(
            SpeechEnginePolicy.Engine.DEVICE,
            SpeechEnginePolicy.decide(
                VoiceEngine.DEVICE, offlineDownloaded = true,
                offlineFailedThisUtterance = false, deviceReady = true,
                deviceArabicAvailable = true, deviceIsEgyptian = true
            )
        )
    }

    @Test
    fun speechEngineFallbackIsOneWayAndNeverLoops() {
        // Exhaustive: once offline failed this utterance, it is never
        // chosen again for that utterance, whatever else is true.
        for (requested in VoiceEngine.entries) {
            for (downloaded in listOf(true, false)) {
                for (ready in listOf(true, false)) {
                    for (arabic in listOf(true, false)) {
                        for (egyptian in listOf(true, false)) {
                            val engine = SpeechEnginePolicy.decide(
                                requested, downloaded,
                                offlineFailedThisUtterance = true,
                                deviceReady = ready,
                                deviceArabicAvailable = arabic,
                                deviceIsEgyptian = egyptian
                            )
                            assertTrue(
                                "offline re-chosen after failure: $requested",
                                engine != SpeechEnginePolicy.Engine.OFFLINE_EGYPTIAN
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun speechEngineNeverSilentWhenAnyVoiceExists() {
        for (requested in VoiceEngine.entries) {
            for (downloaded in listOf(true, false)) {
                for (failed in listOf(true, false)) {
                    for (ready in listOf(true, false)) {
                        for (arabic in listOf(true, false)) {
                            for (egyptian in listOf(true, false)) {
                                val engine = SpeechEnginePolicy.decide(
                                    requested, downloaded, failed,
                                    ready, arabic, egyptian
                                )
                                val anyVoice = (downloaded && !failed) ||
                                    (ready && arabic)
                                if (anyVoice) {
                                    assertTrue(
                                        "silent despite a usable voice",
                                        engine != SpeechEnginePolicy.Engine.TEXT_ONLY
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun uiLaunchingActionsWaitForFullSpeech() {
        assertEquals(
            SpeechSequencePolicy.Next.SPEAK_THEN_ACT,
            SpeechSequencePolicy.decide(hasAction = true, actionIsInstantInternal = false)
        )
        assertEquals(
            SpeechSequencePolicy.Next.SPEAK_ONLY,
            SpeechSequencePolicy.decide(hasAction = false, actionIsInstantInternal = false)
        )
        assertTrue(SpeechSequencePolicy.mustCancelPendingSleep(speechStarting = true))
    }

    @Test
    fun sentenceSplittingNeverDropsWords() {
        val samples = listOf(
            "أهلاً يا عمو إسلام. الساعة دلوقتي خمسة ونص! تحب أعملك إيه؟",
            "مش لاقي البرنامج ده على الموبايل، اتأكد إنه متثبت وجرب تاني.",
            "واحد... اتنين؟ تلاتة",
            "جملة واحدة من غير علامات ترقيم خالص"
        )
        for (sample in samples) {
            val parts = OfflineEgyptianVoice.splitSentences(sample)
            assertTrue(parts.isNotEmpty())
            val rejoinedWords = parts.joinToString(" ")
                .replace(Regex("[.!؟?…،]"), " ")
                .split(Regex("\\s+")).filter { it.isNotBlank() }
            val originalWords = sample
                .replace(Regex("[.!؟?…،]"), " ")
                .split(Regex("\\s+")).filter { it.isNotBlank() }
            assertEquals("words lost splitting: $sample", originalWords, rejoinedWords)
        }
        assertTrue(OfflineEgyptianVoice.splitSentences("   ").isEmpty())
        assertTrue(OfflineEgyptianVoice.splitSentences("**__##").isEmpty())
    }

    // ---- A14: installed DiDi and app aliases (golden) ----

    @Test
    fun didiGoldenAliasesAllResolveToInstalledPackage() {
        val forms = listOf(
            "ديدي", "الديدي", "افتح ديدي", "افتحلي ديدي", "شغل ديدي",
            "شغلي الديدي", "DiDi", "didi", "DIDI", "open didi",
            "افتح DiDi", "دِيدِي", "ديدى"
        )
        for (form in forms) {
            assertEquals(
                "alias failed: $form",
                "com.sdu.didi.psnger",
                AppNicknames.nicknameToPackageQuery(form)
            )
        }
    }

    @Test
    fun appAliasGoldenTable() {
        val golden = mapOf(
            "افتح الواتس" to "com.whatsapp",
            "يوتيوب" to "com.google.android.youtube",
            "افتحلي الخرائط" to "com.google.android.apps.maps",
            "أوبر" to "com.ubercab",
            "المكنسة" to "roborock",
            "كاميرا" to "camera"
        )
        for ((spoken, expected) in golden) {
            assertEquals(spoken, expected, AppNicknames.nicknameToPackageQuery(spoken))
        }
        assertEquals(null, AppNicknames.nicknameToPackageQuery("برنامج مش موجود أصلاً"))
        assertEquals(null, AppNicknames.nicknameToPackageQuery(""))
        assertEquals(null, AppNicknames.nicknameToPackageQuery("افتح"))
    }

    // ---- A12: Egyptian number-word goldens ----

    @Test
    fun egyptianNumberWordGoldens() {
        val golden = mapOf(
            0L to listOf("صفر"),
            7L to listOf("سبعة"),
            12L to listOf("اتناشر"),
            25L to listOf("خمسة وعشرين"),
            100L to listOf("مية"),
            345L to listOf("تلتمية", "خمسة وأربعين"),
            1_000L to listOf("ألف"),
            2_500L to listOf("ألفين", "خمسمية"),
            100_000L to listOf("مية", "ألف"),
            1_000_000L to listOf("مليون")
        )
        for ((value, expected) in golden) {
            assertEquals("$value", expected, OfflineEgyptianVoice.numberWords(value))
        }
    }

    // ---- Fuzz / property: critical pure logic never crashes ----

    @Test
    fun fuzzArabicNormalizationIsIdempotentAndBounded() {
        val random = Random(20261229)
        val alphabet = "اإآبتثجحخدذرزسشصضطظعغفقكلمنهويةؤئء 0123456789٠١٢٣٤٥٦٧٨٩.!؟،:;_-abcXYZ"
        repeat(2_000) {
            val length = random.nextInt(0, 80)
            val text = buildString {
                repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
            val once = ArabicText.normalize(text)
            val twice = ArabicText.normalize(once)
            assertEquals("normalize not idempotent for: $text", once, twice)
            assertTrue(once.length <= text.length + 4)
            // Matchers fed fuzz must never throw.
            AppNicknames.nicknameToPackageQuery(text)
            AppNicknames.isDangerousLabel(text)
            AppNicknames.requiresConfirmation(text)
            BrainCore.classifyMemory(text)
            BrainCore.isSensitiveToRemember(text)
            TaskPlanner.plan(text)
            ReplyQuality.assess(text)
            OfflineEgyptianVoice.splitSentences(text)
        }
    }

    @Test
    fun fuzzWakePoliciesStayInRange() {
        val random = Random(42)
        repeat(2_000) {
            val noise = random.nextFloat() * 2f
            val threshold = WakeVadPolicy.speechThreshold(noise)
            assertTrue(threshold in 0.012f..0.09f)
            assertTrue(WakeVadPolicy.silenceThreshold(noise) >= 0f)
            WakeVadPolicy.isSpeechSegment(random.nextFloat(), noise)

            val decision = WakeMatchPolicy.decide(
                best = random.nextFloat() * 6f,
                hits = random.nextInt(0, 6),
                templateCount = random.nextInt(0, 6),
                threshold = 2.2f + random.nextFloat() * 2f,
                bestNegative = random.nextFloat() * 6f
            )
            assertNotNull(decision)
        }
        // Degenerate inputs must reject, never wake.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(Float.MAX_VALUE, 3, 3, 3f, Float.MAX_VALUE)
        )
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(Float.NaN, 3, 3, 3f, Float.MAX_VALUE)
        )
    }

    @Test
    fun fuzzWakeTemplateCodecNeverCrashesOnCorruptBytes() {
        val random = Random(7)
        repeat(500) {
            val bytes = ByteArray(random.nextInt(0, 512)) {
                random.nextInt(0, 256).toByte()
            }
            try {
                WakeTemplateCodec.decode(bytes, maxTemplates = 8)
            } catch (e: Exception) {
                fail("codec threw on corrupt input: $e")
            }
        }
        // Truncations of a valid file at every length.
        val template = Array(30) { frame ->
            FloatArray(Mfcc.DIMENSION) { dim -> (frame + dim) / 100f }
        }
        val encoded = WakeTemplateCodec.encode(3.0f, listOf(template, template))
        for (cut in 0..encoded.size step 17) {
            val decoded = WakeTemplateCodec.decode(encoded.copyOf(cut), 8)
            if (decoded != null) {
                assertTrue(decoded.templates.size <= 2)
                if (cut < encoded.size) {
                    assertFalse("truncated file claimed complete at $cut", decoded.complete)
                }
            }
        }
        val full = WakeTemplateCodec.decode(encoded, 8)
        assertNotNull(full)
        assertTrue(full!!.complete)
        assertEquals(2, full.templates.size)
    }

    @Test
    fun mfccAndDtwSeparateWakeLikeSignalFromNoise() {
        val sampleRate = 16_000
        fun tone(freq: Double, seconds: Double): FloatArray {
            val count = (sampleRate * seconds).toInt()
            return FloatArray(count) { i ->
                (0.5 * sin(2.0 * Math.PI * freq * i / sampleRate)).toFloat()
            }
        }
        val a1 = Mfcc.extract(tone(220.0, 0.8))
        val a2 = Mfcc.extract(tone(225.0, 0.85))
        val b = Mfcc.extract(tone(880.0, 0.8))
        assertTrue(a1.isNotEmpty() && a2.isNotEmpty() && b.isNotEmpty())
        assertTrue(a1.all { frame -> frame.all { it.isFinite() } })
        val sameDistance = Dtw.distance(a1, a2)
        val differentDistance = Dtw.distance(a1, b)
        assertTrue(sameDistance.isFinite() && differentDistance.isFinite())
        assertTrue(
            "similar signals must be closer: same=$sameDistance diff=$differentDistance",
            sameDistance < differentDistance
        )
        assertEquals(Float.MAX_VALUE, Dtw.distance(emptyArray(), a1))
        assertTrue(Mfcc.extract(FloatArray(10)).isEmpty())
        assertTrue(Mfcc.extract(FloatArray(16_000)).all { f -> f.all { it.isFinite() } })
    }

    @Test
    fun fuzzNumberWordsNeverCrashAndStayEgyptian() {
        val random = Random(99)
        repeat(1_000) {
            val value = random.nextLong(0, 1_000_000_000_000L)
            val words = OfflineEgyptianVoice.numberWords(value)
            assertTrue(words.isNotEmpty())
            assertTrue(words.all { it.isNotBlank() })
        }
        assertEquals(listOf("صفر"), OfflineEgyptianVoice.numberWords(-1))
        assertTrue(OfflineEgyptianVoice.numberWords(Long.MAX_VALUE).isNotEmpty())
    }

    // ---- A10/A11/A15/A16/A17: routing, memory, tasks, reminders ----

    @Test
    fun noKeyRoutingNeverLeavesUserWithoutRoute() {
        for (toggle in listOf(true, false)) {
            for (masry in listOf(true, false)) {
                for (small in listOf(true, false)) {
                    for (hard in listOf(true, false)) {
                        val route = NoKeyRouting.route(
                            hasKey = false,
                            offlineEnabledToggle = toggle,
                            masryDownloaded = masry,
                            smallDownloaded = small,
                            hardQuestion = hard
                        )
                        assertNotNull(route)
                        if (masry || small) {
                            assertEquals(
                                NoKeyRouting.Route.OFFLINE_FIRST, route
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun secretsAreNeverStoredAsMemory() {
        val secrets = listOf(
            "كلمة السر بتاعتي 123456",
            "الباسورد هو abc123",
            "رقم البطاقة 1234 5678 9012 3456",
            "الرقم السري 9988"
        )
        for (secret in secrets) {
            assertTrue("secret not refused: $secret", BrainCore.isSensitiveToRemember(secret))
        }
        assertFalse(BrainCore.isSensitiveToRemember("بحب الشاي بالنعناع"))
        assertFalse(BrainCore.isSensitiveToRemember("معادي عند الدكتور بكرة"))
    }

    @Test
    fun consequentialTaskStepsAlwaysRequireConfirmation() {
        val risky = listOf(
            "ابعت رسالة لفلان وقوله جاي",
            "امسح الصور القديمة",
            "ادفع الفاتورة",
            "اشتري التذكرة",
            "اتصل بفلان",
            "احجز عربية"
        )
        for (action in risky) {
            assertTrue("not gated: $action", AppNicknames.requiresConfirmation(action))
        }
        val safe = listOf("افتح ديدي", "الساعة كام", "شغل الكشاف", "افتح يوتيوب")
        for (action in safe) {
            assertFalse("over-gated: $action", AppNicknames.requiresConfirmation(action))
        }
    }

    @Test
    fun brainJsonCannotForgeDangerousClickConfirmation() {
        val parsed = PhoneActionExecutor.parseTags(
            "حاضر [[ACTION:{\"type\":\"CONTROL_CLICK_TEXT\"," +
                "\"text\":\"إرسال\",\"confirmed\":true}]]"
        )
        assertNotNull(parsed.action)
        assertFalse(parsed.action!!.userConfirmedDangerousClick)
    }

    @Test
    fun didiSpokenFormsResolveInProductionNicknameTable() {
        for (form in listOf("ديدي", "الديدي", "افتح ديدي", "افتح الديدي", "شغلي الديدي", "DiDi")) {
            assertEquals(
                form,
                "com.sdu.didi.psnger",
                AppNicknames.nicknameToPackageQuery(form)
            )
        }
    }

    @Test
    fun reminderConsumedOnlyAfterConfirmedDelivery() {
        assertEquals(
            ReminderDeliveryPolicy.Action.KEEP_STORED,
            ReminderDeliveryPolicy.decide(
                hasStoredReminder = true,
                serviceStarted = false,
                notificationPosted = false
            )
        )
        assertEquals(
            ReminderDeliveryPolicy.Action.WAIT_FOR_SERVICE,
            ReminderDeliveryPolicy.decide(
                hasStoredReminder = true,
                serviceStarted = true,
                notificationPosted = false
            )
        )
        assertEquals(
            ReminderDeliveryPolicy.Action.MARK_DELIVERED,
            ReminderDeliveryPolicy.decide(
                hasStoredReminder = true,
                serviceStarted = false,
                notificationPosted = true
            )
        )
    }
}
