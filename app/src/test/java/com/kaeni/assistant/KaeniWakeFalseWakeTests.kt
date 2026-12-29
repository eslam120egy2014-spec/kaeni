package com.kaeni.assistant

import com.kaeni.assistant.wake.WakeMatchPolicy
import com.kaeni.assistant.wake.WakeShapePolicy
import com.kaeni.assistant.wake.WakeVadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.14.6 false-wake simulation: «لسه برضه كل شوية مع أقل صوت
 * يشتغل الأوامر الصوتية بتاعته». Policy-level scenarios for
 * faint sounds, room noise, video speech, كاف/«كو» endings, and
 * his real call at different loudness/distance. Device audio
 * remains UNPROVEN until tried on his phone.
 */
class KaeniWakeFalseWakeTests {

    private val threshold = WakeMatchPolicy.thresholdFor(3.0f, 0.55f)

    private fun decide(
        bestRatio: Float,
        segmentRms: Float,
        peakRms: Float,
        noiseFloor: Float,
        shortPhrase: Boolean = false,
        shapeOk: Boolean = true,
        bestSessionNegativeRatio: Float = Float.MAX_VALUE
    ): WakeMatchPolicy.Decision {
        val energyOk = WakeMatchPolicy.energyOk(
            segmentRms, peakRms, noiseFloor, shortPhrase
        )
        return WakeMatchPolicy.decide(
            best = threshold * bestRatio,
            hits = 3,
            templateCount = 3,
            threshold = threshold,
            bestNegative = Float.MAX_VALUE,
            bestSessionNegative = if (
                bestSessionNegativeRatio == Float.MAX_VALUE
            ) {
                Float.MAX_VALUE
            } else {
                threshold * bestSessionNegativeRatio
            },
            shortPhrase = shortPhrase,
            shapeOk = shapeOk,
            energyOk = energyOk
        )
    }

    @Test
    fun faintSoundNeverWakesEvenWithPerfectShape() {
        // Light sound / distant TV: shape matches, energy does not.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            decide(0.60f, segmentRms = 0.014f, peakRms = 0.025f, noiseFloor = 0.006f)
        )
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            decide(0.60f, segmentRms = 0.014f, peakRms = 0.025f, noiseFloor = 0.006f, shortPhrase = true)
        )
        // Faint sounds do not even become VAD segments.
        assertTrue(0.014f < WakeVadPolicy.speechThreshold(0.006f))
        assertFalse(WakeVadPolicy.isSpeechSegment(0.014f, 0.006f))
    }

    @Test
    fun roomNoiseAndFlatHumAreRejected() {
        // Constant hum slightly above the floor: no SNR, no peak.
        assertFalse(WakeVadPolicy.isSpeechSegment(0.030f, 0.020f))
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            decide(0.70f, segmentRms = 0.030f, peakRms = 0.033f, noiseFloor = 0.020f)
        )
    }

    @Test
    fun videoSpeechEndingInKafOrKoDoesNotWake() {
        // Tail matches, head does not: shape rejects outright,
        // however loud the video is.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            decide(
                0.65f, segmentRms = 0.06f, peakRms = 0.11f,
                noiseFloor = 0.008f, shortPhrase = true, shapeOk = false
            )
        )
        // A whole sentence is too long; «كو» alone is too short.
        assertFalse(WakeMatchPolicy.durationRatioAllowed(1.80f, true))
        assertFalse(WakeMatchPolicy.speechDurationAllowed(320L, 140, true))
        assertFalse(WakeMatchPolicy.speechDurationAllowed(1_800L, 140, true))
        // Synthetic head/tail: video beginning differs.
        val template = Array(100) { frame ->
            FloatArray(24) { if (frame < 40) 0f else if (frame < 60) 1f else 2f }
        }
        val videoTail = Array(100) { frame ->
            FloatArray(24) { if (frame < 40) 5f else if (frame < 60) 1f else 2f }
        }
        assertFalse(
            WakeShapePolicy.headTailOk(videoTail, template, threshold, true)
        )
        assertFalse(
            WakeShapePolicy.headTailOk(videoTail, template, threshold, false)
        )
    }

    @Test
    fun hisRealCallWakesNearAndFar() {
        // Near, normal voice: strong match wakes at once.
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            decide(0.70f, segmentRms = 0.07f, peakRms = 0.13f, noiseFloor = 0.006f)
        )
        // Across the room, quieter but clearly above the room:
        // still wakes (balance against «بندهله مش بيرد»).
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            decide(0.75f, segmentRms = 0.032f, peakRms = 0.058f, noiseFloor = 0.006f)
        )
        // Farther / less perfect: borderline needs his second
        // call, it is not silently swallowed forever.
        assertEquals(
            WakeMatchPolicy.Decision.CONFIRM_NEEDED,
            decide(0.92f, segmentRms = 0.032f, peakRms = 0.058f, noiseFloor = 0.006f)
        )
        // Short phrase, clear and loud: wakes.
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            decide(
                0.70f, segmentRms = 0.06f, peakRms = 0.11f,
                noiseFloor = 0.006f, shortPhrase = true
            )
        )
    }

    @Test
    fun sessionAutoNegativeVetoesOnlyWhenClearlyCloser() {
        // Same TV sound learned this session, much closer to the
        // learned negative than to his phrase: vetoed.
        assertEquals(
            WakeMatchPolicy.Decision.NONE,
            decide(
                0.80f, segmentRms = 0.06f, peakRms = 0.11f,
                noiseFloor = 0.006f, bestSessionNegativeRatio = 0.55f
            )
        )
        // His real call, session negative merely nearby: the
        // auto-negative must not swallow it.
        assertEquals(
            WakeMatchPolicy.Decision.WAKE,
            decide(
                0.70f, segmentRms = 0.07f, peakRms = 0.13f,
                noiseFloor = 0.006f, bestSessionNegativeRatio = 0.75f
            )
        )
    }

    @Test
    fun defaultSensitivityIsStricterThanBefore() {
        // New default slider 0.45 and the tighter mapping: the
        // default gate is well under the old 0.96x calibrated.
        val defaultGate = WakeMatchPolicy.thresholdFor(3.0f, 0.45f)
        assertTrue(defaultGate < 3.0f * 0.90f)
        // Slider still works: max sensitivity loosens, min tightens.
        assertTrue(
            WakeMatchPolicy.thresholdFor(3.0f, 1f) >
                WakeMatchPolicy.thresholdFor(3.0f, 0f)
        )
    }
}
