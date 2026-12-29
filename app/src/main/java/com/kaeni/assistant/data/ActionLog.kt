package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local, on-device log of control actions Kaeni performed
 * («فتحت يوتيوب», «دوست تشغيل», «نزلت لتحت») so the user can
 * always see what was done on their phone. Stored only in private
 * SharedPreferences ("kaeni_action_log"); never leaves the device.
 *
 * Privacy rules, enforced here regardless of caller:
 * - Callers log the action and a short detail only — never screen
 *   content, message bodies, or passwords. As a backstop, details
 *   are truncated to [MAX_DETAIL_CHARS] chars, newlines stripped,
 *   and long digit runs (7+, e.g. phone/card numbers) redacted.
 * - At most [MAX_ENTRIES] entries are kept; oldest drop off.
 * - [clear] wipes the log completely.
 *
 * Safe to call before [init]: logging is a no-op and [recent]
 * returns an empty list.
 */
object ActionLog {

    private const val PREFS_NAME = "kaeni_action_log"
    private const val KEY_ENTRIES_JSON = "entries_json"
    private const val MAX_ENTRIES = 100
    private const val MAX_DETAIL_CHARS = 120
    private const val MAX_ACTION_CHARS = 60

    private val DIGIT_RUN = Regex("\\d{7,}")
    private val WHITESPACE = Regex("\\s+")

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

    /**
     * Records one performed action, newest first. [detail] is a
     * short human-readable note (app name, button label) — never
     * screen content or secrets; see class doc for the backstops.
     */
    @Synchronized
    fun log(action: String, detail: String = "") {
        val store = prefs ?: return
        val cleanAction = sanitize(action, MAX_ACTION_CHARS)
        if (cleanAction.isBlank()) return
        val cleanDetail = sanitize(detail, MAX_DETAIL_CHARS)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date())
        val entry = if (cleanDetail.isBlank()) {
            "$stamp — $cleanAction"
        } else {
            "$stamp — $cleanAction: $cleanDetail"
        }
        val entries = readEntries(store).toMutableList()
        entries.add(0, entry)
        while (entries.size > MAX_ENTRIES) entries.removeAt(entries.lastIndex)
        val json = JSONArray()
        entries.forEach { json.put(it) }
        store.edit().putString(KEY_ENTRIES_JSON, json.toString()).apply()
    }

    /** Most recent entries first, at most [limit] of them. */
    @Synchronized
    fun recent(limit: Int = 20): List<String> {
        val store = prefs ?: return emptyList()
        if (limit <= 0) return emptyList()
        return readEntries(store).take(limit)
    }

    /** Wipes the whole log. */
    @Synchronized
    fun clear() {
        prefs?.edit()?.remove(KEY_ENTRIES_JSON)?.apply()
    }

    private fun readEntries(store: SharedPreferences): List<String> {
        val raw = try {
            store.getString(KEY_ENTRIES_JSON, null)
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return try {
            val json = JSONArray(raw)
            List(json.length()) { json.optString(it) }
                .filter { it.isNotBlank() }
                .take(MAX_ENTRIES)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun sanitize(text: String, maxChars: Int): String =
        text.replace(WHITESPACE, " ")
            .replace(DIGIT_RUN, "•••")
            .trim()
            .take(maxChars)
}
