package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * The last important notifications Kaeni noticed (WhatsApp messages,
 * missed calls), kept ONLY on the phone so the user can ask
 * «فيه إشعارات إيه» and Kaeni answers from here without any network.
 * Nothing in this file is ever sent to a server.
 */
object NotificationInbox {

    data class Item(val spoken: String, val atMs: Long)

    private const val PREFS_NAME = "kaeni_notification_inbox"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_ITEMS = 10
    private const val MAX_TEXT_CHARS = 300

    /** Notifications older than this are no longer "recent". */
    private const val MAX_AGE_MS = 48L * 60L * 60L * 1000L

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
    fun add(spoken: String) {
        if (prefs == null) return
        val text = spoken.trim().take(MAX_TEXT_CHARS)
        if (text.isBlank()) return
        val current = items().toMutableList()
        // Same text again within a minute = the same notification
        // re-posted by the app; don't stack duplicates. Checked
        // against every recent item (A-B-A counts too), and a
        // future timestamp (clock moved back) is not "within a
        // minute".
        val now = System.currentTimeMillis()
        if (current.any { it.spoken == text && now - it.atMs in 0 until 60_000 }) {
            return
        }
        current.add(Item(text, now))
        while (current.size > MAX_ITEMS) current.removeAt(0)
        val arr = JSONArray()
        for (item in current) {
            arr.put(JSONObject().put("t", item.spoken).put("at", item.atMs))
        }
        prefs?.edit()?.putString(KEY_ITEMS, arr.toString())?.apply()
    }

    @Synchronized
    fun items(): List<Item> {
        val store = prefs ?: return emptyList()
        val raw = RawPrefsBackup.rawString(store, KEY_ITEMS)
            ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            // Preserve corrupt raw bytes before any save overwrites.
            RawPrefsBackup.backupRaw(store, KEY_ITEMS, raw)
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
                add(
                    Item(
                        text.take(MAX_TEXT_CHARS),
                        obj.optLong("at", 0L)
                    )
                )
            }
        }
        if (dropped || parsed.size > MAX_ITEMS) {
            RawPrefsBackup.backupRaw(store, KEY_ITEMS, raw)
        }
        // Expired items stop being presented as recent; a future
        // timestamp (clock change) is kept rather than trusted.
        val now = System.currentTimeMillis()
        return parsed
            .filter { it.atMs > 0L && now - it.atMs <= MAX_AGE_MS }
            .takeLast(MAX_ITEMS)
    }

    /** Explicit erase (incl. corrupt backups), confirmed on disk. */
    @Synchronized
    fun clear() {
        val store = prefs ?: return
        val editor = store.edit().remove(KEY_ITEMS)
        RawPrefsBackup.removeBackups(editor, store, KEY_ITEMS)
        editor.commit()
    }

    /** Spoken summary for «فيه إشعارات إيه» — newest first, capped. */
    @Synchronized
    fun spokenSummary(): String {
        val recent = items().takeLast(4).reversed()
        if (recent.isEmpty()) {
            return "مفيش إشعارات مهمة وصلت يا صاحبي، أو قراءة الإشعارات لسه مش مفعّلة من الإعدادات."
        }
        return "آخر إشعارات مهمة: " + recent.joinToString("، و") {
            it.spoken.trimEnd('.')
        } + "."
    }
}
