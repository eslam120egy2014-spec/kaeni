package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings for the assistant extras (notifications reading + smart
 * home), kept in their own private prefs file on purpose: these are
 * independent of the brain/voice settings and must never fight them.
 * Everything here stays on the phone; the Home Assistant token is
 * only ever sent to the Home Assistant address the user typed.
 *
 * Data-safety notes (0.12.2 review):
 *  - The HA token follows the [SecurePrefs] contract: an
 *    undecryptable stored token reads as "" but is never overwritten
 *    by a blank write; encryption failure throws instead of storing
 *    plaintext; token writes are confirmed with commit().
 *  - Latitude/longitude are range- and finiteness-checked on both
 *    read and write; invalid writes are ignored, keeping the old
 *    valid location. [setLocation] / [setHomeAssistant] write their
 *    fields as one editor batch so a city can never pair with
 *    another city's coordinates (UI should prefer these over the
 *    per-keystroke individual setters).
 *  - [claimMorningGreeting] is the atomic once-per-day claim:
 *    check-and-write under one lock, confirmed with commit().
 *  - All reads are type-safe: a stored value of the wrong type
 *    falls back to the default instead of crashing.
 */
object AssistantPrefs {

    private const val PREFS_NAME = "kaeni_assistant_extras"
    private const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
    private const val KEY_HA_BASE_URL = "ha_base_url"
    private const val KEY_HA_TOKEN = "ha_token"
    private const val KEY_HA_VACUUM_ENTITY = "ha_vacuum_entity"
    private const val KEY_MORNING_GREETING_ENABLED = "morning_greeting_enabled"
    private const val KEY_MORNING_START_MINUTE = "morning_start_minute"
    private const val KEY_MORNING_END_MINUTE = "morning_end_minute"
    private const val KEY_MORNING_MIN_SLEEP_MINUTES = "morning_min_sleep_minutes"
    private const val KEY_LAST_MORNING_GREETING_DATE = "last_morning_greeting_date"
    private const val KEY_HABIT_LEARNING_ENABLED = "habit_learning_enabled"
    private const val KEY_OFFLINE_BRAIN_ENABLED = "offline_brain_enabled"
    private const val KEY_CITY_NAME = "city_name"
    private const val KEY_LATITUDE = "latitude"
    private const val KEY_LONGITUDE = "longitude"
    private const val KEY_AUTO_SEND_WHATSAPP = "auto_send_whatsapp"
    private const val KEY_OFFLINE_STT_PREFERRED = "offline_stt_preferred"
    private const val KEY_OFFLINE_BRAIN_CHOICE = "offline_brain_choice"
    private const val KEY_DOWNLOADED_RECONCILED = "downloaded_models_reconciled_0124"

    private const val DEFAULT_LATITUDE = 30.0131
    private const val DEFAULT_LONGITUDE = 31.2089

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

    // ---- Type-safe reads (wrong stored type -> default) ----

    private fun safeBoolean(key: String, default: Boolean): Boolean =
        (prefs?.all?.get(key) as? Boolean) ?: default

    private fun safeString(key: String, default: String): String =
        (prefs?.all?.get(key) as? String) ?: default

    private fun safeInt(key: String, default: Int): Int =
        (prefs?.all?.get(key) as? Number)?.toInt() ?: default

    private fun safeDouble(key: String, default: Double): Double =
        (prefs?.all?.get(key) as? Number)?.toDouble() ?: default

    /** Reading notifications aloud. Off until the user turns it on. */
    var notificationsEnabled: Boolean
        get() = safeBoolean(KEY_NOTIFICATIONS_ENABLED, false)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_NOTIFICATIONS_ENABLED, value)?.apply()
        }

    /** e.g. http://192.168.1.10:8123 — empty means no Home Assistant. */
    var haBaseUrl: String
        get() = safeString(KEY_HA_BASE_URL, "").trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_BASE_URL, value.trim())?.apply()
        }

    /**
     * Home Assistant long-lived access token (encrypted in Keystore).
     *
     * Reads "" when absent OR undecryptable; a blank write never
     * overwrites an undecryptable stored token (only an explicit new
     * non-blank token replaces it). Writes are commit()-confirmed.
     *
     * @throws IllegalStateException if encryption is unavailable —
     * the token is never stored as plaintext and the old value stays.
     */
    var haToken: String
        get() = prefs?.let { SecurePrefs.getSecret(it, KEY_HA_TOKEN) }.orEmpty().trim()
        set(value) {
            val store = prefs ?: return
            val trimmed = value.trim()
            if (trimmed.isBlank() && SecurePrefs.isUndecryptable(store, KEY_HA_TOKEN)) {
                return
            }
            val editor = SecurePrefs.putSecret(store.edit(), KEY_HA_TOKEN, trimmed)
            if (!editor.commit()) {
                throw IllegalStateException(
                    "Could not confirm saving the Home Assistant token securely"
                )
            }
        }

    /** Optional explicit vacuum entity id, e.g. vacuum.roborock_qrevo. */
    var haVacuumEntity: String
        get() = safeString(KEY_HA_VACUUM_ENTITY, "").trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_VACUUM_ENTITY, value.trim())?.apply()
        }

    val homeAssistantConfigured: Boolean
        get() = haBaseUrl.isNotBlank() && haToken.isNotBlank()

    /**
     * Writes the Home Assistant fields as one confirmed batch, so
     * the URL/token/entity can never be left half-updated relative
     * to each other. Same token rules as [haToken].
     *
     * @throws IllegalStateException on encryption/disk failure;
     * nothing is applied in that case.
     */
    @Synchronized
    fun setHomeAssistant(baseUrl: String, token: String, vacuumEntity: String) {
        val store = prefs ?: return
        val editor = store.edit()
            .putString(KEY_HA_BASE_URL, baseUrl.trim())
            .putString(KEY_HA_VACUUM_ENTITY, vacuumEntity.trim())
        val trimmedToken = token.trim()
        if (trimmedToken.isNotBlank() ||
            !SecurePrefs.isUndecryptable(store, KEY_HA_TOKEN)
        ) {
            SecurePrefs.putSecret(editor, KEY_HA_TOKEN, trimmedToken)
        }
        if (!editor.commit()) {
            throw IllegalStateException(
                "Could not confirm saving Home Assistant settings securely"
            )
        }
    }

    // ---- Morning greeting + habits + offline brain ----
    // These are deliberately separate from the main brain/voice
    // settings: turning any of them off must never disturb wake word,
    // voice, memory, WhatsApp, notifications or the request counter.

    /** Speak once when he first picks the phone up in the morning. */
    var morningGreetingEnabled: Boolean
        get() = safeBoolean(KEY_MORNING_GREETING_ENABLED, true)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_MORNING_GREETING_ENABLED, value)?.apply()
        }

    /** Minutes after midnight; default window 05:00–11:00. */
    var morningStartMinute: Int
        get() = safeInt(KEY_MORNING_START_MINUTE, 5 * 60)
            .coerceIn(0, 23 * 60 + 59)
        set(value) {
            prefs?.edit()?.putInt(
                KEY_MORNING_START_MINUTE, value.coerceIn(0, 23 * 60 + 59)
            )?.apply()
        }

    var morningEndMinute: Int
        get() = safeInt(KEY_MORNING_END_MINUTE, 11 * 60)
            .coerceIn(0, 23 * 60 + 59)
        set(value) {
            prefs?.edit()?.putInt(
                KEY_MORNING_END_MINUTE, value.coerceIn(0, 23 * 60 + 59)
            )?.apply()
        }

    /**
     * How long the screen must have been off before an unlock counts
     * as "he just woke up" rather than "he checked the phone again".
     * Default four hours.
     */
    var morningMinSleepMinutes: Int
        get() = safeInt(KEY_MORNING_MIN_SLEEP_MINUTES, 240)
            .coerceIn(30, 12 * 60)
        set(value) {
            prefs?.edit()?.putInt(
                KEY_MORNING_MIN_SLEEP_MINUTES, value.coerceIn(30, 12 * 60)
            )?.apply()
        }

    /** yyyy-MM-dd of the last spoken morning greeting (once per day). */
    var lastMorningGreetingDate: String
        get() = safeString(KEY_LAST_MORNING_GREETING_DATE, "")
        set(value) {
            // Critical once-per-day marker: confirm on disk so a
            // process death cannot repeat (or lose) the greeting.
            synchronized(this) {
                prefs?.edit()
                    ?.putString(KEY_LAST_MORNING_GREETING_DATE, value)
                    ?.commit()
            }
        }

    /**
     * Atomically claims today's morning greeting: returns true only
     * for the first caller for [date] (yyyy-MM-dd), with the claim
     * confirmed on disk before returning. Callers should speak only
     * when this returns true, instead of check-then-set on
     * [lastMorningGreetingDate].
     */
    @Synchronized
    fun claimMorningGreeting(date: String): Boolean {
        val store = prefs ?: return false
        if (safeString(KEY_LAST_MORNING_GREETING_DATE, "") == date) return false
        return store.edit()
            .putString(KEY_LAST_MORNING_GREETING_DATE, date)
            .commit()
    }

    /**
     * Learn wake time + repeated questions on-device only. On by
     * default because he approved it; Settings explains exactly what
     * is stored and offers one-tap erase. Turning it off stops both
     * recording and using what was learned.
     */
    var habitLearningEnabled: Boolean
        get() = safeBoolean(KEY_HABIT_LEARNING_ENABLED, true)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_HABIT_LEARNING_ENABLED, value)?.apply()
        }

    /**
     * Use the downloaded small offline brain for everyday talk.
     * Only has an effect after the model is downloaded in Settings;
     * hard questions still go to the free online keys first.
     */
    var offlineBrainEnabled: Boolean
        get() = safeBoolean(KEY_OFFLINE_BRAIN_ENABLED, true)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_OFFLINE_BRAIN_ENABLED, value)?.apply()
        }

    // ---- Weather / prayer location (default: Giza) ----

    var cityName: String
        get() = safeString(KEY_CITY_NAME, "الجيزة").ifBlank { "الجيزة" }
        set(value) {
            // A blank write is a half-typed field, not a request to
            // forget the city; keep the previous valid name.
            val trimmed = value.trim()
            if (trimmed.isNotBlank()) {
                prefs?.edit()?.putString(KEY_CITY_NAME, trimmed)?.apply()
            }
        }

    var latitude: Double
        get() = safeDouble(KEY_LATITUDE, DEFAULT_LATITUDE)
            .takeIf { it.isFinite() && it in -90.0..90.0 } ?: DEFAULT_LATITUDE
        set(value) {
            if (value.isFinite() && value in -90.0..90.0) {
                prefs?.edit()?.putFloat(KEY_LATITUDE, value.toFloat())?.apply()
            }
        }

    var longitude: Double
        get() = safeDouble(KEY_LONGITUDE, DEFAULT_LONGITUDE)
            .takeIf { it.isFinite() && it in -180.0..180.0 } ?: DEFAULT_LONGITUDE
        set(value) {
            if (value.isFinite() && value in -180.0..180.0) {
                prefs?.edit()?.putFloat(KEY_LONGITUDE, value.toFloat())?.apply()
            }
        }

    /**
     * Writes city + coordinates as one batch after validating all
     * three, so the spoken city always matches the coordinates the
     * weather/prayer data is fetched for. Returns false (writing
     * nothing) when any value is invalid.
     */
    @Synchronized
    fun setLocation(city: String, lat: Double, lon: Double): Boolean {
        val store = prefs ?: return false
        val trimmedCity = city.trim()
        if (trimmedCity.isBlank()) return false
        if (!lat.isFinite() || lat !in -90.0..90.0) return false
        if (!lon.isFinite() || lon !in -180.0..180.0) return false
        store.edit()
            .putString(KEY_CITY_NAME, trimmedCity)
            .putFloat(KEY_LATITUDE, lat.toFloat())
            .putFloat(KEY_LONGITUDE, lon.toFloat())
            .apply()
        return true
    }

    /**
     * Optional deeper control: after opening a WhatsApp chat with the
     * text ready, press Send via the accessibility service. OFF by
     * default; only works if the user also enabled Kaeni's
     * accessibility service in Android settings himself.
     */
    var autoSendWhatsApp: Boolean
        get() = safeBoolean(KEY_AUTO_SEND_WHATSAPP, false)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_AUTO_SEND_WHATSAPP, value)?.apply()
        }

    /** Prefer Midad offline hearing even when online (default: Google, Midad when offline). */
    var offlineSttPreferred: Boolean
        get() = safeBoolean(KEY_OFFLINE_STT_PREFERRED, false)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_OFFLINE_STT_PREFERRED, value)?.apply()
        }

    /** One-time 0.12.4 reconciliation of pre-auto-activation downloads. */
    var downloadedModelsReconciled: Boolean
        get() = safeBoolean(KEY_DOWNLOADED_RECONCILED, false)
        set(value) {
            prefs?.edit()?.putBoolean(KEY_DOWNLOADED_RECONCILED, value)?.commit()
        }

    /** Which offline brain answers daily talk: "small" (Qwen 0.5B) or "masry" (MasryGPT 1.5B). */
    var offlineBrainChoice: String
        get() = safeString(KEY_OFFLINE_BRAIN_CHOICE, "small")
            .takeIf { it == "small" || it == "masry" } ?: "small"
        set(value) {
            if (value == "small" || value == "masry") {
                prefs?.edit()?.putString(KEY_OFFLINE_BRAIN_CHOICE, value)?.apply()
            }
        }
}
