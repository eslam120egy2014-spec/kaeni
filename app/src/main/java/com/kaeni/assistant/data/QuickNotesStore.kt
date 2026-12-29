package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import com.kaeni.assistant.util.ArabicText
import org.json.JSONArray
import org.json.JSONObject

/**
 * On-device voice shopping & quick tasks list («ضيف لبن لقائمة الطلبات»).
 * Stored strictly locally in private SharedPreferences; never leaves the device.
 */
object QuickNotesStore {

    data class NoteItem(val text: String, val createdAtMs: Long)

    private const val PREFS_NAME = "kaeni_quick_notes"
    private const val KEY_ITEMS_JSON = "items_json"
    private const val MAX_ITEMS = 60
    private const val MAX_ITEM_CHARS = 100

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    @Synchronized
    fun items(): List<NoteItem> {
        val raw = prefs?.getString(KEY_ITEMS_JSON, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("t").trim()
                    if (text.isNotBlank()) {
                        add(NoteItem(text, obj.optLong("at", 0L)))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Adds one or more items; returns list of newly added items (skipping duplicates). */
    @Synchronized
    fun addItems(rawItems: List<String>, nowMs: Long = System.currentTimeMillis()): List<String> {
        val current = items().toMutableList()
        val added = mutableListOf<String>()
        for (raw in rawItems) {
            val clean = raw.trim().replace(Regex("\\s+"), " ").take(MAX_ITEM_CHARS)
            if (clean.isBlank()) continue
            val norm = ArabicText.normalize(clean)
            if (current.any { ArabicText.normalize(it.text) == norm }) continue
            current.add(NoteItem(clean, nowMs))
            added += clean
            while (current.size > MAX_ITEMS) current.removeAt(0)
        }
        if (added.isNotEmpty()) save(current)
        return added
    }

    /** Removes the first item fuzzy-matching [rawQuery]. Returns removed item text or null. */
    @Synchronized
    fun removeByText(rawQuery: String): String? {
        val query = ArabicText.normalize(rawQuery).removePrefix("ال").trim()
        if (query.isBlank()) return null
        val current = items().toMutableList()
        val idx = current.indexOfFirst { item ->
            val n = ArabicText.normalize(item.text)
            val nBare = n.removePrefix("ال")
            n == query || nBare == query || n.contains(query) || query.contains(nBare)
        }
        if (idx < 0) return null
        val removed = current.removeAt(idx)
        save(current)
        return removed.text
    }

    @Synchronized
    fun removeAt(index: Int): NoteItem? {
        val current = items().toMutableList()
        if (index !in current.indices) return null
        val removed = current.removeAt(index)
        save(current)
        return removed
    }

    @Synchronized
    fun clearAll() {
        prefs?.edit()?.remove(KEY_ITEMS_JSON)?.apply()
    }

    @Synchronized
    fun spokenSummary(): String {
        val all = items()
        if (all.isEmpty()) {
            return "قائمة الطلبات فاضية يا صاحبي. قولي «ضيف لبن وعيش للقائمة» وأنا أسجلهم."
        }
        val shown = all.takeLast(8)
        val extra = if (all.size > shown.size) "، ولسه فيه ${all.size - shown.size} غيرهم" else ""
        return "في قائمتك دلوقتي: " + shown.joinToString("، و") { it.text } + extra + "."
    }

    /** Splits a spoken Egyptian list like "لبن وعيش وجبنة" cleanly into separate items. */
    fun splitSpokenList(raw: String): List<String> {
        val trimmed = raw.trim().replace(Regex("[؟?!.،,؛:]+$"), "")
        if (trimmed.isBlank()) return emptyList()
        return trimmed
            .split(Regex("""\s*(?:،|,|\s+و\s*|^و(?=\S)|(?<=\s)و(?=\S))\s*"""))
            .map { it.trim().removePrefix("و ").trim() }
            .filter { it.length >= 2 }
            .distinct()
            .ifEmpty { listOf(trimmed) }
    }

    private fun save(list: List<NoteItem>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().put("t", item.text).put("at", item.createdAtMs))
        }
        prefs?.edit()?.putString(KEY_ITEMS_JSON, arr.toString())?.apply()
    }
}
