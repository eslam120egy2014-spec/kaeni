package com.kaeni.assistant.ai

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Counts how many API requests actually went out to each provider today,
 * so the user can see the burn with his own eyes in Settings instead of
 * guessing why a free key ran out. Stored on-device only, resets daily.
 */
object UsageCounter {

    const val PROVIDER_GEMINI = "Gemini"
    const val PROVIDER_GROQ = "Groq"
    const val PROVIDER_OPENROUTER = "OpenRouter"
    const val PROVIDER_OPENAI = "OpenAI / متوافق"

    val KNOWN_PROVIDERS = listOf(
        PROVIDER_GEMINI,
        PROVIDER_GROQ,
        PROVIDER_OPENROUTER,
        PROVIDER_OPENAI
    )

    private const val PREFS_NAME = "kaeni_usage_counter"
    private const val KEY_DATE = "date"

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    /**
     * Call when a provider actually responds to a request.
     * Callers hook this into the HTTP response, not the attempt,
     * so requests that never left the phone (no network, cancelled
     * before sending) are not counted as quota burn.
     */
    @Synchronized
    fun record(providerName: String) {
        val p = prefs ?: return
        rollOverIfNewDay(p)
        val key = keyFor(providerName)
        p.edit().putInt(key, p.getInt(key, 0) + 1).apply()
    }

    /** Today's counts per provider (known providers always present). */
    @Synchronized
    fun todayCounts(): Map<String, Int> {
        val p = prefs ?: return KNOWN_PROVIDERS.associateWith { 0 }
        rollOverIfNewDay(p)
        return KNOWN_PROVIDERS.associateWith { name -> p.getInt(keyFor(name), 0) }
    }

    @Synchronized
    fun resetToday() {
        val p = prefs ?: return
        val editor = p.edit().putString(KEY_DATE, todayStamp())
        for (name in KNOWN_PROVIDERS) editor.putInt(keyFor(name), 0)
        editor.apply()
    }

    private fun rollOverIfNewDay(p: SharedPreferences) {
        val today = todayStamp()
        if (p.getString(KEY_DATE, "") != today) {
            val editor = p.edit().putString(KEY_DATE, today)
            for (name in KNOWN_PROVIDERS) editor.putInt(keyFor(name), 0)
            editor.apply()
        }
    }

    private fun todayStamp(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun keyFor(providerName: String): String =
        "count_" + providerName.replace(Regex("[^A-Za-z0-9]+"), "_")
}
