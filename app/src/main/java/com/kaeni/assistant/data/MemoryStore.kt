package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kaeni's small on-device memory: the user's name, appointments and
 * things he asked Kaeni to remember («افتكر إن...»).
 *
 * Stored ONLY in private SharedPreferences on the phone. A short
 * snippet (capped) rides along in the brain's system prompt so replies
 * feel personal without burning tokens; the full list never leaves
 * the device except for that capped snippet inside a request the
 * user himself triggered by asking the brain a question.
 */
object MemoryStore {

    data class Memory(val text: String, val createdAtMs: Long)

    private const val PREFS_NAME = "kaeni_memory"
    private const val KEY_FACTS = "facts_json"
    private const val KEY_USER_NAME = "user_name"

    /** Hard cap so memory can never grow into a token bonfire. */
    const val MAX_FACTS = 60
    const val MAX_FACT_CHARS = 160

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
    fun userName(): String =
        (prefs?.all?.get(KEY_USER_NAME) as? String).orEmpty().trim()

    @Synchronized
    fun setUserName(name: String) {
        prefs?.edit()?.putString(KEY_USER_NAME, name.trim().take(40))?.apply()
    }

    @Synchronized
    fun facts(): List<Memory> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_FACTS) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            // Corrupt JSON must not be silently replaced by the next
            // save: preserve the raw bytes first.
            RawPrefsBackup.backupRaw(store, KEY_FACTS, raw)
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
                add(Memory(text, obj.optLong("at", 0L)))
            }
        }
        if (dropped || parsed.size > MAX_FACTS) {
            RawPrefsBackup.backupRaw(store, KEY_FACTS, raw)
        }
        return parsed.takeLast(MAX_FACTS)
    }

    /** Returns true if stored, false if it was blank or an exact duplicate. */
    @Synchronized
    fun remember(rawText: String): Boolean {
        if (prefs == null) return false
        val text = rawText.trim().replace(Regex("\\s+"), " ").take(MAX_FACT_CHARS)
        if (text.isBlank()) return false
        val current = facts().toMutableList()
        if (current.any { it.text.equals(text, ignoreCase = true) }) return false
        current.add(Memory(text, System.currentTimeMillis()))
        while (current.size > MAX_FACTS) current.removeAt(0)
        save(current)
        return true
    }

    @Synchronized
    fun forgetAt(index: Int): Memory? {
        val current = facts().toMutableList()
        if (index !in current.indices) return null
        val removed = current.removeAt(index)
        save(current)
        return removed
    }

    /**
     * Forget legacy facts matching [query] with the same real-word
     * gate as structured memory, so one forget command cannot leave
     * the same fact alive in the other store/prompt.
     */
    @Synchronized
    fun forgetMatching(query: String): Int {
        if (prefs == null || query.isBlank()) return 0
        val current = facts()
        val kept = current.filter {
            com.kaeni.assistant.ai.BrainCore.scoreMemory(query, it.text) < 2
        }
        val removed = current.size - kept.size
        if (removed > 0) save(kept)
        return removed
    }

    /** Explicit erase (incl. corrupt backups), confirmed on disk. */
    @Synchronized
    fun clearAll() {
        val store = prefs ?: return
        val editor = store.edit().remove(KEY_FACTS).remove(KEY_USER_NAME)
        RawPrefsBackup.removeBackups(editor, store, KEY_FACTS)
        editor.commit()
    }

    /**
     * Compact snippet for the brain's system prompt. Newest facts
     * first, hard-capped in characters so it costs a handful of
     * tokens, never a paragraph.
     */
    @Synchronized
    fun promptSnippet(maxChars: Int = 400): String {
        val name = userName()
        val recent = facts().takeLast(12).reversed()
        if (name.isBlank() && recent.isEmpty()) return ""
        val sb = StringBuilder()
        if (name.isNotBlank()) sb.append("اسم صاحبك: ").append(name).append(". ")
        if (recent.isNotEmpty()) {
            sb.append("حاجات فاكرها عنه: ")
            for (fact in recent) {
                val piece = fact.text.trimEnd('.') + "؛ "
                if (sb.length + piece.length > maxChars) break
                sb.append(piece)
            }
        }
        return sb.toString().trim().trimEnd('؛', ' ')
    }

    /** Spoken recall for «انت فاكر إيه عني» — fully on-device. */
    @Synchronized
    fun spokenRecall(): String {
        val name = userName()
        val all = facts()
        if (name.isBlank() && all.isEmpty()) {
            return "لسه معرفش حاجة عنك يا صاحبي. قولي «افتكر إن» وبعدها الحاجة، وأنا أحفظها عندي على الموبايل."
        }
        val sb = StringBuilder()
        if (name.isNotBlank()) sb.append("إنت ").append(name).append(". ")
        if (all.isNotEmpty()) {
            val shown = all.takeLast(5)
            sb.append("وفاكر: ")
            sb.append(shown.joinToString("، و") { it.text.trimEnd('.') })
            sb.append(".")
            if (all.size > shown.size) {
                sb.append(" ولسه عندي ${all.size - shown.size} حاجة تانية محفوظة.")
            }
        }
        return sb.toString()
    }

    private fun save(facts: List<Memory>) {
        val arr = JSONArray()
        for (fact in facts) {
            arr.put(JSONObject().put("t", fact.text).put("at", fact.createdAtMs))
        }
        prefs?.edit()?.putString(KEY_FACTS, arr.toString())?.apply()
    }
}
