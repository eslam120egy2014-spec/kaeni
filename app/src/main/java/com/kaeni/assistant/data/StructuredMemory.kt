package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import com.kaeni.assistant.ai.BrainCore
import com.kaeni.assistant.ai.MemoryCategory
import com.kaeni.assistant.util.ArabicText
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kaeni 0.14.0 structured memory: remembered facts with an automatic
 * [MemoryCategory], relevance search, and a sensitive-data gate.
 *
 * Lives in its OWN private SharedPreferences file
 * ("kaeni_structured_memory") and never touches the legacy
 * "kaeni_memory" store ([MemoryStore]) — the two can run side by
 * side while callers migrate. Everything stays on-device; only a
 * capped, query-relevant snippet ([promptSnippet]) is meant to ride
 * along in a brain request the user himself triggered.
 *
 * Pure classification / scoring / sensitivity logic lives in
 * [BrainCore]; this object is only persistence + Egyptian phrasing.
 */
object StructuredMemory {

    data class Entry(
        val text: String,
        val category: MemoryCategory,
        val createdAtMs: Long
    )

    /** Outcome of [remember]; callers phrase each case for the user. */
    sealed class RememberResult {
        data class Saved(val entry: Entry) : RememberResult()
        object Empty : RememberResult()

        /** Refused: looks like a password / card / bank / OTP secret. */
        object Sensitive : RememberResult()
        object Duplicate : RememberResult()
        object NotInitialized : RememberResult()
    }

    private const val PREFS_NAME = "kaeni_structured_memory"
    private const val KEY_ENTRIES = "entries_json"

    /** Hard caps so memory can never grow into a token bonfire. */
    const val MAX_ENTRIES = 120
    const val MAX_ENTRY_CHARS = 200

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
     * Remember [rawText]. Rejects blank text, sensitive secrets
     * (passwords / cards / bank / OTP — see
     * [BrainCore.isSensitiveToRemember]) and duplicates (compared
     * after Arabic normalization, so «أخويا اسمه أحمد» and «اخويا
     * اسمه احمد» are the same fact). Category is auto-classified
     * unless [category] is given explicitly. Oldest entries are
     * dropped past [MAX_ENTRIES].
     */
    @Synchronized
    fun remember(rawText: String, category: MemoryCategory? = null): RememberResult {
        if (prefs == null) return RememberResult.NotInitialized
        val text = rawText.trim().replace(Regex("\\s+"), " ").take(MAX_ENTRY_CHARS)
        if (text.isBlank()) return RememberResult.Empty
        if (BrainCore.isSensitiveToRemember(text)) return RememberResult.Sensitive

        val current = all().toMutableList()
        val normalizedNew = ArabicText.normalize(text)
        if (current.any { ArabicText.normalize(it.text) == normalizedNew }) {
            return RememberResult.Duplicate
        }
        val entry = Entry(
            text = text,
            category = category ?: BrainCore.classifyMemory(text),
            createdAtMs = System.currentTimeMillis()
        )
        current.add(entry)
        while (current.size > MAX_ENTRIES) current.removeAt(0)
        save(current)
        return RememberResult.Saved(entry)
    }

    /** All entries, oldest first. Corrupt JSON is backed up, not wiped. */
    @Synchronized
    fun all(): List<Entry> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_ENTRIES) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            RawPrefsBackup.backupRaw(store, KEY_ENTRIES, raw)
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
                val category = try {
                    MemoryCategory.valueOf(obj.optString("c"))
                } catch (_: Exception) {
                    MemoryCategory.FACT
                }
                add(Entry(text, category, obj.optLong("at", 0L)))
            }
        }
        if (dropped || parsed.size > MAX_ENTRIES) {
            RawPrefsBackup.backupRaw(store, KEY_ENTRIES, raw)
        }
        return parsed.takeLast(MAX_ENTRIES)
    }

    @Synchronized
    fun count(): Int = all().size

    @Synchronized
    fun byCategory(category: MemoryCategory): List<Entry> =
        all().filter { it.category == category }

    /**
     * Entries relevant to [query], best first (ties: newest first),
     * at most [limit]. Unrelated entries are not returned.
     */
    @Synchronized
    fun search(query: String, limit: Int = 5): List<Entry> {
        if (limit <= 0 || query.isBlank()) return emptyList()
        return all().withIndex()
            .map { (index, entry) ->
                Triple(entry, BrainCore.scoreMemory(query, entry.text), index)
            }
            .filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Triple<Entry, Int, Int>> { it.second }
                    .thenByDescending { it.third }
            )
            .take(limit)
            .map { it.first }
    }

    /**
     * Forget every entry matching [query] and return how many were
     * removed. Requires a real word match (score >= 2, i.e. at least
     * one exact content word) so a vague query cannot wipe memory;
     * blank query removes nothing.
     */
    @Synchronized
    fun forgetMatching(query: String): Int {
        if (prefs == null || query.isBlank()) return 0
        val current = all()
        val kept = current.filter { BrainCore.scoreMemory(query, it.text) < 2 }
        val removed = current.size - kept.size
        if (removed > 0) save(kept)
        return removed
    }

    /** Explicit erase of the structured store only (incl. backups). */
    @Synchronized
    fun clearAll() {
        val store = prefs ?: return
        val editor = store.edit().remove(KEY_ENTRIES)
        RawPrefsBackup.removeBackups(editor, store, KEY_ENTRIES)
        editor.commit()
    }

    /**
     * Spoken Egyptian summary for «انت فاكر إيه عني»: total, a
     * per-category breakdown, and the newest few facts as examples.
     * Fully on-device.
     */
    @Synchronized
    fun spokenSummary(): String {
        val entries = all()
        if (entries.isEmpty()) {
            return "لسه ما حفظتش حاجة في الذاكرة المنظمة يا صاحبي. " +
                "قولي «افتكر إن» وبعدها الحاجة، وأنا أصنفها وأحفظها عندي على الموبايل."
        }
        val breakdown = MemoryCategory.values()
            .map { category -> category to entries.count { it.category == category } }
            .filter { it.second > 0 }
            .joinToString("، و") { (category, n) -> "$n ${category.pluralAr}" }
        val examples = entries.takeLast(3).reversed()
            .joinToString("، و") { it.text.trimEnd('.') }
        return "أنا فاكر ${entries.size} حاجة: $breakdown. " +
            "وآخر حاجات حفظتها: $examples."
    }

    /**
     * Compact snippet for the brain's system prompt: only entries
     * relevant to [query] (newest relevant first), hard-capped at
     * [maxChars]. A blank query falls back to the newest entries;
     * a query with no relevant entry returns "" rather than burning
     * tokens on unrelated facts.
     */
    @Synchronized
    fun promptSnippet(query: String, maxChars: Int = 400): String {
        val relevant = if (query.isBlank()) {
            all().takeLast(6).reversed()
        } else {
            search(query, limit = 6)
        }
        if (relevant.isEmpty()) return ""
        val sb = StringBuilder("حاجات فاكرها عنه ومرتبطة بكلامه: ")
        for (entry in relevant) {
            val piece = entry.text.trimEnd('.') + "؛ "
            if (sb.length + piece.length > maxChars) break
            sb.append(piece)
        }
        val result = sb.toString().trim().trimEnd('؛', ' ')
        // Header alone (nothing fit) is not worth sending.
        return if (result.endsWith("بكلامه:")) "" else result
    }

    private fun save(entries: List<Entry>) {
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject()
                    .put("t", entry.text)
                    .put("c", entry.category.name)
                    .put("at", entry.createdAtMs)
            )
        }
        prefs?.edit()?.putString(KEY_ENTRIES, arr.toString())?.apply()
    }
}
