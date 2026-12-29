package com.kaeni.assistant.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.kaeni.assistant.MainActivity
import com.kaeni.assistant.R
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.HabitStore
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.ReminderStore

/**
 * Fires Kaeni's internal reminders and re-arms them after reboot /
 * app update. A due reminder is handed to KaeniService to speak;
 * if the service cannot be started from the background (Android /
 * MIUI restrictions), a plain notification carries the reminder
 * instead of it being lost.
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // Stores are normally initialized by KaeniApp, but a boot
        // broadcast can arrive in a fresh process: init defensively.
        AssistantPrefs.init(context)
        MemoryStore.init(context)
        HabitStore.init(context)
        ReminderStore.init(context)

        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_RESCHEDULE -> ReminderStore.rescheduleAll()

            ACTION_REMINDER_DUE -> {
                val id = intent.getLongExtra(EXTRA_REMINDER_ID, -1L)
                val textFromIntent = intent.getStringExtra(EXTRA_REMINDER_TEXT).orEmpty()
                val delivered = if (id > 0L) ReminderStore.markDelivered(id) else null
                val text = delivered?.text?.ifBlank { textFromIntent } ?: textFromIntent
                if (text.isBlank()) return
                val serviceIntent = Intent(context, KaeniService::class.java).apply {
                    action = KaeniService.ACTION_REMINDER
                    putExtra(KaeniService.EXTRA_REMINDER_TEXT, text)
                }
                val started = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                    true
                } catch (_: Exception) {
                    false
                }
                if (!started) {
                    postReminderNotification(context, text)
                }
            }
        }
    }

    private fun postReminderNotification(context: Context, text: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    REMINDER_CHANNEL_ID,
                    "تذكيرات كائني",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "تذكيرات كائني الداخلية بمواعيدها"
                }
                manager.createNotificationChannel(channel)
            }
            val openApp = PendingIntent.getActivity(
                context,
                77,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_kaeni)
                .setContentTitle("تذكير من كائني")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            manager.notify(
                (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
                notification
            )
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_REMINDER_DUE = "com.kaeni.assistant.action.REMINDER_DUE"
        const val ACTION_RESCHEDULE = "com.kaeni.assistant.action.RESCHEDULE_REMINDERS"
        const val EXTRA_REMINDER_ID = "com.kaeni.assistant.extra.REMINDER_ID"
        const val EXTRA_REMINDER_TEXT = "com.kaeni.assistant.extra.REMINDER_TEXT"
        private const val REMINDER_CHANNEL_ID = "kaeni_reminders_channel"
    }
}
