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
import com.kaeni.assistant.data.WeatherPrayer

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

