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
        UsageCounter.init(this)
        MemoryStore.init(this)
        AssistantPrefs.init(this)
        NotificationInbox.init(this)
        HabitStore.init(this)
        ReminderStore.init(this)
        QuickNotesStore.init(this)
        FocusManager.init(this)
        WeatherPrayer.init(this)
        // Internal reminders survive reboot/update: re-arm them.
        ReminderStore.rescheduleAll()
        createNotificationChannel()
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
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(wakeChannel)
        }
    }

    companion object {
        const val CHANNEL_ID = "kaeni_assistant_channel"
        const val WAKE_CHANNEL_ID = "kaeni_wake_channel"
    }
}

