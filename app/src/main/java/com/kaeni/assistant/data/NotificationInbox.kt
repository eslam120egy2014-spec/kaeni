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

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    @Synchronized
    fun add(spoken: String) {
        val text = spoken.trim()
        if (text.isBlank()) return
        val current = items().toMutableList()
        // Same text again within a minute = the same notification
        // re-posted by the app; don't stack duplicates.
        val now = System.currentTimeMillis()
        if (current.lastOrNull()?.let { it.spoken == text && now - it.atMs < 60_000 } == true) {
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
        val raw = prefs?.getString(KEY_ITEMS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("t").trim()
                    if (text.isNotBlank()) add(Item(text, obj.optLong("at", 0L)))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear() {
        prefs?.edit()?.remove(KEY_ITEMS)?.apply()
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
