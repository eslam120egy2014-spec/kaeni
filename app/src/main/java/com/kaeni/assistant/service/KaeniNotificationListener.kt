package com.kaeni.assistant.service

import android.app.Notification
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.model.RobotState
import java.util.Locale

/**
 * Reads IMPORTANT notifications aloud — WhatsApp messages and missed
 * calls — only after the user explicitly grants notification access
 * in Android settings AND turns the toggle on in Kaeni's settings.
 *
 * Privacy, plainly: notifications are read on this phone only.
 * Nothing is sent to any server. The last few are kept in
 * [NotificationInbox] on-device so «فيه إشعارات إيه» works offline,
 * and the user can clear them from Settings.
 *
 * Speaking uses this service's own device TTS (Arabic if available)
 * and only while Kaeni is sleeping/idle, so it never talks over a
 * conversation. Anything noticed while Kaeni is busy is still
 * stored in the inbox.
 */
class KaeniNotificationListener : NotificationListenerService() {

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var destroyed = false
    private var lastSpokenAtMs = 0L
    private val dedupe = RecentNotificationDedupe(
        maxEntries = 64,
        windowMs = DEDUPE_WINDOW_MS
    )

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        AssistantPrefs.init(this)
        NotificationInbox.init(this)
        tts = TextToSpeech(this) { status ->
            // Init can complete after onDestroy shut the engine down;
            // never resurrect a dead engine as "ready".
            if (destroyed) return@TextToSpeech
            val engine = tts ?: return@TextToSpeech
            if (status == TextToSpeech.SUCCESS) {
                // Prefer Egyptian Arabic, then any Arabic voice.
                val eg = Locale("ar", "EG")
                val result = engine.setLanguage(eg)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    engine.setLanguage(Locale("ar"))
                }
                if (!destroyed && tts === engine) ttsReady = true
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        ttsReady = false
        val engine = tts
        tts = null
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (destroyed) return
        val notification = sbn?.notification ?: return
        if (!AssistantPrefs.notificationsEnabled) return
        if (sbn.packageName == packageName) return
        // Skip persistent/ongoing and group summaries: noise, not news.
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras: Bundle = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()

        val spoken = NotificationClassifier.describe(
            pkg = sbn.packageName,
            category = notification.category,
            title = title,
            text = text
        ) ?: return

        // Apps re-post the same notification repeatedly (WhatsApp
        // counters, dialer refreshes). Same key + same content
        // inside the window is one event, not a new announcement
        // and not another inbox entry.
        val dedupeKey = sbn.key + "|" + spoken
        if (!dedupe.shouldAccept(dedupeKey, System.currentTimeMillis())) return

        NotificationInbox.add(spoken)
        maybeSpeak(spoken)
    }

    private fun maybeSpeak(spoken: String) {
        if (destroyed) return
        // The user stopped Kaeni deliberately: stay silent (the
        // inbox above still recorded it for later).
        if (!SettingsRepository.getInstance(this).settings.value.serviceEnabledByUser) {
            return
        }
        // Never talk over Kaeni himself, a call, or a recording.
        if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING) return
        if (isCallOrCommunicationActive()) return
        val now = System.currentTimeMillis()
        // At most one announcement per 20 seconds; the rest wait in
        // the inbox for «فيه إشعارات إيه».
        if (now - lastSpokenAtMs < 20_000) return
        val engine = tts ?: return
        if (!ttsReady) return
        try {
            val result = engine.speak(
                spoken,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "kaeni-notif-$now"
            )
            // Only consume the 20 s slot when speech actually queued.
            if (result != TextToSpeech.ERROR) lastSpokenAtMs = now
        } catch (_: Exception) {
        }
    }

    private fun isCallOrCommunicationActive(): Boolean = try {
        val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audio?.mode == AudioManager.MODE_IN_CALL ||
            audio?.mode == AudioManager.MODE_IN_COMMUNICATION
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val DEDUPE_WINDOW_MS = 10 * 60_000L
    }
}

/**
 * Pure notification classification (unit-testable). A dialer package
 * alone is NOT a missed call — the dialer also posts ongoing-call,
 * voicemail and "call ended" notifications, and classifying every
 * one as «مكالمة فائتة» announced calls that never happened.
 */
internal object NotificationClassifier {

    // Notification.CATEGORY_* values, as literals so this stays
    // loadable in plain JVM unit tests.
    private const val CATEGORY_MISSED_CALL = "missed_call"
    private const val CATEGORY_REMINDER = "reminder"
    private const val CATEGORY_ALARM = "alarm"

    fun describe(pkg: String, category: String?, title: String, text: String): String? {
        val looksLikeDialer = pkg.contains("dialer") ||
            pkg == "com.android.server.telecom"
        val saysMissed = title.contains("فائتة") || text.contains("فائتة") ||
            title.contains("missed", ignoreCase = true) ||
            text.contains("missed call", ignoreCase = true)
        val isMissedCall = category == CATEGORY_MISSED_CALL ||
            (looksLikeDialer && saysMissed)
        if (isMissedCall) {
            // Title is sometimes literally «مكالمة فائتة» with the
            // caller in the text; never announce that as the caller.
            val titleIsLabel = title.contains("فائتة") ||
                title.contains("missed", ignoreCase = true)
            val who = when {
                titleIsLabel && text.isNotBlank() -> text
                title.isNotBlank() -> title
                text.isNotBlank() -> text
                else -> "رقم مش معروف"
            }
            return "مكالمة فائتة من $who."
        }

        if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") {
            if (title.isBlank() && text.isBlank()) return null
            // WhatsApp re-posts counters like «5 رسائل جديدة»; keep
            // real message notifications only.
            if (text.isBlank()) return null
            val from = title.ifBlank { "حد" }
            return "رسالة واتساب من $from: ${text.take(140)}"
        }

        // A few other genuinely important categories.
        if (category == CATEGORY_REMINDER || category == CATEGORY_ALARM) {
            val what = listOf(title, text).filter { it.isNotBlank() }
                .joinToString(": ").take(160)
            if (what.isBlank()) return null
            return "تذكير: $what"
        }

        return null
    }
}

/** Bounded recent-key dedupe with a time window (unit-testable). */
internal class RecentNotificationDedupe(
    private val maxEntries: Int,
    private val windowMs: Long
) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun shouldAccept(key: String, nowMs: Long): Boolean {
        val previous = seen[key]
        if (previous != null && nowMs - previous < windowMs) return false
        seen[key] = nowMs
        // Evict expired first, then oldest, keeping memory bounded.
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value >= windowMs) iterator.remove()
        }
        while (seen.size > maxEntries) {
            val eldest = seen.keys.firstOrNull() ?: break
            seen.remove(eldest)
        }
        return true
    }
}
