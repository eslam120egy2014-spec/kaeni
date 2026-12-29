package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Kaeni's habit learning — deliberately small, aggregated and local.
 *
 * Privacy, exactly: this store keeps only
 *  - the minute of day of the first long-gap unlock on recent days
 *    (to learn his usual wake time),
 *  - when the screen last went off / the phone was last unlocked
 *    (so the morning greeting can tell sleep from a quick check),
 *  - for questions he repeats: the normalized question text, how
 *    many times he asked it, in which hours, and the last short
 *    reply Kaeni gave (so a repeated everyday question can be
 *    answered instantly with no brain and no key).
 *
 * It does NOT track which apps he uses, where he is, or anything
 * from other apps. Everything lives in private SharedPreferences
 * on the phone, nothing is uploaded, learning can be switched off
 * in Settings, and one button erases all of it.
 */
object HabitStore {

    data class RepeatedQuestion(
        val question: String,
        val count: Int,
        val usualHour: Int?,
        val lastReply: String
    )

    private const val PREFS_NAME = "kaeni_habits"
    private const val KEY_LAST_SCREEN_OFF_MS = "last_screen_off_ms"
    private const val KEY_LAST_UNLOCK_MS = "last_unlock_ms"
    private const val KEY_WAKE_MINUTES_JSON = "wake_minutes_json"
    private const val KEY_QUESTIONS_JSON = "questions_json"

    /** Keep at most a month of wake samples and a small question table. */
    private const val MAX_WAKE_SAMPLES = 30
    private const val MAX_QUESTIONS = 40
    private const val MAX_QUESTION_CHARS = 120
    private const val MAX_CACHED_REPLY_CHARS = 260

    /** A cached reply is only reused from the third time he asks. */
    const val READY_REPLY_MIN_COUNT = 3

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                }
            }
        }
    }

    private val learningEnabled: Boolean
        get() = AssistantPrefs.habitLearningEnabled

    // ---- Screen / unlock observation (morning greeting + wake habit) ----

    @Synchronized
    fun recordScreenOff(nowMs: Long = System.currentTimeMillis()) {
        // Screen-off timing is needed for the morning greeting even
        // when habit learning is off; it is one timestamp, not a log.
        prefs?.edit()?.putLong(KEY_LAST_SCREEN_OFF_MS, nowMs)?.apply()
    }

    /**
     * Last screen-off time, or 0 when none was ever recorded.
     * Callers computing a sleep gap MUST treat 0 (and future
     * timestamps) as "unknown", never as a huge gap — prefer
     * [lastScreenOffMsOrNull].
     */
    @Synchronized
    fun lastScreenOffMs(): Long =
        (prefs?.all?.get(KEY_LAST_SCREEN_OFF_MS) as? Number)?.toLong() ?: 0L

    /** Last screen-off time, or null when unknown/invalid. */
    @Synchronized
    fun lastScreenOffMsOrNull(): Long? {
        val value = lastScreenOffMs()
        val now = System.currentTimeMillis()
        return value.takeIf { it in 1..now }
    }

    @Synchronized
    fun lastUnlockMs(): Long =
        (prefs?.all?.get(KEY_LAST_UNLOCK_MS) as? Number)?.toLong() ?: 0L

    /**
     * Record an unlock. Returns how long the screen had been off
     * before it (ms), or -1 when unknown. When the gap looks like
     * sleep (long gap, morning-ish hour) the unlock minute becomes
     * one wake-time sample for the usual-wake estimate.
     */
    @Synchronized
    fun recordUnlock(nowMs: Long = System.currentTimeMillis()): Long {
        val screenOffAt = lastScreenOffMs()
        val gapMs = if (screenOffAt in 1 until nowMs) nowMs - screenOffAt else -1L
        prefs?.edit()?.putLong(KEY_LAST_UNLOCK_MS, nowMs)?.apply()
        // A wake sample needs a plausible sleep: at least the
        // user's morning-greeting sleep threshold (never below the
        // 3h floor, so naps don't count) and at most MAX_SLEEP_GAP
        // (an ancient screen-off stamp from when the service was
        // not running is not a night's sleep).
        val sampleThresholdMs = maxOf(
            MIN_SLEEP_GAP_MS,
            AssistantPrefs.morningMinSleepMinutes * 60_000L
        )
        if (learningEnabled && gapMs in sampleThresholdMs..MAX_SLEEP_GAP_MS) {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            if (hour in 3..13) {
                addWakeSample(
                    dateKey(nowMs),
                    hour * 60 + cal.get(Calendar.MINUTE)
                )
            }
        }
        return gapMs
    }

    private fun addWakeSample(date: String, minuteOfDay: Int) {
        val samples = wakeSamples().toMutableList()
        // First qualifying unlock of the day wins: a later long
        // screen-off the same day must not replace the real wake
        // time with e.g. 11:00.
        if (samples.any { it.first == date }) return
        samples.add(date to minuteOfDay)
        samples.removeAll { !isRecentSampleDate(it.first) }
        while (samples.size > MAX_WAKE_SAMPLES) samples.removeAt(0)
        val arr = JSONArray()
        for ((d, m) in samples) {
            arr.put(JSONObject().put("d", d).put("m", m))
        }
        prefs?.edit()?.putString(KEY_WAKE_MINUTES_JSON, arr.toString())?.apply()
    }

    @Synchronized
    fun wakeSamples(): List<Pair<String, Int>> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_WAKE_MINUTES_JSON)
            ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            RawPrefsBackup.backupRaw(store, KEY_WAKE_MINUTES_JSON, raw)
            return emptyList()
        }
        var dropped = false
        val seenDates = mutableSetOf<String>()
        val parsed = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                val date = obj?.optString("d").orEmpty()
                val minute = obj?.optInt("m", -1) ?: -1
                if (obj == null || date.isBlank() || minute !in 0..1439 ||
                    !seenDates.add(date)
                ) {
                    dropped = true
                    continue
                }
                add(date to minute)
            }
        }
        if (dropped || parsed.size > MAX_WAKE_SAMPLES) {
            RawPrefsBackup.backupRaw(store, KEY_WAKE_MINUTES_JSON, raw)
        }
        return parsed.takeLast(MAX_WAKE_SAMPLES)
    }

    /** Sample dates expire: only the last [SAMPLE_MAX_AGE_DAYS] count. */
    private fun isRecentSampleDate(date: String): Boolean {
        val parsed = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
            }.parse(date)?.time
        } catch (_: Exception) {
            null
        } ?: return false
        val now = System.currentTimeMillis()
        val ageMs = now - parsed
        return ageMs >= -DAY_MS && ageMs <= SAMPLE_MAX_AGE_DAYS * DAY_MS
    }

    /**
     * Median first-unlock minute once at least three mornings were
     * observed; null before that (Kaeni does not pretend to know).
     */
    @Synchronized
    fun usualWakeMinute(): Int? {
        if (!learningEnabled) return null
        val minutes = wakeSamples()
            .filter { isRecentSampleDate(it.first) }
            .map { it.second }.sorted()
        if (minutes.size < 3) return null
        return minutes[minutes.size / 2]
    }

    // ---- Repeated questions + ready replies ----

    /**
     * Count one asked question. Returns its new total count.
     * Only brain-bound questions are recorded by the caller; local
     * commands (time, alarm, WhatsApp…) already cost nothing.
     */
    @Synchronized
    fun recordQuestion(rawQuestion: String, nowMs: Long = System.currentTimeMillis()): Int {
        if (!learningEnabled) return 0
        val key = normalizeQuestion(rawQuestion)
        if (key.length < 4) return 0
        val table = questionTable().toMutableList()
        val hour = Calendar.getInstance().apply { timeInMillis = nowMs }
            .get(Calendar.HOUR_OF_DAY)
        val index = table.indexOfFirst { it.key == key }
        val updated = if (index >= 0) {
            val old = table[index]
            old.copy(
                count = old.count + 1,
                lastAtMs = nowMs,
                hours = old.hours.toMutableMap().apply {
                    this[hour] = (this[hour] ?: 0) + 1
                }
            )
        } else {
            QuestionRow(
                key = key,
                display = rawQuestion.trim().take(MAX_QUESTION_CHARS),
                count = 1,
                lastAtMs = nowMs,
                hours = mutableMapOf(hour to 1),
                lastReply = "",
                replyAtMs = 0L
            )
        }
        if (index >= 0) table[index] = updated else table.add(updated)
        while (table.size > MAX_QUESTIONS) {
            // Drop the least-asked, then oldest, row.
            val victim = table.minWithOrNull(
                compareBy<QuestionRow> { it.count }.thenBy { it.lastAtMs }
            ) ?: break
            table.remove(victim)
        }
        saveQuestionTable(table)
        // If the row itself was evicted by the cap, say so (0)
        // instead of reporting a count that was not kept.
        return if (table.any { it.key == key }) updated.count else 0
    }

    /** Remember the short reply Kaeni gave, for instant reuse later. */
    @Synchronized
    fun recordReply(rawQuestion: String, reply: String, nowMs: Long = System.currentTimeMillis()) {
        if (!learningEnabled) return
        val cleaned = reply.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isBlank() || cleaned.length > MAX_CACHED_REPLY_CHARS) return
        if (isTimeSensitive(rawQuestion)) return
        val key = normalizeQuestion(rawQuestion)
        if (key.length < 4) return
        val table = questionTable().toMutableList()
        val index = table.indexOfFirst { it.key == key }
        if (index < 0) return
        table[index] = table[index].copy(lastReply = cleaned, replyAtMs = nowMs)
        saveQuestionTable(table)
    }

    /**
     * A ready reply for a question he has asked at least
     * [READY_REPLY_MIN_COUNT] times, or null. Time-sensitive
     * questions («النهاردة», «دلوقتي», prices, news…) never reuse
     * an old answer, and cached replies expire after 30 days.
     */
    @Synchronized
    fun readyReply(rawQuestion: String, nowMs: Long = System.currentTimeMillis()): String? {
        if (!learningEnabled) return null
        if (isTimeSensitive(rawQuestion)) return null
        val key = normalizeQuestion(rawQuestion)
        val row = questionTable().firstOrNull { it.key == key } ?: return null
        if (row.count < READY_REPLY_MIN_COUNT) return null
        if (row.lastReply.isBlank()) return null
        // Future reply timestamps (clock moved back) are not fresh.
        if (row.replyAtMs <= 0L || row.replyAtMs > nowMs) return null
        if (nowMs - row.replyAtMs > REPLY_MAX_AGE_MS) return null
        return row.lastReply
    }

    /** Top repeated questions for the Settings summary. */
    @Synchronized
    fun topQuestions(limit: Int = 5): List<RepeatedQuestion> =
        questionTable()
            .sortedWith(compareByDescending<QuestionRow> { it.count }.thenByDescending { it.lastAtMs })
            .take(limit.coerceAtLeast(0))
            .map { row ->
                RepeatedQuestion(
                    question = row.display,
                    count = row.count,
                    usualHour = row.hours.maxByOrNull { it.value }?.key,
                    lastReply = row.lastReply
                )
            }

    @Synchronized
    fun clearAll() {
        val store = prefs ?: return
        val editor = store.edit()
            .remove(KEY_WAKE_MINUTES_JSON)
            .remove(KEY_QUESTIONS_JSON)
            .remove(KEY_LAST_UNLOCK_MS)
        RawPrefsBackup.removeBackups(editor, store, KEY_WAKE_MINUTES_JSON)
        RawPrefsBackup.removeBackups(editor, store, KEY_QUESTIONS_JSON)
        // Explicit erase is confirmed on disk, not fire-and-forget.
        editor.commit()
        // last_screen_off stays: the morning greeting needs it to
        // avoid speaking after a two-minute screen-off, and it is a
        // single overwritten timestamp, not history.
    }

    // ---- internals ----

    private data class QuestionRow(
        val key: String,
        val display: String,
        val count: Int,
        val lastAtMs: Long,
        val hours: MutableMap<Int, Int>,
        val lastReply: String,
        val replyAtMs: Long
    )

    private fun questionTable(): List<QuestionRow> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_QUESTIONS_JSON)
            ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            RawPrefsBackup.backupRaw(store, KEY_QUESTIONS_JSON, raw)
            return emptyList()
        }
        var dropped = false
        val parsed = buildList {
            for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    val key = obj?.optString("k").orEmpty()
                    if (obj == null || key.isBlank()) {
                        dropped = true
                        continue
                    }
                    val hours = mutableMapOf<Int, Int>()
                    val hoursObj = obj.optJSONObject("h")
                    if (hoursObj != null) {
                        val names = hoursObj.names()
                        if (names != null) {
                            for (j in 0 until names.length()) {
                                val name = names.optString(j)
                                val hour = name.toIntOrNull() ?: continue
                                if (hour in 0..23) hours[hour] = hoursObj.optInt(name, 0)
                            }
                        }
                    }
                    add(
                        QuestionRow(
                            key = key.take(MAX_QUESTION_CHARS),
                            display = obj.optString("q", key)
                                .take(MAX_QUESTION_CHARS),
                            count = obj.optInt("c", 0).coerceAtLeast(0),
                            lastAtMs = obj.optLong("at", 0L).coerceAtLeast(0L),
                            hours = hours,
                            lastReply = obj.optString("r")
                                .take(MAX_CACHED_REPLY_CHARS),
                            replyAtMs = obj.optLong("rat", 0L).coerceAtLeast(0L)
                        )
                    )
                }
        }
        if (dropped || parsed.size > MAX_QUESTIONS) {
            RawPrefsBackup.backupRaw(store, KEY_QUESTIONS_JSON, raw)
        }
        return parsed.takeLast(MAX_QUESTIONS)
    }

    private fun saveQuestionTable(table: List<QuestionRow>) {
        val arr = JSONArray()
        for (row in table) {
            val hoursObj = JSONObject()
            for ((hour, count) in row.hours) hoursObj.put(hour.toString(), count)
            arr.put(
                JSONObject()
                    .put("k", row.key)
                    .put("q", row.display)
                    .put("c", row.count)
                    .put("at", row.lastAtMs)
                    .put("h", hoursObj)
                    .put("r", row.lastReply)
                    .put("rat", row.replyAtMs)
            )
        }
        prefs?.edit()?.putString(KEY_QUESTIONS_JSON, arr.toString())?.apply()
    }

    private fun dateKey(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(nowMs)

    private fun isTimeSensitive(rawQuestion: String): Boolean {
        val text = normalizeQuestion(rawQuestion)
        return TIME_SENSITIVE_WORDS.any { text.contains(it) }
    }

    /** Screen off at least this long before an unlock = sleep. */
    const val MIN_SLEEP_GAP_MS = 3L * 60L * 60L * 1000L

    /** Longer than this is a stale stamp, not one night's sleep. */
    private const val MAX_SLEEP_GAP_MS = 18L * 60L * 60L * 1000L
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val SAMPLE_MAX_AGE_DAYS = 30L
    private const val REPLY_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

    private val TIME_SENSITIVE_WORDS = listOf(
        "النهارده", "اليوم", "دلوقتي", "الان", "بكره", "امبارح",
        "الساعه كام", "الطقس", "الجو", "اخبار", "سعر", "كام جنيه",
        "الدولار", "الدهب", "الماتش", "نتيجه"
    )

    /** Same Arabic normalization the rest of Kaeni matches with. */
    fun normalizeQuestion(raw: String): String {
        val normalized = com.kaeni.assistant.util.ArabicText.normalize(raw)
        return com.kaeni.assistant.util.ArabicText.stripWakePhrase(normalized)
            .take(MAX_QUESTION_CHARS)
    }
}
