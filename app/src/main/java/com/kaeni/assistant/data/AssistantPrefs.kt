package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings for the assistant extras (notifications reading + smart
 * home), kept in their own private prefs file on purpose: these are
 * independent of the brain/voice settings and must never fight them.
 * Everything here stays on the phone; the Home Assistant token is
 * only ever sent to the Home Assistant address the user typed.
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

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    /** Reading notifications aloud. Off until the user turns it on. */
    var notificationsEnabled: Boolean
        get() = prefs?.getBoolean(KEY_NOTIFICATIONS_ENABLED, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_NOTIFICATIONS_ENABLED, value)?.apply()
        }

    /** e.g. http://192.168.1.10:8123 — empty means no Home Assistant. */
    var haBaseUrl: String
        get() = prefs?.getString(KEY_HA_BASE_URL, "").orEmpty().trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_BASE_URL, value.trim())?.apply()
        }

    /** Home Assistant long-lived access token, created by the user (encrypted in Keystore). */
    var haToken: String
        get() = prefs?.let { SecurePrefs.getSecret(it, KEY_HA_TOKEN) }.orEmpty().trim()
        set(value) {
            prefs?.let { SecurePrefs.putSecret(it.edit(), KEY_HA_TOKEN, value).apply() }
        }

    /** Optional explicit vacuum entity id, e.g. vacuum.roborock_qrevo. */
    var haVacuumEntity: String
        get() = prefs?.getString(KEY_HA_VACUUM_ENTITY, "").orEmpty().trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_VACUUM_ENTITY, value.trim())?.apply()
        }

    val homeAssistantConfigured: Boolean
        get() = haBaseUrl.isNotBlank() && haToken.isNotBlank()

    // ---- Morning greeting + habits + offline brain ----
    // These are deliberately separate from the main brain/voice
    // settings: turning any of them off must never disturb wake word,
    // voice, memory, WhatsApp, notifications or the request counter.

    /** Speak once when he first picks the phone up in the morning. */
    var morningGreetingEnabled: Boolean
        get() = prefs?.getBoolean(KEY_MORNING_GREETING_ENABLED, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_MORNING_GREETING_ENABLED, value)?.apply()
        }

    /** Minutes after midnight; default window 05:00–11:00. */
    var morningStartMinute: Int
        get() = (prefs?.getInt(KEY_MORNING_START_MINUTE, 5 * 60) ?: (5 * 60))
            .coerceIn(0, 23 * 60 + 59)
        set(value) {
            prefs?.edit()?.putInt(
                KEY_MORNING_START_MINUTE, value.coerceIn(0, 23 * 60 + 59)
            )?.apply()
        }

    var morningEndMinute: Int
        get() = (prefs?.getInt(KEY_MORNING_END_MINUTE, 11 * 60) ?: (11 * 60))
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
        get() = (prefs?.getInt(KEY_MORNING_MIN_SLEEP_MINUTES, 240) ?: 240)
            .coerceIn(30, 12 * 60)
        set(value) {
            prefs?.edit()?.putInt(
                KEY_MORNING_MIN_SLEEP_MINUTES, value.coerceIn(30, 12 * 60)
            )?.apply()
        }

    /** yyyy-MM-dd of the last spoken morning greeting (once per day). */
    var lastMorningGreetingDate: String
        get() = prefs?.getString(KEY_LAST_MORNING_GREETING_DATE, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_LAST_MORNING_GREETING_DATE, value)?.apply()
        }

    /**
     * Learn wake time + repeated questions on-device only. On by
     * default because he approved it; Settings explains exactly what
     * is stored and offers one-tap erase. Turning it off stops both
     * recording and using what was learned.
     */
    var habitLearningEnabled: Boolean
        get() = prefs?.getBoolean(KEY_HABIT_LEARNING_ENABLED, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_HABIT_LEARNING_ENABLED, value)?.apply()
        }

    /**
     * Use the downloaded small offline brain for everyday talk.
     * Only has an effect after the model is downloaded in Settings;
     * hard questions still go to the free online keys first.
     */
    var offlineBrainEnabled: Boolean
        get() = prefs?.getBoolean(KEY_OFFLINE_BRAIN_ENABLED, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_OFFLINE_BRAIN_ENABLED, value)?.apply()
        }

    // ---- Weather / prayer location (default: Giza) ----
    var cityName: String
        get() = prefs?.getString(KEY_CITY_NAME, "الجيزة").orEmpty().ifBlank { "الجيزة" }
        set(value) { prefs?.edit()?.putString(KEY_CITY_NAME, value.trim())?.apply() }

    var latitude: Double
        get() = prefs?.getFloat(KEY_LATITUDE, 30.0131f)?.toDouble() ?: 30.0131
        set(value) { prefs?.edit()?.putFloat(KEY_LATITUDE, value.toFloat())?.apply() }

    var longitude: Double
        get() = prefs?.getFloat(KEY_LONGITUDE, 31.2089f)?.toDouble() ?: 31.2089
        set(value) { prefs?.edit()?.putFloat(KEY_LONGITUDE, value.toFloat())?.apply() }

    /**
     * Optional deeper control: after opening a WhatsApp chat with the
     * text ready, press Send via the accessibility service. OFF by
     * default; only works if the user also enabled Kaeni's
     * accessibility service in Android settings himself.
     */
    var autoSendWhatsApp: Boolean
        get() = prefs?.getBoolean(KEY_AUTO_SEND_WHATSAPP, false) ?: false
        set(value) { prefs?.edit()?.putBoolean(KEY_AUTO_SEND_WHATSAPP, value)?.apply() }

    /** Prefer Midad offline hearing even when online (default: Google, Midad when offline). */
    var offlineSttPreferred: Boolean
        get() = prefs?.getBoolean(KEY_OFFLINE_STT_PREFERRED, false) ?: false
        set(value) { prefs?.edit()?.putBoolean(KEY_OFFLINE_STT_PREFERRED, value)?.apply() }

    /** Which offline brain answers daily talk: "small" (Qwen 0.5B) or "masry" (MasryGPT 1.5B). */
    var offlineBrainChoice: String
        get() = prefs?.getString(KEY_OFFLINE_BRAIN_CHOICE, "small") ?: "small"
        set(value) { prefs?.edit()?.putString(KEY_OFFLINE_BRAIN_CHOICE, value)?.apply() }
}
