package com.kaeni.assistant.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import com.kaeni.assistant.service.ReminderReceiver
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Kaeni's own internal reminders («فكرني بكرة الساعة خمسة بمعاد
 * الدكتور»). These are ONLY Kaeni speaking a reminder at its time.
 *
 * The wake-up alarm stays the phone's alarm on purpose: it is the
 * reliable one (rings through silent mode, survives everything),
 * and Kaeni already sets it by voice («صحيني الساعة سبعة»). This
 * internal scheduler never pretends to replace it.
 *
 * Reminders are stored on the phone only and scheduled with
 * AlarmManager. Exact timing needs Android's «المنبهات والتذكيرات»
 * permission (Settings card offers the button); without it the
 * reminder is scheduled inexactly and may arrive some minutes late,
 * especially if MIUI/HyperOS puts the app to sleep. Reminders are
 * rescheduled after reboot / app update by ReminderReceiver.
 */
object ReminderStore {

    data class Reminder(
        val id: Long,
        val text: String,
        val triggerAtMs: Long,
        val createdAtMs: Long
    )

    private const val PREFS_NAME = "kaeni_reminders"
    private const val KEY_REMINDERS_JSON = "reminders_json"
    private const val MAX_REMINDERS = 50
    private const val MAX_TEXT_CHARS = 160

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            appContext = context.applicationContext
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    @Synchronized
    fun reminders(): List<Reminder> {
        val raw = prefs?.getString(KEY_REMINDERS_JSON, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("t").trim()
                    val trigger = obj.optLong("at", 0L)
                    if (text.isNotBlank() && trigger > 0L) {
                        add(
                            Reminder(
                                id = obj.optLong("id", trigger),
                                text = text,
                                triggerAtMs = trigger,
                                createdAtMs = obj.optLong("created", 0L)
                            )
                        )
                    }
                }
            }.sortedBy { it.triggerAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Add + schedule. Returns the stored reminder, or null if invalid. */
    @Synchronized
    fun add(rawText: String, triggerAtMs: Long): Reminder? {
        val text = rawText.trim().replace(Regex("\\s+"), " ").take(MAX_TEXT_CHARS)
        val now = System.currentTimeMillis()
        if (text.isBlank() || triggerAtMs <= now) return null
        val current = reminders().toMutableList()
        if (current.size >= MAX_REMINDERS) return null
        val maxExistingId = current.maxOfOrNull { it.id } ?: 0L
        val uniqueId = maxOf(now, maxExistingId + 1L)
        val reminder = Reminder(
            id = uniqueId,
            text = text,
            triggerAtMs = triggerAtMs,
            createdAtMs = now
        )
        current.add(reminder)
        save(current)
        schedule(reminder)
        return reminder
    }

    @Synchronized
    fun remove(id: Long): Reminder? {
        val current = reminders().toMutableList()
        val removed = current.firstOrNull { it.id == id } ?: return null
        current.remove(removed)
        save(current)
        cancelAlarm(removed)
        return removed
    }

    /** Called when a reminder fires: drop it from the list. */
    @Synchronized
    fun markDelivered(id: Long): Reminder? {
        val current = reminders().toMutableList()
        val delivered = current.firstOrNull { it.id == id } ?: return null
        current.remove(delivered)
        save(current)
        return delivered
    }

    @Synchronized
    fun clearAll() {
        reminders().forEach { cancelAlarm(it) }
        prefs?.edit()?.remove(KEY_REMINDERS_JSON)?.apply()
    }

    /** Reminders due later today (for the morning greeting). */
    @Synchronized
    fun dueToday(nowMs: Long = System.currentTimeMillis()): List<Reminder> {
        val endOfDay = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
        }.timeInMillis
        return reminders().filter { it.triggerAtMs in nowMs..endOfDay }
    }

    /**
     * Re-arm every future reminder (boot, app update, service start).
     * A reminder missed by less than a day while the phone was off
     * fires shortly after boot instead of vanishing silently; older
     * ones are dropped so Kaeni does not recite stale reminders.
     */
    @Synchronized
    fun rescheduleAll(nowMs: Long = System.currentTimeMillis()) {
        val current = reminders()
        val keep = mutableListOf<Reminder>()
        for (reminder in current) {
            when {
                reminder.triggerAtMs > nowMs -> {
                    keep.add(reminder)
                    schedule(reminder)
                }
                nowMs - reminder.triggerAtMs < MISSED_GRACE_MS -> {
                    val soon = reminder.copy(triggerAtMs = nowMs + 15_000L)
                    keep.add(soon)
                    schedule(soon)
                }
                else -> Unit // stale: drop
            }
        }
        if (keep.size != current.size || keep != current) save(keep)
    }

    /** Exact-alarm state using the stored app context, if initialized. */
    fun exactAlarmAllowed(): Boolean =
        appContext?.let { canScheduleExact(it) } ?: false

    /** True when Android lets us schedule to the exact minute. */
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return manager.canScheduleExactAlarms()
    }

    private fun schedule(reminder: Reminder) {
        val context = appContext ?: return
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pendingIntent(context, reminder)
        try {
            if (canScheduleExact(context)) {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, reminder.triggerAtMs, pending
                )
            } else {
                // No exact-alarm permission: a ten-minute window is
                // the honest best effort, and Settings says so.
                manager.setWindow(
                    AlarmManager.RTC_WAKEUP,
                    reminder.triggerAtMs,
                    INEXACT_WINDOW_MS,
                    pending
                )
            }
        } catch (_: SecurityException) {
            try {
                manager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, reminder.triggerAtMs, pending
                )
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    private fun cancelAlarm(reminder: Reminder) {
        val context = appContext ?: return
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            manager.cancel(pendingIntent(context, reminder))
        } catch (_: Exception) {
        }
    }

    private fun pendingIntent(context: Context, reminder: Reminder): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_REMINDER_DUE
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminder.id)
            putExtra(ReminderReceiver.EXTRA_REMINDER_TEXT, reminder.text)
        }
        return PendingIntent.getBroadcast(
            context,
            (reminder.id % Int.MAX_VALUE).toInt(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun save(list: List<Reminder>) {
        val arr = JSONArray()
        for (reminder in list.sortedBy { it.triggerAtMs }) {
            arr.put(
                JSONObject()
                    .put("id", reminder.id)
                    .put("t", reminder.text)
                    .put("at", reminder.triggerAtMs)
                    .put("created", reminder.createdAtMs)
            )
        }
        prefs?.edit()?.putString(KEY_REMINDERS_JSON, arr.toString())?.apply()
    }

    private const val INEXACT_WINDOW_MS = 10L * 60L * 1000L
    private const val MISSED_GRACE_MS = 24L * 60L * 60L * 1000L
}
