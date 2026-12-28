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

    /** Home Assistant long-lived access token, created by the user. */
    var haToken: String
        get() = prefs?.getString(KEY_HA_TOKEN, "").orEmpty().trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_TOKEN, value.trim())?.apply()
        }

    /** Optional explicit vacuum entity id, e.g. vacuum.roborock_qrevo. */
    var haVacuumEntity: String
        get() = prefs?.getString(KEY_HA_VACUUM_ENTITY, "").orEmpty().trim()
        set(value) {
            prefs?.edit()?.putString(KEY_HA_VACUUM_ENTITY, value.trim())?.apply()
        }

    val homeAssistantConfigured: Boolean
        get() = haBaseUrl.isNotBlank() && haToken.isNotBlank()
}
