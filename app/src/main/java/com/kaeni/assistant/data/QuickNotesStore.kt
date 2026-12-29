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
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                }
            }
        }
    }

    @Synchronized
    fun items(): List<NoteItem> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_ITEMS_JSON)
            ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            // Preserve corrupt raw bytes before any save overwrites.
            RawPrefsBackup.backupRaw(store, KEY_ITEMS_JSON, raw)
            return emptyList()
        }
        var dropped = false
        val parsed = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                val text = obj?.optString("t")?.trim().orEmpty()
                if (obj == null || text.isBlank()) {
                    dropped = true
                    continue
                }
                add(NoteItem(text, obj.optLong("at", 0L)))
            }
        }
        if (dropped || parsed.size > MAX_ITEMS) {
            RawPrefsBackup.backupRaw(store, KEY_ITEMS_JSON, raw)
        }
        return parsed.takeLast(MAX_ITEMS)
    }

    /** Adds one or more items; returns list of newly added items (skipping duplicates). */
    @Synchronized
    fun addItems(rawItems: List<String>, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (prefs == null) return emptyList()
        val current = items().toMutableList()
        val added = mutableListOf<NoteItem>()
        for (raw in rawItems) {
            val clean = raw.trim().replace(Regex("\\s+"), " ").take(MAX_ITEM_CHARS)
            if (clean.isBlank()) continue
            val norm = ArabicText.normalize(clean)
            if (current.any { ArabicText.normalize(it.text) == norm }) continue
            val item = NoteItem(clean, nowMs)
            current.add(item)
            added += item
            while (current.size > MAX_ITEMS) current.removeAt(0)
        }
        if (added.isNotEmpty()) save(current)
        // Only report items still present after cap eviction: an
        // item evicted by the same batch was not really "added".
        return added.filter { it in current }.map { it.text }
    }

    /**
     * Removes the item matching [rawQuery]. Exact (normalized,
     * with/without «ال») matches win first — deleting «لبن» must
     * never take «لبن بودرة» while «لبن» itself is in the list.
     * Otherwise only whole-word containment counts, and only when
     * exactly one candidate matches; an ambiguous query deletes
     * nothing and returns null rather than guessing wrong.
     */
    @Synchronized
    fun removeByText(rawQuery: String): String? {
        val query = ArabicText.normalize(rawQuery).trim()
        if (query.isBlank()) return null
        val queryBare = query.removePrefix("ال").trim()
        val current = items().toMutableList()

        fun bare(normalized: String): String =
            normalized.removePrefix("ال").trim()

        var idx = current.indexOfFirst { item ->
            val n = ArabicText.normalize(item.text)
            n == query || bare(n) == queryBare
        }
        if (idx < 0 && queryBare.length >= 2) {
            val queryWords = queryBare.split(" ")
            val candidates = current.indices.filter { i ->
                val itemBare = bare(ArabicText.normalize(current[i].text))
                // «ال» alone (bare == "") or a single letter must
                // never match by containment.
                if (itemBare.length < 2) {
                    false
                } else {
                    val itemWords = itemBare.split(" ")
                    containsWordSequence(itemWords, queryWords) ||
                        containsWordSequence(queryWords, itemWords)
                }
            }
            if (candidates.size == 1) idx = candidates.single()
        }
        if (idx < 0) return null
        val removed = current.removeAt(idx)
        save(current)
        return removed.text
    }

    /** True when [needle] appears in [haystack] as whole words. */
    private fun containsWordSequence(
        haystack: List<String>,
        needle: List<String>
    ): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        return (0..haystack.size - needle.size).any { start ->
            haystack.subList(start, start + needle.size) == needle
        }
    }

    @Synchronized
    fun removeAt(index: Int): NoteItem? {
        val current = items().toMutableList()
        if (index !in current.indices) return null
        val removed = current.removeAt(index)
        save(current)
        return removed
    }

    /** Explicit erase (incl. corrupt backups), confirmed on disk. */
    @Synchronized
    fun clearAll() {
        val store = prefs ?: return
        val editor = store.edit().remove(KEY_ITEMS_JSON)
        RawPrefsBackup.removeBackups(editor, store, KEY_ITEMS_JSON)
        editor.commit()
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
