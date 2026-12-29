package com.kaeni.assistant

import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.service.CaptionPolicy
import com.kaeni.assistant.service.EndpointPolicy
import com.kaeni.assistant.service.EndpointTracker
import com.kaeni.assistant.service.HearingRetryPolicy
import com.kaeni.assistant.service.WakeRearmPolicy
import com.kaeni.assistant.wake.WakeConfirmTracker
import com.kaeni.assistant.wake.WakeMatchPolicy
import com.kaeni.assistant.wake.WakeShapePolicy
import com.kaeni.assistant.wake.WakeVadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for three phone-reported bugs:
 * 1) «اوقات كتير بندهله مش بيرد» — wake sensitivity, confirm
 *    window, repeated/consecutive calls, guaranteed re-arm.
 * 3) «بيقاطعني… باخد نفسي بيجاوب» — patient endpointing on both
 *    hearing paths, breath pause vs finished question.
 * 4) «الرد القديم يفضل مكتوب» — stale caption policy.
 */
class KaeniWakeEndpointTests {

    // ---------- 1) Wake matching / sensitivity ----------

    @Test
    fun genuineCallAtDefaultSensitivityWakesImmediately() {
        // 0.14.6: «مع أقل صوت يشتغل» — gate tightened to
        // 0.78+0.20*s. At the stored 0.55 slider the gate is
        // 0.89x calibrated; a clear call (distance 2.20) still
        // wakes at once, a merely-close sound does not.
        val threshold = WakeMatchPolicy.thresholdFor(3.0f, 0.55f)
        assertTrue("threshold=$threshold", threshold in 2.60f..2.75f)
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            WakeMatchPolicy.decide(
                best = 2.20f, hits = 2, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE
            )
        )
        // The old 2.55 clear-but-imperfect distance is now
        // borderline: it needs his second call, it does not
        // wake alone on a light sound.
        assertEquals(
            WakeMatchPolicy.Decision.CONFIRM_NEEDED,
            WakeMatchPolicy.decide(
                best = 2.55f, hits = 2, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE
            )
        )
    }

    @Test
    fun thresholdForIsMonotonicInSensitivity() {
        var previous = 0f
        for (sensitivity in listOf(0f, 0.25f, 0.55f, 0.8f, 1f)) {
            val threshold = WakeMatchPolicy.thresholdFor(3.0f, sensitivity)
            assertTrue(threshold > previous)
            previous = threshold
        }
        // Short custom phrases stay stricter than the main phrase.
        assertTrue(
            WakeMatchPolicy.thresholdFor(3.0f, 0.55f, strictness = 0.88f) <
                WakeMatchPolicy.thresholdFor(3.0f, 0.55f)
        )
    }

    @Test
    fun borderlineStillNeedsConfirmAndNegativeStillVetoes() {
        val threshold = WakeMatchPolicy.thresholdFor(3.0f, 0.55f)
        assertEquals(
            WakeMatchPolicy.Decision.CONFIRM_NEEDED,
            WakeMatchPolicy.decide(
                best = threshold * 0.97f, hits = 2, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE
            )
        )
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(
                best = 2.0f, hits = 3, templateCount = 3,
                threshold = threshold, bestNegative = 2.2f
            )
        )
        // One template agreeing is still not enough on its own.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            WakeMatchPolicy.decide(
                best = 2.0f, hits = 1, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE
            )
        )
    }

    @Test
    fun vadHearsQuieterCallsAndFloorRisesSlowly() {
        // Onset threshold capped and floored as before.
        // 0.14.6: faint room sounds no longer become segments.
        assertEquals(0.022f, WakeVadPolicy.speechThreshold(0.001f), 0.0001f)
        assertTrue(WakeVadPolicy.speechThreshold(0.08f) <= 0.08f)
        // A light sound at 2.95x the floor stays below onset;
        // his normal call at 4x crosses it.
        assertTrue(0.0295f < WakeVadPolicy.speechThreshold(0.01f))
        assertTrue(0.040f >= WakeVadPolicy.speechThreshold(0.01f))
        // Noise floor: rises much slower than it falls, so TV
        // between calls cannot deafen the engine.
        val risen = WakeVadPolicy.nextNoiseFloor(0.01f, 0.05f)
        val fallen = WakeVadPolicy.nextNoiseFloor(0.05f, 0.01f)
        assertTrue("risen=$risen", risen < 0.011f)
        assertTrue("fallen=$fallen", fallen < 0.049f)
        // Constant room noise is still not speech.
        assertFalse(WakeVadPolicy.isSpeechSegment(0.05f, 0.05f))
        assertTrue(WakeVadPolicy.isSpeechSegment(0.03f, 0.004f))
    }

    // ---------- 1) Repeated / consecutive calls ----------

    @Test
    fun repeatedBorderlineCallsWakeWithinConfirmWindow() {
        val tracker = WakeConfirmTracker()
        // First borderline call: no wake yet, window opens.
        assertFalse(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 1_000L
            )
        )
        // He calls again a few seconds later (he does not know a
        // second call was required): wakes.
        assertTrue(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 6_000L
            )
        )
    }

    @Test
    fun borderlineAfterWindowExpiryNeedsFreshPair() {
        val tracker = WakeConfirmTracker()
        assertFalse(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 0L
            )
        )
        // 12 s later the window is gone: still no wake…
        assertFalse(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 12_000L
            )
        )
        // …but that call opened a fresh window for the next one.
        assertTrue(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 15_000L
            )
        )
    }

    @Test
    fun noiseBetweenCallsDoesNotCancelConfirm() {
        val tracker = WakeConfirmTracker()
        assertFalse(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 0L
            )
        )
        assertFalse(
            tracker.onDecision(WakeMatchPolicy.Decision.NONE, 2_000L)
        )
        assertTrue(
            tracker.onDecision(
                WakeMatchPolicy.Decision.CONFIRM_NEEDED, 4_000L
            )
        )
    }

    @Test
    fun consecutiveWakeCyclesNeverSwallowEachOther() {
        val tracker = WakeConfirmTracker()
        var now = 0L
        // Five full cycles: call → wake → (interaction) → re-arm →
        // call again almost immediately. Every call must wake.
        repeat(5) { cycle ->
            tracker.resetForNewSession()
            assertTrue(
                "cycle $cycle swallowed",
                tracker.onDecision(WakeMatchPolicy.Decision.WAKE, now)
            )
            now += 800L // slept/errored and he called right back
        }
    }

    @Test
    fun sameUtteranceCannotDoubleTriggerWithinSession() {
        val tracker = WakeConfirmTracker()
        assertTrue(
            tracker.onDecision(WakeMatchPolicy.Decision.WAKE, 10_000L)
        )
        assertFalse(
            tracker.onDecision(WakeMatchPolicy.Decision.WAKE, 10_400L)
        )
        assertTrue(
            tracker.onDecision(WakeMatchPolicy.Decision.WAKE, 12_000L)
        )
    }

    // ---------- 1) Guaranteed re-arm decision ----------

    private fun rearm(
        enabledByUser: Boolean = true,
        wakeEnabled: Boolean = true,
        sleeping: Boolean = true,
        micPermission: Boolean = true,
        micBusy: Boolean = false,
        enrolling: Boolean = false,
        templateCount: Int = 3,
        screenInteractive: Boolean = false,
        deskMode: Boolean = false,
        recognizerAvailable: Boolean = true
    ) = WakeRearmPolicy.decide(
        enabledByUser, wakeEnabled, sleeping, micPermission, micBusy,
        enrolling, templateCount, screenInteractive, deskMode,
        recognizerAvailable
    )

    @Test
    fun rearmArmsEngineAfterEveryCycleWhenSleeping() {
        // After sleep / error / speech end the state is the same:
        // sleeping + enabled + templates → armed, every time.
        repeat(10) {
            assertEquals(WakeRearmPolicy.Action.ARM_ENGINE, rearm())
        }
        assertTrue(WakeRearmPolicy.isArmed(rearm()))
    }

    @Test
    fun rearmReportsEveryBlockingReason() {
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_DISABLED_BY_USER,
            rearm(enabledByUser = false)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_WAKE_OFF,
            rearm(wakeEnabled = false)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_NOT_SLEEPING,
            rearm(sleeping = false)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_NO_MIC_PERMISSION,
            rearm(micPermission = false)
        )
        assertEquals(
            WakeRearmPolicy.Action.WAIT_MIC_BUSY,
            rearm(micBusy = true)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_ENROLLING,
            rearm(enrolling = true)
        )
        assertEquals(
            WakeRearmPolicy.Action.NEED_ENGINE,
            rearm(templateCount = -1)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_NO_TEMPLATES_SCREEN_OFF,
            rearm(templateCount = 0, screenInteractive = false)
        )
        assertEquals(
            WakeRearmPolicy.Action.ARM_RECOGNIZER,
            rearm(templateCount = 0, screenInteractive = true)
        )
        assertEquals(
            WakeRearmPolicy.Action.BLOCKED_NO_RECOGNIZER,
            rearm(
                templateCount = 0, screenInteractive = true,
                recognizerAvailable = false
            )
        )
        // Desk mode keeps the recognizer fallback alive screen-off.
        assertEquals(
            WakeRearmPolicy.Action.ARM_RECOGNIZER,
            rearm(
                templateCount = 0, screenInteractive = false,
                deskMode = true
            )
        )
    }

    // ---------- 3) Patient endpointing ----------

    @Test
    fun requiredSilenceIsTwoAndHalfToThreeSeconds() {
        assertTrue(EndpointPolicy.requiredSilenceMs(500L) in 2_500L..3_000L)
        assertTrue(EndpointPolicy.requiredSilenceMs(4_000L) in 2_500L..3_200L)
        // Mid-thought endings wait longer than finished sentences.
        assertTrue(
            EndpointPolicy.requiredSilenceMs(4_000L, "افتحلي النور عشان") >
                EndpointPolicy.requiredSilenceMs(4_000L, "افتحلي النور")
        )
        assertTrue(EndpointPolicy.looksIncomplete("عايز أقولك بس"))
        assertTrue(EndpointPolicy.looksIncomplete("شغل التكييف لما"))
        assertFalse(EndpointPolicy.looksIncomplete("افتح النور"))
        assertFalse(EndpointPolicy.looksIncomplete("الساعة كام دلوقتي"))
        // Google hints carry the same patience.
        assertTrue(EndpointPolicy.GOOGLE_COMPLETE_SILENCE_MS >= 2_500L)
        assertTrue(
            EndpointPolicy.GOOGLE_POSSIBLY_COMPLETE_SILENCE_MS >= 2_500L
        )
        assertEquals(20_000L, EndpointPolicy.MAX_UTTERANCE_MS)
    }

    @Test
    fun breathPauseDoesNotEndTheTurn() {
        val tracker = EndpointTracker()
        val gate = 1000f
        // 1.5 s of speech in 100 ms chunks.
        repeat(15) {
            assertEquals(
                EndpointTracker.Decision.CONTINUE,
                tracker.feed(rms = 2000f, speechGate = gate, chunkMs = 100L)
            )
        }
        // Breath pause: 1.8 s of near-silence, then he resumes.
        // The old 1.2 s endpoint answered right here.
        repeat(18) {
            assertEquals(
                EndpointTracker.Decision.CONTINUE,
                tracker.feed(rms = 100f, speechGate = gate, chunkMs = 100L)
            )
        }
        repeat(10) {
            assertEquals(
                EndpointTracker.Decision.CONTINUE,
                tracker.feed(rms = 2000f, speechGate = gate, chunkMs = 100L)
            )
        }
        // Now a real finish: silence must reach the full patience.
        var decision = EndpointTracker.Decision.CONTINUE
        var silentChunks = 0
        while (decision == EndpointTracker.Decision.CONTINUE &&
            silentChunks < 60
        ) {
            decision = tracker.feed(100f, gate, 100L)
            silentChunks++
        }
        assertEquals(EndpointTracker.Decision.ENDPOINT, decision)
        assertTrue(
            "endpointed after only ${silentChunks * 100}ms silence",
            silentChunks * 100 >= 2_500
        )
    }

    @Test
    fun breathNoiseSlowsButDoesNotBlockEndpoint() {
        val tracker = EndpointTracker()
        val gate = 1000f
        repeat(10) { tracker.feed(2000f, gate, 100L) }
        // Continuous breath-level noise (rms just under the gate):
        // silence accumulates at half rate, so endpoint takes
        // roughly twice the patience — but it does endpoint.
        var decision = EndpointTracker.Decision.CONTINUE
        var chunks = 0
        while (decision == EndpointTracker.Decision.CONTINUE && chunks < 200) {
            decision = tracker.feed(600f, gate, 100L)
            chunks++
        }
        assertEquals(EndpointTracker.Decision.ENDPOINT, decision)
        assertTrue(chunks * 100 > 3_000)
    }

    @Test
    fun noSpeechAndMaxLengthCeilingsHold() {
        val silent = EndpointTracker()
        var decision = EndpointTracker.Decision.CONTINUE
        var chunks = 0
        while (decision == EndpointTracker.Decision.CONTINUE && chunks < 200) {
            decision = silent.feed(50f, 1000f, 100L)
            chunks++
        }
        assertEquals(EndpointTracker.Decision.NO_SPEECH_TIMEOUT, decision)
        assertTrue(chunks * 100 in 6_500..6_600)

        val talker = EndpointTracker()
        decision = EndpointTracker.Decision.CONTINUE
        chunks = 0
        while (decision == EndpointTracker.Decision.CONTINUE && chunks < 400) {
            // Speech with short pauses, never a full silence.
            val rms = if (chunks % 20 < 15) 2000f else 100f
            decision = talker.feed(rms, 1000f, 100L)
            chunks++
        }
        assertEquals(EndpointTracker.Decision.MAX_LENGTH, decision)
        assertTrue(chunks * 100 in 20_000..20_100)
    }

    @Test
    fun googleEarlyEndpointIsHeldForContinuation() {
        // Recognizer endpointed after only 900 ms of silence:
        // hold and reopen instead of answering half a question.
        assertTrue(
            EndpointPolicy.shouldHoldForContinuation(
                transcript = "افتحلي النور عشان",
                silenceSinceSpeechMs = 900L,
                speechMs = 1_800L,
                alreadyContinued = false
            )
        )
        // Enough silence already passed: answer now.
        assertFalse(
            EndpointPolicy.shouldHoldForContinuation(
                transcript = "افتح النور",
                silenceSinceSpeechMs = 3_000L,
                speechMs = 1_000L,
                alreadyContinued = false
            )
        )
        // Only one continuation, and never past the ceiling.
        assertFalse(
            EndpointPolicy.shouldHoldForContinuation(
                transcript = "افتحلي النور عشان",
                silenceSinceSpeechMs = 100L,
                speechMs = 1_800L,
                alreadyContinued = true
            )
        )
        assertFalse(
            EndpointPolicy.shouldHoldForContinuation(
                transcript = "كلام طويل",
                silenceSinceSpeechMs = 100L,
                speechMs = EndpointPolicy.MAX_UTTERANCE_MS,
                alreadyContinued = false
            )
        )
        // Continuation wait is only the patience still owed.
        val wait = EndpointPolicy.continuationWaitMs(
            transcript = "افتح النور",
            silenceSinceSpeechMs = 900L,
            speechMs = 1_000L
        )
        assertTrue(wait in 900L..3_000L)
        assertTrue(900L + wait >= 2_500L)
    }

    @Test
    fun continuationMergeDropsRepeatedOverlap() {
        assertEquals(
            "افتح النور بتاع الصالة",
            EndpointPolicy.mergeContinuation(
                "افتح النور", "النور بتاع الصالة"
            )
        )
        assertEquals(
            "افتح النور عشان ضلمة",
            EndpointPolicy.mergeContinuation("افتح النور عشان", "ضلمة")
        )
        assertEquals(
            "افتح النور",
            EndpointPolicy.mergeContinuation("افتح النور", "")
        )
        assertEquals(
            "افتح النور",
            EndpointPolicy.mergeContinuation("", "افتح النور")
        )
    }

    // ---------- 4) Stale reply caption ----------

    @Test
    fun oldReplyNeverShowsWhileListeningOrSleeping() {
        val oldReply = "تمام يا صاحبي، فتحت النور"
        assertEquals(
            "",
            CaptionPolicy.caption(
                RobotState.LISTENING, "", "", oldReply
            )
        )
        assertEquals(
            "",
            CaptionPolicy.caption(
                RobotState.SLEEPING, "", "", oldReply
            )
        )
        // While listening, only his live words show.
        assertEquals(
            "افتح التكييف",
            CaptionPolicy.caption(
                RobotState.LISTENING, "", "افتح التكييف", oldReply
            )
        )
        // The reply is current only while produced/spoken.
        assertEquals(
            oldReply,
            CaptionPolicy.caption(
                RobotState.SPEAKING, "", "", oldReply
            )
        )
        assertEquals(
            oldReply,
            CaptionPolicy.caption(
                RobotState.THINKING, "", "", oldReply
            )
        )
        // Errors show the error, not the old reply.
        assertEquals(
            "مسمعتش كلام واضح",
            CaptionPolicy.caption(
                RobotState.ERROR, "مسمعتش كلام واضح", "", oldReply
            )
        )
        // His question shows only while thinking about it.
        assertTrue(
            CaptionPolicy.showUserText(RobotState.THINKING, "افتح النور")
        )
        assertFalse(
            CaptionPolicy.showUserText(RobotState.LISTENING, "افتح النور")
        )
        assertFalse(
            CaptionPolicy.showUserText(RobotState.SLEEPING, "افتح النور")
        )
    }

    // ---------- 1b) Video speech ending in كاف/«كو» must not wake ----------

    @Test
    fun shortPhraseNeedsClearlyStrongMatchToWakeAtOnce() {
        val threshold = WakeMatchPolicy.thresholdFor(
            3.0f, 0.55f, strictness = 0.80f
        )
        // Inside the gate but not clearly strong: confirm band,
        // where a video ending in «كو» cannot wake him alone.
        assertEquals(
            WakeMatchPolicy.Decision.CONFIRM_NEEDED,
            WakeMatchPolicy.decide(
                best = threshold * 0.90f, hits = 3, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE,
                shortPhrase = true
            )
        )
        // His real, clear short call still wakes immediately.
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            WakeMatchPolicy.decide(
                best = threshold * 0.75f, hits = 3, templateCount = 3,
                threshold = threshold, bestNegative = Float.MAX_VALUE,
                shortPhrase = true
            )
        )
        // Tail-only shape or faint energy: rejected outright,
        // never confirmable by a repeated video ending.
        for (shapeOk in listOf(true, false)) {
            for (energyOk in listOf(true, false)) {
                if (shapeOk && energyOk) continue
                assertEquals(
                    WakeMatchPolicy.Decision.NONE,
                    WakeMatchPolicy.decide(
                        best = threshold * 0.6f, hits = 3,
                        templateCount = 3, threshold = threshold,
                        bestNegative = Float.MAX_VALUE,
                        shortPhrase = true,
                        shapeOk = shapeOk, energyOk = energyOk
                    )
                )
            }
        }
    }

    @Test
    fun durationWindowsRejectTailWordAndVideoSentence() {
        // Frame-count window: lone final word too short, whole
        // sentence too long, for the short phrase.
        assertFalse(WakeMatchPolicy.durationRatioAllowed(0.55f, true))
        assertFalse(WakeMatchPolicy.durationRatioAllowed(1.80f, true))
        assertTrue(WakeMatchPolicy.durationRatioAllowed(1.0f, true))
        assertTrue(WakeMatchPolicy.durationRatioAllowed(0.80f, true))
        // Main phrase window tightened in 0.14.6, still wider
        // than the short phrase.
        assertFalse(WakeMatchPolicy.durationRatioAllowed(0.60f, false))
        assertTrue(WakeMatchPolicy.durationRatioAllowed(0.70f, false))
        assertTrue(WakeMatchPolicy.durationRatioAllowed(1.50f, false))
        assertFalse(WakeMatchPolicy.durationRatioAllowed(1.60f, false))
        assertFalse(WakeMatchPolicy.durationRatioAllowed(2.0f, false))

        // Speech-span window (template ~140 frames ≈ 740 ms of
        // speech): «كو» alone (~320 ms) and a sentence ending in
        // كاف (~1.8 s) are both rejected; his call, fast or slow,
        // passes.
        assertFalse(
            WakeMatchPolicy.speechDurationAllowed(320L, 140, true)
        )
        assertFalse(
            WakeMatchPolicy.speechDurationAllowed(1_800L, 140, true)
        )
        assertFalse(
            WakeMatchPolicy.speechDurationAllowed(450L, 140, true)
        )
        assertTrue(
            WakeMatchPolicy.speechDurationAllowed(700L, 140, true)
        )
        assertTrue(
            WakeMatchPolicy.speechDurationAllowed(1_000L, 140, true)
        )
        assertTrue(
            WakeMatchPolicy.speechDurationAllowed(550L, 140, true)
        )
        // Unknown speech span never rejects on a guess.
        assertTrue(WakeMatchPolicy.speechDurationAllowed(0L, 140, true))
    }

    @Test
    fun shortPhraseEnergyFloorRejectsDistantVideoTail() {
        // 0.14.6: energy floor applies to EVERY phrase.
        // Faint segment barely above the room: rejected for
        // both the short and the main phrase.
        assertFalse(WakeMatchPolicy.energyOk(0.015f, 0.030f, 0.008f, true))
        assertFalse(WakeMatchPolicy.energyOk(0.025f, 0.050f, 0.020f, true))
        assertFalse(WakeMatchPolicy.energyOk(0.015f, 0.030f, 0.008f, false))
        // Average loud enough but flat/faint peak: rejected.
        assertFalse(WakeMatchPolicy.energyOk(0.030f, 0.032f, 0.008f, false))
        // His normal-voice call passes comfortably, near or far.
        assertTrue(WakeMatchPolicy.energyOk(0.05f, 0.09f, 0.008f, true))
        assertTrue(WakeMatchPolicy.energyOk(0.05f, 0.09f, 0.020f, true))
        assertTrue(WakeMatchPolicy.energyOk(0.035f, 0.06f, 0.008f, false))
    }

    private fun syntheticPhrase(
        head: Float, middle: Float, tail: Float
    ): Array<FloatArray> = Array(100) { frame ->
        val value = when {
            frame < 40 -> head
            frame < 60 -> middle
            else -> tail
        }
        FloatArray(24) { value }
    }

    @Test
    fun shapeCheckRejectsTailOnlyMatch() {
        val template = syntheticPhrase(head = 0f, middle = 1f, tail = 2f)
        // Identical phrase: passes for both phrase kinds.
        assertTrue(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(0f, 1f, 2f), template, 3.0f, true
            )
        )
        assertTrue(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(0f, 1f, 2f), template, 3.0f, false
            )
        )
        // Video sentence ending in «كو»: tail matches, beginning
        // is completely different speech → rejected.
        assertFalse(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(5f, 1f, 2f), template, 3.0f, true
            )
        )
        assertFalse(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(5f, 1f, 2f), template, 3.0f, false
            )
        )
        // Sentence ending in كاف with a different tail shape too.
        assertFalse(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(5f, 4f, 2f), template, 3.0f, true
            )
        )
        // Genuine call with modest voice variation still passes.
        assertTrue(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(0.3f, 1.2f, 2.3f), template, 3.0f, true
            )
        )
        assertTrue(
            WakeShapePolicy.headTailOk(
                syntheticPhrase(-0.3f, 0.8f, 1.7f), template, 3.0f, false
            )
        )
    }

    @Test
    fun repeatedVideoEndingsNeverAddUpToWake() {
        // Simulate the reported pattern: video sentences ending
        // in كاف/«كو» every few seconds. Each is shape-rejected,
        // so the confirm tracker never even opens a window.
        val tracker = WakeConfirmTracker()
        var now = 0L
        repeat(10) {
            val decision = WakeMatchPolicy.decide(
                best = 1.8f, hits = 3, templateCount = 3,
                threshold = 2.3f, bestNegative = Float.MAX_VALUE,
                shortPhrase = true, shapeOk = false, energyOk = true
            )
            assertEquals(WakeMatchPolicy.Decision.NONE, decision)
            assertFalse(tracker.onDecision(decision, now))
            now += 4_000L
        }
        // And his real call right after the video still wakes.
        tracker.resetForNewSession()
        assertTrue(
            tracker.onDecision(WakeMatchPolicy.Decision.WAKE, now)
        )
    }

    // ---------- 3b) «مسمعتكش كويس» recovery ----------

    @Test
    fun hearingFailureRetriesOtherEngineSilently() {
        // Google heard nothing, Midad available: switch silently,
        // no spoken «قولها تاني», no re-wake needed.
        assertEquals(
            HearingRetryPolicy.Action.RETRY_OTHER_ENGINE,
            HearingRetryPolicy.decide(
                attemptsMade = 1,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = true,
                partialTranscript = "",
                askedMissingPartAlready = false
            )
        )
        assertEquals(
            HearingRetryPolicy.Action.RETRY_OTHER_ENGINE,
            HearingRetryPolicy.decide(
                attemptsMade = 2,
                failedEngine = HearingRetryPolicy.Engine.MIDAD,
                otherEngineAvailable = true,
                partialTranscript = "",
                askedMissingPartAlready = false
            )
        )
        // No other engine: one same-engine retry, then stop.
        assertEquals(
            HearingRetryPolicy.Action.RETRY_SAME_ENGINE,
            HearingRetryPolicy.decide(
                attemptsMade = 1,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = false,
                partialTranscript = "",
                askedMissingPartAlready = false
            )
        )
        assertEquals(
            HearingRetryPolicy.Action.GIVE_UP,
            HearingRetryPolicy.decide(
                attemptsMade = 2,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = false,
                partialTranscript = "",
                askedMissingPartAlready = false
            )
        )
    }

    @Test
    fun hearingAttemptsAreCappedAndFatalGivesUp() {
        assertEquals(
            HearingRetryPolicy.Action.GIVE_UP,
            HearingRetryPolicy.decide(
                attemptsMade = HearingRetryPolicy.MAX_ATTEMPTS,
                failedEngine = HearingRetryPolicy.Engine.MIDAD,
                otherEngineAvailable = true,
                partialTranscript = "",
                askedMissingPartAlready = false
            )
        )
        assertEquals(
            HearingRetryPolicy.Action.GIVE_UP,
            HearingRetryPolicy.decide(
                attemptsMade = 1,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = true,
                partialTranscript = "",
                askedMissingPartAlready = false,
                fatal = true
            )
        )
    }

    @Test
    fun partialHearingAsksOnlyForMissingPartOnce() {
        assertEquals(
            HearingRetryPolicy.Action.ASK_MISSING_PART,
            HearingRetryPolicy.decide(
                attemptsMade = 1,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = true,
                partialTranscript = "افتحلي النور عشان",
                askedMissingPartAlready = false
            )
        )
        // Already asked once: fall through to engine retry / cap,
        // never ask in a loop.
        assertEquals(
            HearingRetryPolicy.Action.RETRY_OTHER_ENGINE,
            HearingRetryPolicy.decide(
                attemptsMade = 2,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = true,
                partialTranscript = "افتحلي النور عشان",
                askedMissingPartAlready = true
            )
        )
        // A complete partial is not a missing-part case.
        assertEquals(
            HearingRetryPolicy.Action.RETRY_OTHER_ENGINE,
            HearingRetryPolicy.decide(
                attemptsMade = 1,
                failedEngine = HearingRetryPolicy.Engine.GOOGLE,
                otherEngineAvailable = true,
                partialTranscript = "افتح النور",
                askedMissingPartAlready = false
            )
        )
    }

    @Test
    fun hearingFailureReasonsAreClassified() {
        assertEquals(
            "low_volume",
            HearingRetryPolicy.googleFailureReason(7, 0, 0.5f, 0L)
        )
        assertEquals(
            "clipped_or_too_short",
            HearingRetryPolicy.googleFailureReason(7, 0, 6f, 200L)
        )
        assertEquals(
            "network",
            HearingRetryPolicy.googleFailureReason(2, 0, 6f, 900L)
        )
        assertEquals(
            "recognizer_busy",
            HearingRetryPolicy.googleFailureReason(8, 0, 6f, 0L)
        )
        assertEquals(
            "permission",
            HearingRetryPolicy.googleFailureReason(9, 0, 6f, 0L)
        )
        assertEquals(
            "partial_only",
            HearingRetryPolicy.googleFailureReason(7, 12, 6f, 900L)
        )
        assertEquals(
            "low_volume_or_no_speech",
            HearingRetryPolicy.midadFailureReason(
                heardSpeech = false, speechMs = 0L,
                peakRms = 200f, speechGate = 400f,
                transcribedBlank = false
            )
        )
        assertEquals(
            "model_blank",
            HearingRetryPolicy.midadFailureReason(
                heardSpeech = true, speechMs = 1_500L,
                peakRms = 2_000f, speechGate = 400f,
                transcribedBlank = true
            )
        )
        assertEquals(
            "clipped_or_too_short",
            HearingRetryPolicy.midadFailureReason(
                heardSpeech = true, speechMs = 200L,
                peakRms = 2_000f, speechGate = 400f,
                transcribedBlank = true
            )
        )
    }

    @Test
    fun fastSlowAndBreathSpeechAllEndpointPatiently() {
        val gate = 1000f
        fun runTracker(chunks: List<Float>): EndpointTracker.Decision {
            val tracker = EndpointTracker()
            var decision = EndpointTracker.Decision.CONTINUE
            for (rms in chunks) {
                decision = tracker.feed(rms, gate, 100L)
                if (decision != EndpointTracker.Decision.CONTINUE) break
            }
            return decision
        }
        // Fast short command, then silence: endpoints, not before
        // the full patience.
        val fast = List(8) { 2500f } + List(40) { 100f }
        assertEquals(
            EndpointTracker.Decision.ENDPOINT, runTracker(fast)
        )
        // Slow speech with 1 s pauses between words: never cut.
        val slow = mutableListOf<Float>()
        repeat(4) {
            slow += List(6) { 2000f }
            slow += List(10) { 100f }
        }
        slow += List(40) { 100f }
        assertEquals(
            EndpointTracker.Decision.ENDPOINT, runTracker(slow)
        )
        // Breath-level noise between phrases, then finish.
        val breath = List(12) { 2000f } + List(15) { 600f } +
            List(12) { 2000f } + List(40) { 100f }
        assertEquals(
            EndpointTracker.Decision.ENDPOINT, runTracker(breath)
        )
        // Slow to start speaking after waking: still heard.
        val lateStart = List(40) { 80f } + List(10) { 2000f } +
            List(40) { 100f }
        assertEquals(
            EndpointTracker.Decision.ENDPOINT, runTracker(lateStart)
        )
    }
}
