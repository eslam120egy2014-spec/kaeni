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
import kotlin.math.abs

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
 * reminder uses setAndAllowWhileIdle (best effort through Doze,
 * still subject to Android's inexact-alarm quotas). Reminders are
 * rescheduled after reboot / app update by ReminderReceiver, and
 * [init] re-arms them if the exact-alarm permission state changed
 * since it was last seen. (A manifest listener for
 * ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED would react
 * instantly; that lives outside this file.)
 *
 * Delivery is two-phase so a reminder is never deleted before it
 * is actually delivered:
 *  1. [beginDelivery] marks it delivering (persisted) and returns
 *     it — the record stays in the store.
 *  2. [markDelivered] deletes it, and must be called only after
 *     speech actually happened or a fallback notification posted.
 *  3. [failDelivery] clears the delivering mark and retries soon.
 * A reminder stuck in delivering (process died mid-delivery) is
 * retried by [rescheduleAll], and one that keeps failing or is
 * missed by more than a day is moved to the missed archive
 * ([missedReminders]) instead of being silently deleted.
 *
 * All critical writes (add/remove/deliver/clear) use commit() and
 * report failure instead of claiming success.
 */
object ReminderStore {

    data class Reminder(
        val id: Long,
        val text: String,
        val triggerAtMs: Long,
        val createdAtMs: Long,
        /** When the current delivery attempt started; 0 = not delivering. */
        val deliveringAtMs: Long = 0L,
        /** Delivery attempts so far (bounds stuck-delivery retries). */
        val deliveryAttempts: Int = 0
    )

    private const val PREFS_NAME = "kaeni_reminders"
    private const val KEY_REMINDERS_JSON = "reminders_json"
    private const val KEY_MISSED_JSON = "missed_reminders_json"
    private const val KEY_LAST_EXACT_ALLOWED = "last_exact_alarm_allowed"
    private const val MAX_REMINDERS = 50
    private const val MAX_MISSED = 20
    private const val MAX_TEXT_CHARS = 160
    private const val MISSED_GRACE_MS = 24L * 60L * 60L * 1000L
    private const val DELIVERY_STUCK_MS = 5L * 60L * 1000L
    private const val MAX_DELIVERY_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 60_000L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs == null) {
            appContext = context.applicationContext
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        // If the exact-alarm permission was granted/revoked since we
        // last looked, re-arm everything in the new mode right away
        // instead of waiting for the next reboot/service start.
        val store = prefs ?: return
        val exactNow = canScheduleExact(context)
        val known = store.all[KEY_LAST_EXACT_ALLOWED] as? Boolean
        if (known == null) {
            store.edit().putBoolean(KEY_LAST_EXACT_ALLOWED, exactNow).apply()
        } else if (known != exactNow) {
            store.edit().putBoolean(KEY_LAST_EXACT_ALLOWED, exactNow).commit()
            rescheduleAll()
        }
    }

    @Synchronized
    fun reminders(): List<Reminder> = parseList(KEY_REMINDERS_JSON)

    /** Reminders that were missed/undeliverable, newest last. */
    @Synchronized
    fun missedReminders(): List<Reminder> = parseList(KEY_MISSED_JSON)

    @Synchronized
    fun clearMissed() {
        val store = prefs ?: return
        val editor = store.edit().remove(KEY_MISSED_JSON)
        RawPrefsBackup.removeBackups(editor, store, KEY_MISSED_JSON)
        editor.commit()
    }

    /**
     * Parses a stored list. Corrupt JSON, dropped invalid entries,
     * duplicate ids or overflow all preserve the raw bytes via
     * [RawPrefsBackup] before any later save can overwrite them.
     */
    private fun parseList(key: String): List<Reminder> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, key) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            RawPrefsBackup.backupRaw(store, key, raw)
            return emptyList()
        }
        var dropped = false
        val seenIds = mutableSetOf<Long>()
        val parsed = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj == null) {
                    dropped = true
                    continue
                }
                val text = obj.optString("t").trim()
                val trigger = obj.optLong("at", 0L)
                val id = obj.optLong("id", trigger)
                if (text.isBlank() || trigger <= 0L || id <= 0L || !seenIds.add(id)) {
                    dropped = true
                    continue
                }
                add(
                    Reminder(
                        id = id,
                        text = text,
                        triggerAtMs = trigger,
                        createdAtMs = obj.optLong("created", 0L),
                        deliveringAtMs = obj.optLong("delivering", 0L)
                            .coerceAtLeast(0L),
                        deliveryAttempts = obj.optInt("attempts", 0)
                            .coerceAtLeast(0)
                    )
                )
            }
        }
        val cap = if (key == KEY_MISSED_JSON) MAX_MISSED else MAX_REMINDERS
        if (dropped || parsed.size > cap) {
            RawPrefsBackup.backupRaw(store, key, raw)
        }
        val now = System.currentTimeMillis()
        val kept = if (parsed.size > cap) {
            // Keep the reminders closest to now; the raw backup
            // above preserves whatever overflowed.
            parsed.sortedBy { abs(it.triggerAtMs - now) }.take(cap)
        } else {
            parsed
        }
        return kept.sortedBy { it.triggerAtMs }
    }

    /**
     * Add + schedule. Returns the stored reminder, or null when the
     * input is invalid, the store is full/uninitialized, the write
     * could not be confirmed, or the alarm could not be scheduled
     * (in which case the record is rolled back — never a false
     * "تم" for a reminder that will not fire).
     */
    @Synchronized
    fun add(rawText: String, triggerAtMs: Long): Reminder? {
        val text = rawText.trim().replace(Regex("\\s+"), " ").take(MAX_TEXT_CHARS)
        val now = System.currentTimeMillis()
        if (text.isBlank() || triggerAtMs <= now) return null
        if (prefs == null || appContext == null) return null

        // Archive long-missed leftovers first so they cannot eat
        // the cap and block new reminders.
        val current = archiveStale(reminders(), now).toMutableList()
        if (current.size >= MAX_REMINDERS) return null
        val maxExistingId = current.maxOfOrNull { it.id } ?: 0L
        val reminder = Reminder(
            id = maxOf(now, maxExistingId + 1L),
            text = text,
            triggerAtMs = triggerAtMs,
            createdAtMs = now
        )
        current.add(reminder)
        if (!save(current)) return null
        if (!schedule(reminder, reminder.triggerAtMs)) {
            // Roll back: a stored-but-unscheduled reminder that the
            // user was told failed must not fire as a surprise later.
            save(current.filterNot { it.id == reminder.id })
            return null
        }
        return reminder
    }

    @Synchronized
    fun remove(id: Long): Reminder? {
        val current = reminders().toMutableList()
        val removed = current.firstOrNull { it.id == id } ?: return null
        current.remove(removed)
        if (!save(current)) return null
        cancelAlarm(removed)
        return removed
    }

    /**
     * Phase 1 of delivery: persistently mark [id] as delivering
     * and return it. The record is NOT deleted; call
     * [markDelivered] only after speech/notification succeeded, or
     * [failDelivery] if it did not.
     */
    @Synchronized
    fun beginDelivery(id: Long): Reminder? {
        val current = reminders().toMutableList()
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = current[index].copy(
            deliveringAtMs = System.currentTimeMillis(),
            deliveryAttempts = current[index].deliveryAttempts + 1
        )
        current[index] = updated
        if (!save(current)) return null
        return updated
    }

    /**
     * Phase 2 of delivery (acknowledgement): delete [id] after it
     * was actually spoken or posted as a notification.
     */
    @Synchronized
    fun markDelivered(id: Long): Reminder? {
        val current = reminders().toMutableList()
        val delivered = current.firstOrNull { it.id == id } ?: return null
        current.remove(delivered)
        if (!save(current)) return null
        return delivered
    }

    /**
     * Delivery attempt failed: clear the delivering mark and retry
     * shortly. Returns false if the record is gone or the retry
     * could not be scheduled (the record stays for [rescheduleAll]).
     */
    @Synchronized
    fun failDelivery(id: Long): Boolean {
        val current = reminders().toMutableList()
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return false
        val cleared = current[index].copy(deliveringAtMs = 0L)
        current[index] = cleared
        if (!save(current)) return false
        return schedule(cleared, System.currentTimeMillis() + RETRY_DELAY_MS)
    }

    /** Explicit erase: active + missed + corrupt backups, confirmed. */
    @Synchronized
    fun clearAll() {
        val store = prefs ?: return
        reminders().forEach { cancelAlarm(it) }
        val editor = store.edit()
            .remove(KEY_REMINDERS_JSON)
            .remove(KEY_MISSED_JSON)
        RawPrefsBackup.removeBackups(editor, store, KEY_REMINDERS_JSON)
        RawPrefsBackup.removeBackups(editor, store, KEY_MISSED_JSON)
        editor.commit()
    }

    /** Reminders due today, including earlier today not yet delivered. */
    @Synchronized
    fun dueToday(nowMs: Long = System.currentTimeMillis()): List<Reminder> {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val startOfDay = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val endOfDay = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
        return reminders().filter { it.triggerAtMs in startOfDay..endOfDay }
    }

    /**
     * Re-arm every reminder (boot, app update, service start,
     * exact-alarm permission change).
     *
     * Missed-by-less-than-a-day reminders fire immediately WITHOUT
     * rewriting their original trigger time, so repeated restarts
     * cannot keep postponing them and the morning greeting still
     * sees the real time. Missed-by-more, or stuck-delivering past
     * the attempt cap, move to the missed archive — never a silent
     * delete.
     */
    @Synchronized
    fun rescheduleAll(nowMs: Long = System.currentTimeMillis()) {
        if (prefs == null) return
        val current = reminders()
        val keep = mutableListOf<Reminder>()
        val missed = mutableListOf<Reminder>()
        var changed = false
        for (reminder in current) {
            when {
                reminder.deliveringAtMs > 0L &&
                    nowMs - reminder.deliveringAtMs <= DELIVERY_STUCK_MS -> {
                    // Delivery in flight right now; leave it alone.
                    keep.add(reminder)
                }
                reminder.deliveringAtMs > 0L &&
                    reminder.deliveryAttempts >= MAX_DELIVERY_ATTEMPTS -> {
                    missed.add(reminder.copy(deliveringAtMs = 0L))
                    cancelAlarm(reminder)
                    changed = true
                }
                reminder.deliveringAtMs > 0L -> {
                    // Stuck delivering (process died mid-speech):
                    // clear the mark and deliver now, original
                    // trigger time untouched.
                    val cleared = reminder.copy(deliveringAtMs = 0L)
                    keep.add(cleared)
                    schedule(cleared, nowMs)
                    changed = true
                }
                reminder.triggerAtMs > nowMs -> {
                    keep.add(reminder)
                    schedule(reminder, reminder.triggerAtMs)
                }
                nowMs - reminder.triggerAtMs < MISSED_GRACE_MS -> {
                    keep.add(reminder)
                    schedule(reminder, nowMs)
                }
                else -> {
                    missed.add(reminder)
                    cancelAlarm(reminder)
                    changed = true
                }
            }
        }
        if (missed.isNotEmpty()) archiveMissed(missed)
        if (changed || keep != current) save(keep)
    }

    /** Moves long-missed reminders to the archive; returns the rest. */
    private fun archiveStale(
        list: List<Reminder>,
        nowMs: Long
    ): List<Reminder> {
        val stale = list.filter {
            it.deliveringAtMs == 0L &&
                it.triggerAtMs <= nowMs &&
                nowMs - it.triggerAtMs >= MISSED_GRACE_MS
        }
        if (stale.isEmpty()) return list
        stale.forEach { cancelAlarm(it) }
        archiveMissed(stale)
        val kept = list.filterNot { r -> stale.any { it.id == r.id } }
        save(kept)
        return kept
    }

    private fun archiveMissed(newMissed: List<Reminder>) {
        val merged = (missedReminders() + newMissed)
            .distinctBy { it.id }
            .sortedBy { it.triggerAtMs }
            .takeLast(MAX_MISSED)
        saveList(KEY_MISSED_JSON, merged)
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

    /**
     * Schedules [reminder] to fire at [atMs] (its trigger time, or
     * "now" for a missed/stuck retry — the stored trigger itself is
     * never rewritten). Returns false when no alarm could be set.
     *
     * Without exact-alarm permission this uses setAndAllowWhileIdle
     * rather than setWindow: a window alarm is deferred through
     * Doze well past its window, while allow-while-idle at least
     * fires during maintenance windows (Android quotas still apply).
     */
    private fun schedule(reminder: Reminder, atMs: Long): Boolean {
        val context = appContext ?: return false
        val manager = context.getSystemService(AlarmManager::class.java)
            ?: return false
        val pending = pendingIntent(context, reminder)
        if (canScheduleExact(context)) {
            try {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, atMs, pending
                )
                return true
            } catch (_: Exception) {
                // Permission revoked between check and set, or a
                // platform refusal: fall through to inexact.
            }
        }
        return try {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            true
        } catch (_: Exception) {
            try {
                manager.setWindow(
                    AlarmManager.RTC_WAKEUP, atMs, INEXACT_WINDOW_MS, pending
                )
                true
            } catch (_: Exception) {
                false
            }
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

    private fun save(list: List<Reminder>): Boolean =
        saveList(KEY_REMINDERS_JSON, list)

    /** Confirmed write; false when uninitialized or disk write fails. */
    private fun saveList(key: String, list: List<Reminder>): Boolean {
        val store = prefs ?: return false
        val arr = JSONArray()
        for (reminder in list.sortedBy { it.triggerAtMs }) {
            arr.put(
                JSONObject()
                    .put("id", reminder.id)
                    .put("t", reminder.text)
                    .put("at", reminder.triggerAtMs)
                    .put("created", reminder.createdAtMs)
                    .put("delivering", reminder.deliveringAtMs)
                    .put("attempts", reminder.deliveryAttempts)
            )
        }
        return store.edit().putString(key, arr.toString()).commit()
    }

    private const val INEXACT_WINDOW_MS = 10L * 60L * 1000L
}
