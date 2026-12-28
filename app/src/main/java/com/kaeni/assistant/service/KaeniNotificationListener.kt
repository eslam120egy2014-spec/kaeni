package com.kaeni.assistant.service

import android.app.Notification
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.NotificationInbox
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

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastSpokenAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        AssistantPrefs.init(this)
        NotificationInbox.init(this)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                // Prefer Egyptian Arabic, then any Arabic voice.
                val eg = Locale("ar", "EG")
                val result = engine?.setLanguage(eg)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    engine?.setLanguage(Locale("ar"))
                }
                ttsReady = true
            }
        }
    }

    override fun onDestroy() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        if (!AssistantPrefs.notificationsEnabled) return
        if (sbn.packageName == packageName) return
        // Skip persistent/ongoing and group summaries: noise, not news.
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val spoken = describe(sbn.packageName, notification) ?: return
        NotificationInbox.add(spoken)
        maybeSpeak(spoken)
    }

    /** Egyptian spoken form, or null when this notification is not "important". */
    private fun describe(pkg: String, notification: Notification): String? {
        val extras: Bundle = notification.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()

        val isMissedCall = notification.category == Notification.CATEGORY_MISSED_CALL ||
            pkg == "com.google.android.dialer" ||
            pkg == "com.android.server.telecom" ||
            pkg.contains("dialer") && title.contains("فائتة")
        if (isMissedCall) {
            val who = title.ifBlank { text }.ifBlank { "رقم مش معروف" }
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
        if (notification.category == Notification.CATEGORY_REMINDER ||
            notification.category == Notification.CATEGORY_ALARM
        ) {
            val what = listOf(title, text).filter { it.isNotBlank() }
                .joinToString(": ").take(160)
            if (what.isBlank()) return null
            return "تذكير: $what"
        }

        return null
    }

    private fun maybeSpeak(spoken: String) {
        // Never talk over Kaeni himself.
        if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING) return
        val now = System.currentTimeMillis()
        // At most one announcement per 20 seconds; the rest wait in
        // the inbox for «فيه إشعارات إيه».
        if (now - lastSpokenAtMs < 20_000) return
        val engine = tts ?: return
        if (!ttsReady) return
        lastSpokenAtMs = now
        try {
            engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "kaeni-notif-$now")
        } catch (_: Exception) {
        }
    }
}
