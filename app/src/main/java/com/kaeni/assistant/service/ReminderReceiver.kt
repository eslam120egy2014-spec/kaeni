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
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            ACTION_RESCHEDULE -> ReminderStore.rescheduleAll()

            ACTION_REMINDER_DUE -> {
                val id = intent.getLongExtra(EXTRA_REMINDER_ID, -1L)
                val textFromIntent = intent.getStringExtra(EXTRA_REMINDER_TEXT).orEmpty()
                // Peek, do not consume: the reminder stays stored
                // until delivery is confirmed. Consuming it here
                // (the old markDelivered-first flow) lost it forever
                // whenever the service start was refused, and a
                // second firing of an already-delivered reminder
                // fell back to the Intent text and spoke it again.
                val stored = if (id > 0L) {
                    ReminderStore.reminders().firstOrNull { it.id == id }
                } else {
                    null
                }
                if (id > 0L && stored == null) return // already delivered/stale
                val text = stored?.text?.ifBlank { textFromIntent } ?: textFromIntent
                if (text.isBlank()) return
                val serviceIntent = Intent(context, KaeniService::class.java).apply {
                    action = KaeniService.ACTION_REMINDER
                    putExtra(KaeniService.EXTRA_REMINDER_TEXT, text)
                    putExtra(KaeniService.EXTRA_REMINDER_ID, id)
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
                when (ReminderDeliveryPolicy.decide(
                    hasStoredReminder = stored != null,
                    serviceStarted = started,
                    notificationPosted = if (started) {
                        false
                    } else {
                        postReminderNotification(context, text, id)
                    }
                )) {
                    // Service confirms (speaks, or notifies when it
                    // cannot speak) and marks delivered itself.
                    ReminderDeliveryPolicy.Action.WAIT_FOR_SERVICE -> Unit
                    ReminderDeliveryPolicy.Action.MARK_DELIVERED ->
                        if (id > 0L) ReminderStore.markDelivered(id)
                    // Neither path delivered: keep it stored. The
                    // next rescheduleAll (boot / app open, within
                    // the missed-grace window) fires it again
                    // instead of it vanishing.
                    ReminderDeliveryPolicy.Action.KEEP_STORED -> Unit
                }
            }
        }
    }

    /** True only when the notification was actually posted. */
    private fun postReminderNotification(context: Context, text: String, id: Long): Boolean {
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return false
            if (!manager.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    REMINDER_CHANNEL_ID,
                    "تذكيرات كائني",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "تذكيرات كائني الداخلية بمواعيدها"
                }
                manager.createNotificationChannel(channel)
                if (manager.getNotificationChannel(REMINDER_CHANNEL_ID)?.importance ==
                    NotificationManager.IMPORTANCE_NONE
                ) {
                    return false
                }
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
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            // Stable per-reminder id: a re-fire replaces the same
            // notification instead of stacking duplicates.
            manager.notify(
                if (id > 0L) (id % Int.MAX_VALUE).toInt() else REMINDER_NOTIFICATION_ID,
                notification
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val ACTION_REMINDER_DUE = "com.kaeni.assistant.action.REMINDER_DUE"
        const val ACTION_RESCHEDULE = "com.kaeni.assistant.action.RESCHEDULE_REMINDERS"
        const val EXTRA_REMINDER_ID = "com.kaeni.assistant.extra.REMINDER_ID"
        const val EXTRA_REMINDER_TEXT = "com.kaeni.assistant.extra.REMINDER_TEXT"
        private const val REMINDER_CHANNEL_ID = "kaeni_reminders_channel"
        private const val REMINDER_NOTIFICATION_ID = 4201
    }
}

/** Pure reminder-delivery decision (unit-testable). */
internal object ReminderDeliveryPolicy {
    enum class Action { WAIT_FOR_SERVICE, MARK_DELIVERED, KEEP_STORED }

    fun decide(
        hasStoredReminder: Boolean,
        serviceStarted: Boolean,
        notificationPosted: Boolean
    ): Action = when {
        serviceStarted -> Action.WAIT_FOR_SERVICE
        notificationPosted -> Action.MARK_DELIVERED
        // No stored reminder and no delivery: nothing to keep.
        !hasStoredReminder -> Action.MARK_DELIVERED
        else -> Action.KEEP_STORED
    }
}
