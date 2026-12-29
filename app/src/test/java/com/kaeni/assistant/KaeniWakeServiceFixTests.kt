package com.kaeni.assistant

import com.kaeni.assistant.service.NotificationClassifier
import com.kaeni.assistant.service.RecentNotificationDedupe
import com.kaeni.assistant.service.ReminderDeliveryPolicy
import com.kaeni.assistant.service.WakeCandidateMatcher
import com.kaeni.assistant.wake.Dtw
import com.kaeni.assistant.wake.WakeTemplateCodec
import com.kaeni.assistant.wake.WakeVadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the service/wake-word robustness fixes.
 * Pure logic only: no Android runtime needed.
 */
class KaeniWakeServiceFixTests {

    private fun frames(count: Int, value: Float = 0f): Array<FloatArray> =
        Array(count) { FloatArray(24) { value } }

    // ---- DTW length-ratio band ----

    @Test
    fun dtwReachesEndpointAtMaxAllowedLengthRatio() {
        // The matcher admits ratios 0.55..1.7; DTW must not return
        // MAX_VALUE inside that range (old band = max/4 could not
        // reach the endpoint at 1.7x).
        val slow = frames(170)
        val normal = frames(100)
        val distance = Dtw.distance(slow, normal)
        assertTrue(distance.isFinite())
        assertTrue(distance < Float.MAX_VALUE)
        assertEquals(0f, distance, 0.001f)

        val fast = frames(55)
        val reverse = Dtw.distance(fast, normal)
        assertTrue(reverse.isFinite())
        assertTrue(reverse < Float.MAX_VALUE)
    }

    @Test
    fun dtwStillSeparatesDifferentSequences() {
        val a = frames(60, value = 0f)
        val b = frames(60, value = 3f)
        assertTrue(Dtw.distance(a, b) > 1f)
        assertEquals(Float.MAX_VALUE, Dtw.distance(emptyArray(), b))
    }

    // ---- Template codec completeness ----

    @Test
    fun codecMarksTruncatedFileIncomplete() {
        val template = frames(30)
        val bytes = WakeTemplateCodec.encode(3.0f, listOf(template, template))
        val complete = WakeTemplateCodec.decode(bytes, maxTemplates = 8)
        assertNotNull(complete)
        assertTrue(complete!!.complete)
        assertEquals(2, complete.templates.size)

        val truncated = WakeTemplateCodec.decode(
            bytes.copyOf(bytes.size - 40),
            maxTemplates = 8
        )
        assertNotNull(truncated)
        // Partial data stays usable, but must be flagged so a
        // complete .bak holding more samples can win over it.
        assertFalse(truncated!!.complete)
        assertTrue(truncated.templates.size >= 1)
    }

    // ---- VAD thresholds / SNR gate ----

    @Test
    fun vadThresholdIsCappedInLoudRooms() {
        // noiseFloor 0.08 * 3.2 = 0.256 used to deafen the engine.
        assertTrue(WakeVadPolicy.speechThreshold(0.08f) <= 0.09f)
        // 0.14.6: faint-sound floor raised so light noise never segments.
        assertEquals(0.022f, WakeVadPolicy.speechThreshold(0.001f), 0.0001f)
    }

    @Test
    fun vadSnrGateRejectsConstantNoise() {
        assertFalse(WakeVadPolicy.isSpeechSegment(segmentRms = 0.05f, noiseFloor = 0.05f))
        assertFalse(WakeVadPolicy.isSpeechSegment(segmentRms = 0.09f, noiseFloor = 0.05f))
        assertTrue(WakeVadPolicy.isSpeechSegment(segmentRms = 0.11f, noiseFloor = 0.05f))
        assertTrue(WakeVadPolicy.isSpeechSegment(segmentRms = 0.03f, noiseFloor = 0.004f))
    }

    // ---- Recognizer-fallback wake phrase position ----

    @Test
    fun wakePhraseMustStartUtterance() {
        val phrases = listOf("يا كائني")
        assertEquals(
            "الساعه كام",
            WakeCandidateMatcher.remainderAfterWakePhrase(
                rawTokens = listOf("يا", "كائني", "الساعه", "كام"),
                normalizedTokens = listOf("يا", "كائني", "الساعه", "كام"),
                normalizedWakePhrases = phrases
            )
        )
        // Mentioned mid-sentence (TV / conversation): no wake.
        assertNull(
            WakeCandidateMatcher.remainderAfterWakePhrase(
                rawTokens = listOf("قال", "يا", "كائني", "امبارح"),
                normalizedTokens = listOf("قال", "يا", "كائني", "امبارح"),
                normalizedWakePhrases = phrases
            )
        )
        // «اصحى يا كائني» prefix still wakes, remainder is the command.
        assertEquals(
            "افتح يوتيوب",
            WakeCandidateMatcher.remainderAfterWakePhrase(
                rawTokens = listOf("اصحى", "يا", "كائني", "افتح", "يوتيوب"),
                normalizedTokens = listOf("اصحي", "يا", "كائني", "افتح", "يوتيوب"),
                normalizedWakePhrases = phrases
            )
        )
        // Bare call: empty remainder means "wake and listen".
        assertEquals(
            "",
            WakeCandidateMatcher.remainderAfterWakePhrase(
                rawTokens = listOf("يا", "كائني"),
                normalizedTokens = listOf("يا", "كائني"),
                normalizedWakePhrases = phrases
            )
        )
    }

    // ---- Notification classification ----

    @Test
    fun dialerAloneIsNotAMissedCall() {
        assertNull(
            NotificationClassifier.describe(
                pkg = "com.google.android.dialer",
                category = "call",
                title = "مكالمة جارية",
                text = "00:42"
            )
        )
        assertNull(
            NotificationClassifier.describe(
                pkg = "com.android.server.telecom",
                category = null,
                title = "انتهت المكالمة",
                text = ""
            )
        )
        assertEquals(
            "مكالمة فائتة من أحمد.",
            NotificationClassifier.describe(
                pkg = "com.google.android.dialer",
                category = "missed_call",
                title = "أحمد",
                text = ""
            )
        )
        assertEquals(
            "مكالمة فائتة من أحمد.",
            NotificationClassifier.describe(
                pkg = "com.google.android.dialer",
                category = null,
                title = "مكالمة فائتة",
                text = "أحمد"
            )
        )
    }

    @Test
    fun whatsappAndReminderClassificationUnchanged() {
        assertEquals(
            "رسالة واتساب من سلمى: أهلا",
            NotificationClassifier.describe(
                pkg = "com.whatsapp",
                category = "msg",
                title = "سلمى",
                text = "أهلا"
            )
        )
        assertNull(
            NotificationClassifier.describe(
                pkg = "com.whatsapp",
                category = "msg",
                title = "واتساب",
                text = ""
            )
        )
        assertNull(
            NotificationClassifier.describe(
                pkg = "com.example.other",
                category = "promo",
                title = "عرض",
                text = "خصم"
            )
        )
    }

    @Test
    fun notificationDedupeWindowAndBound() {
        val dedupe = RecentNotificationDedupe(maxEntries = 2, windowMs = 60_000L)
        assertTrue(dedupe.shouldAccept("a", nowMs = 0L))
        assertFalse(dedupe.shouldAccept("a", nowMs = 30_000L))
        assertTrue(dedupe.shouldAccept("a", nowMs = 61_000L))
        assertTrue(dedupe.shouldAccept("b", nowMs = 62_000L))
        assertTrue(dedupe.shouldAccept("c", nowMs = 63_000L))
        // Bounded: eldest evicted, so it is accepted again.
        assertTrue(dedupe.shouldAccept("a", nowMs = 64_000L))
    }

    // ---- Reminder delivery ----

    @Test
    fun reminderConsumedOnlyAfterConfirmedDelivery() {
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
        // Neither path delivered: keep it stored for the next firing.
        assertEquals(
            ReminderDeliveryPolicy.Action.KEEP_STORED,
            ReminderDeliveryPolicy.decide(
                hasStoredReminder = true,
                serviceStarted = false,
                notificationPosted = false
            )
        )
    }
}
