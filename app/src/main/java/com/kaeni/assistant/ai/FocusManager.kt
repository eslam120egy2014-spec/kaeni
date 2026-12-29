package com.kaeni.assistant.ai

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Desk Pomodoro / focus sessions («ركز معايا ٢٥ دقيقة»).
 *
 * Deliberately tiny and on-device: one session at a time (focus or
 * break), its end time persisted so a process restart does not lose
 * it, and a per-day count of completed focus sessions for the
 * settings card and the daily briefing. The service ticks once a
 * second while a session is active and speaks the completion line;
 * this object only tracks state, it never speaks or notifies.
 */
object FocusManager {

    data class Snapshot(
        val active: Boolean,
        val progress: Float,
        val remainingLabel: String,
        val isBreak: Boolean
    )

    private const val PREFS_NAME = "kaeni_focus"
    private const val KEY_START_MS = "session_start_ms"
    private const val KEY_END_MS = "session_end_ms"
    private const val KEY_IS_BREAK = "session_is_break"
    private const val KEY_COMPLETED_DATE = "completed_date"
    private const val KEY_COMPLETED_COUNT = "completed_count"

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var startMs: Long = 0L

    @Volatile
    private var endMs: Long = 0L

    @Volatile
    private var breakSession: Boolean = false

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (startMs > 0L || endMs > 0L) {
            // A session was started before init (race between the app
            // and service entry points): keep it and persist it,
            // instead of clobbering it with stale stored values.
            persistSession()
            return
        }
        startMs = prefs?.getLong(KEY_START_MS, 0L) ?: 0L
        endMs = prefs?.getLong(KEY_END_MS, 0L) ?: 0L
        breakSession = prefs?.getBoolean(KEY_IS_BREAK, false) ?: false
    }

    @Synchronized
    fun start(minutes: Int, isBreak: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val safeMinutes = minutes.coerceIn(1, 180)
        startMs = nowMs
        endMs = nowMs + safeMinutes * 60_000L
        breakSession = isBreak
        persistSession()
    }

    @Synchronized
    fun stop() {
        startMs = 0L
        endMs = 0L
        breakSession = false
        persistSession()
    }

    /** A stored session exists (possibly already finished). */
    private fun hasSession(): Boolean = endMs > 0L && startMs > 0L

    /**
     * True only while the session is actually running. An expired
     * session is NOT active; it stays stored until
     * [checkAndConsumeCompletion] consumes it exactly once, so
     * callers that gate a ticker on [isActive] should also check
     * [hasPendingCompletion] once at startup or the completion
     * announcement for a session that ended while the process was
     * dead would never be spoken.
     */
    @Synchronized
    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        hasSession() && nowMs < endMs

    /** Session finished but its completion was not consumed yet. */
    @Synchronized
    fun hasPendingCompletion(nowMs: Long = System.currentTimeMillis()): Boolean =
        hasSession() && nowMs >= endMs

    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): Snapshot {
        if (!hasSession() || nowMs >= endMs) {
            return Snapshot(active = false, progress = 0f, remainingLabel = "", isBreak = false)
        }
        val total = (endMs - startMs).coerceAtLeast(1L)
        val elapsed = (nowMs - startMs).coerceIn(0L, total)
        val remainingMs = (endMs - nowMs).coerceAtLeast(0L)
        return Snapshot(
            active = true,
            progress = (elapsed.toFloat() / total.toFloat()).coerceIn(0f, 1f),
            remainingLabel = formatRemaining(remainingMs),
            isBreak = breakSession
        )
    }

    /**
     * If the session has finished, consume it exactly once and return
     * (wasBreak, focusSessionsCompletedToday); otherwise null.
     */
    @Synchronized
    fun checkAndConsumeCompletion(
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, Int>? {
        if (!hasSession() || nowMs < endMs) return null
        val wasBreak = breakSession
        stop()
        val count = if (wasBreak) completedToday(nowMs) else incrementCompletedToday(nowMs)
        return wasBreak to count
    }

    @Synchronized
    fun completedToday(nowMs: Long = System.currentTimeMillis()): Int {
        val today = todayKey(nowMs)
        val storedDate = prefs?.getString(KEY_COMPLETED_DATE, "") ?: ""
        if (storedDate != today) return 0
        return prefs?.getInt(KEY_COMPLETED_COUNT, 0) ?: 0
    }

    fun remainingSpoken(nowMs: Long = System.currentTimeMillis()): String {
        val snap = snapshot(nowMs)
        if (!snap.active) {
            return if (hasPendingCompletion(nowMs)) {
                "الجلسة خلصت يا صاحبي، عاش عليك!"
            } else {
                "مفيش جلسة تركيز شغالة دلوقتي يا صاحبي. قولي «ركز معايا ٢٥ دقيقة» وأبدأ معاك."
            }
        }
        val remainingMs = (endMs - nowMs).coerceAtLeast(0L)
        val minutes = (remainingMs / 60_000L).toInt()
        val seconds = ((remainingMs % 60_000L) / 1000L).toInt()
        val label = if (snap.isBreak) "الراحة" else "جلسة التركيز"
        return if (minutes > 0) {
            "فاضل $minutes دقيقة" +
                (if (seconds > 0) " و$seconds ثانية" else "") +
                " على $label يا صاحبي."
        } else {
            "فاضل $seconds ثانية على $label يا صاحبي."
        }
    }

    private fun incrementCompletedToday(nowMs: Long): Int {
        val next = completedToday(nowMs) + 1
        prefs?.edit()
            ?.putString(KEY_COMPLETED_DATE, todayKey(nowMs))
            ?.putInt(KEY_COMPLETED_COUNT, next)
            ?.apply()
        return next
    }

    private fun persistSession() {
        prefs?.edit()
            ?.putLong(KEY_START_MS, startMs)
            ?.putLong(KEY_END_MS, endMs)
            ?.putBoolean(KEY_IS_BREAK, breakSession)
            ?.apply()
    }

    private fun todayKey(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(nowMs)

    private fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "%02d:%02d".format(Locale.US, minutes, seconds)
    }
}
