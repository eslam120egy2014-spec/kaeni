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
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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

    @Synchronized
    fun lastScreenOffMs(): Long = prefs?.getLong(KEY_LAST_SCREEN_OFF_MS, 0L) ?: 0L

    @Synchronized
    fun lastUnlockMs(): Long = prefs?.getLong(KEY_LAST_UNLOCK_MS, 0L) ?: 0L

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
        if (learningEnabled && gapMs >= MIN_SLEEP_GAP_MS) {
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
        samples.removeAll { it.first == date }
        samples.add(date to minuteOfDay)
        while (samples.size > MAX_WAKE_SAMPLES) samples.removeAt(0)
        val arr = JSONArray()
        for ((d, m) in samples) {
            arr.put(JSONObject().put("d", d).put("m", m))
        }
        prefs?.edit()?.putString(KEY_WAKE_MINUTES_JSON, arr.toString())?.apply()
    }

    @Synchronized
    fun wakeSamples(): List<Pair<String, Int>> {
        val raw = prefs?.getString(KEY_WAKE_MINUTES_JSON, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val date = obj.optString("d")
                    val minute = obj.optInt("m", -1)
                    if (date.isNotBlank() && minute in 0..1439) add(date to minute)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Median first-unlock minute once at least three mornings were
     * observed; null before that (Kaeni does not pretend to know).
     */
    @Synchronized
    fun usualWakeMinute(): Int? {
        if (!learningEnabled) return null
        val minutes = wakeSamples().map { it.second }.sorted()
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
        return updated.count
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
        if (nowMs - row.replyAtMs > REPLY_MAX_AGE_MS) return null
        return row.lastReply
    }

    /** Top repeated questions for the Settings summary. */
    @Synchronized
    fun topQuestions(limit: Int = 5): List<RepeatedQuestion> =
        questionTable()
            .sortedWith(compareByDescending<QuestionRow> { it.count }.thenByDescending { it.lastAtMs })
            .take(limit)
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
        prefs?.edit()
            ?.remove(KEY_WAKE_MINUTES_JSON)
            ?.remove(KEY_QUESTIONS_JSON)
            ?.remove(KEY_LAST_UNLOCK_MS)
            ?.apply()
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
        val raw = prefs?.getString(KEY_QUESTIONS_JSON, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val key = obj.optString("k")
                    if (key.isBlank()) continue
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
                            key = key,
                            display = obj.optString("q", key),
                            count = obj.optInt("c", 0),
                            lastAtMs = obj.optLong("at", 0L),
                            hours = hours,
                            lastReply = obj.optString("r"),
                            replyAtMs = obj.optLong("rat", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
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

    companion object {
        /** Screen off at least this long before an unlock = sleep. */
        const val MIN_SLEEP_GAP_MS = 3L * 60L * 60L * 1000L
        private const val REPLY_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

        private val TIME_SENSITIVE_WORDS = listOf(
            "النهارده", "اليوم", "دلوقتي", "الان", "بكره", "امبارح",
            "الساعه كام", "الطقس", "الجو", "اخبار", "سعر", "كام جنيه",
            "الدولار", "الدهب", "الماتش", "نتيجه"
        )

        /** Same Arabic normalization the rest of Kaeni matches with. */
        fun normalizeQuestion(raw: String): String {
            val westernDigits = buildString {
                for (c in raw) {
                    append(
                        when (c) {
                            in '٠'..'٩' -> '0' + (c - '٠')
                            in '۰'..'۹' -> '0' + (c - '۰')
                            else -> c
                        }
                    )
                }
            }
            var text = westernDigits
                .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
                .replace('أ', 'ا')
                .replace('إ', 'ا')
                .replace('آ', 'ا')
                .replace('ى', 'ي')
                .replace('ة', 'ه')
                .replace('ئ', 'ي')
                .replace('ؤ', 'و')
                .replace(Regex("[؟?!.،,؛:]"), " ")
                .replace(Regex("\\s+"), " ")
                .lowercase(Locale.getDefault())
                .trim()
            for (prefix in listOf("يا كائني ", "كائني ", "اصحي ", "اصحى ")) {
                if (text.startsWith(prefix)) {
                    text = text.removePrefix(prefix).trim()
                    break
                }
            }
            return text.take(MAX_QUESTION_CHARS)
        }
    }
}
