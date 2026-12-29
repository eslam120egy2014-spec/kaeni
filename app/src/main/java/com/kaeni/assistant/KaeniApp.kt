package com.kaeni.assistant

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.kaeni.assistant.ai.FocusManager
import com.kaeni.assistant.ai.UsageCounter
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.HabitStore
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.data.WeatherPrayer
import com.kaeni.assistant.ai.MasryBrain
import com.kaeni.assistant.ai.OfflineBrain
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.speech.OfflineStt
import com.kaeni.assistant.util.KaeniDiagnostics
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import java.io.File

class KaeniApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Channels first, and every init isolated: one store failing
        // must not crash the process or block the others. All store
        // init()s are idempotent (first call wins), so the defensive
        // re-init in receivers/services is harmless.
        runCatching { createNotificationChannel() }
        runCatching { UsageCounter.init(this) }
        runCatching { MemoryStore.init(this) }
        runCatching { AssistantPrefs.init(this) }
        runCatching { NotificationInbox.init(this) }
        runCatching { HabitStore.init(this) }
        runCatching { ReminderStore.init(this) }
        runCatching { QuickNotesStore.init(this) }
        runCatching { FocusManager.init(this) }
        runCatching { WeatherPrayer.init(this) }
        // Internal reminders survive reboot/update: re-arm them.
        runCatching { ReminderStore.rescheduleAll() }
        runCatching { KaeniDiagnostics.init(this) }
        runCatching { reconcileDownloadedModels() }
    }

    /**
     * 0.12.4 one-time reconciliation: downloads made before
     * auto-activation existed left stale OFF flags behind, so a
     * fully downloaded voice/brain/hearing/wake setup could sit
     * unused while Kaeni stayed silent. A valid model file on disk
     * now activates itself once; explicit choices after that stick.
     * Downloads and settings are preserved, nothing is deleted.
     */
    private fun reconcileDownloadedModels() {
        AssistantPrefs.init(this)
        if (AssistantPrefs.downloadedModelsReconciled) return
        val repo = SettingsRepository.getInstance(this)
        val voiceDownloaded = OfflineEgyptianVoice.isDownloaded(this)
        val masryDownloaded = MasryBrain.isDownloaded(this)
        val smallDownloaded = OfflineBrain.isDownloaded(this)
        val hearingDownloaded = OfflineStt.isDownloaded(this)
        val wakeTemplates = listOf(
            "kaeni_wake_templates.bin", "kaeni_wake_custom_templates.bin"
        ).any { name -> File(filesDir, name).let { it.exists() && it.length() > 0 } }
        repo.update { s ->
            s.copy(
                voiceEngine = if (voiceDownloaded && s.voiceEngine == VoiceEngine.DEVICE) {
                    VoiceEngine.OFFLINE_MALE
                } else s.voiceEngine,
                wakeWordEnabled = s.wakeWordEnabled || wakeTemplates
            )
        }
        if (masryDownloaded || smallDownloaded) {
            AssistantPrefs.offlineBrainEnabled = true
            if (masryDownloaded) AssistantPrefs.offlineBrainChoice = "masry"
        }
        if (hearingDownloaded) AssistantPrefs.offlineSttPreferred = true
        AssistantPrefs.downloadedModelsReconciled = true
        KaeniDiagnostics.log(
            "reconcile",
            "voice=$voiceDownloaded masry=$masryDownloaded small=$smallDownloaded " +
                "hearing=$hearingDownloaded wakeTemplates=$wakeTemplates"
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            // Full-screen-intent notifications only fire from a HIGH
            // importance channel; the LOW channel above silently swallows
            // them, which is why the face never came back over the lock.
            // Silent (no sound/vibration) — it exists only to relaunch
            // the face in desk mode after a Power press.
            val wakeChannel = NotificationChannel(
                WAKE_CHANNEL_ID,
                getString(R.string.notification_wake_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notification_wake_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            // Reminder channel up front too, so a reminder that
            // falls back to a notification never races channel
            // creation in the receiver/service.
            val reminderChannel = NotificationChannel(
                REMINDER_CHANNEL_ID,
                "تذكيرات كائني",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "تذكيرات كائني الداخلية بمواعيدها"
            }
            val manager = getSystemService(NotificationManager::class.java)
                ?: return
            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(wakeChannel)
            manager.createNotificationChannel(reminderChannel)
        }
    }

    companion object {
        const val CHANNEL_ID = "kaeni_assistant_channel"
        const val WAKE_CHANNEL_ID = "kaeni_wake_channel"
        const val REMINDER_CHANNEL_ID = "kaeni_reminders_channel"
    }
}

