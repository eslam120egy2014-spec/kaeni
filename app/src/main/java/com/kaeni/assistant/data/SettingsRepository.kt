package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import com.kaeni.assistant.model.AiProvider
import com.kaeni.assistant.model.FaceStyle
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.VoiceEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Simple persistent repository backed by private SharedPreferences.
 * Exposes a reactive StateFlow so both the Foreground Service and Compose UI stay in sync.
 */
class SettingsRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<KaeniSettings> = _settings.asStateFlow()

    private fun loadFromPrefs(): KaeniSettings {
        val providerName = prefs.getString(KEY_PROVIDER, AiProvider.GEMINI.name)
        val provider = AiProvider.entries.firstOrNull { it.name == providerName } ?: AiProvider.GEMINI
        val storedModel = prefs.getString(KEY_MODEL_NAME, provider.defaultModel).orEmpty()
            .ifBlank { provider.defaultModel }
            .removePrefix("models/")
        val modelName = if (
            provider == AiProvider.GEMINI &&
            (storedModel == "gemini-2.5-flash" || storedModel == "gemini-2.0-flash" || storedModel == "gemini-1.5-flash")
        ) {
            AiProvider.GEMINI.defaultModel
        } else {
            storedModel
        }
        // Microsoft Edge / Gemini cloud voices were removed completely.
        // Drop their old preference keys so nothing stale lingers.
        if (prefs.contains(KEY_USE_EDGE_TTS) || prefs.contains(KEY_USE_GEMINI_TTS)) {
            prefs.edit()
                .remove(KEY_USE_EDGE_TTS).remove(KEY_EDGE_VOICE)
                .remove(KEY_USE_GEMINI_TTS).remove(KEY_GEMINI_TTS_MODEL)
                .remove(KEY_GEMINI_TTS_VOICE).remove(KEY_GEMINI_TTS_STYLE)
                .remove(KEY_TTS_DEFAULT_MIGRATED)
                .apply()
        }
        val voiceEngine = VoiceEngine.entries.firstOrNull {
            it.name == prefs.getString(KEY_VOICE_ENGINE, VoiceEngine.DEVICE.name)
        } ?: VoiceEngine.DEVICE
        val storedGroqModel = prefs.getString(KEY_GROQ_MODEL, KaeniSettings.DEFAULT_GROQ_MODEL)
            .orEmpty().ifBlank { KaeniSettings.DEFAULT_GROQ_MODEL }
        val groqModel = if (storedGroqModel == "llama-3.3-70b-versatile" ||
            storedGroqModel == "llama-3.1-8b-instant"
        ) {
            KaeniSettings.DEFAULT_GROQ_MODEL
        } else {
            storedGroqModel
        }
        val storedOpenRouterModel = prefs.getString(KEY_OPENROUTER_MODEL, KaeniSettings.DEFAULT_OPENROUTER_MODEL)
            .orEmpty().ifBlank { KaeniSettings.DEFAULT_OPENROUTER_MODEL }
        val openRouterModel = if (storedOpenRouterModel == "meta-llama/llama-3.3-70b-instruct:free") {
            KaeniSettings.DEFAULT_OPENROUTER_MODEL
        } else {
            storedOpenRouterModel
        }
        return KaeniSettings(
            provider = provider,
            apiKey = SecurePrefs.getSecret(prefs, KEY_API_KEY),
            modelName = modelName,
            baseUrl = prefs.getString(KEY_BASE_URL, provider.defaultBaseUrl).orEmpty()
                .ifBlank { provider.defaultBaseUrl },
            groqApiKey = SecurePrefs.getSecret(prefs, KEY_GROQ_API_KEY),
            groqModel = groqModel,
            openRouterApiKey = SecurePrefs.getSecret(prefs, KEY_OPENROUTER_API_KEY),
            openRouterModel = openRouterModel,
            systemPrompt = prefs.getString(KEY_SYSTEM_PROMPT, KaeniSettings.DEFAULT_SYSTEM_PROMPT)
                .orEmpty()
                .ifBlank { KaeniSettings.DEFAULT_SYSTEM_PROMPT },
            voiceEngine = voiceEngine,
            serviceEnabledByUser = prefs.getBoolean(KEY_SERVICE_ENABLED_BY_USER, true),
            deskModeEnabled = prefs.getBoolean(KEY_DESK_MODE_ENABLED, false),
            wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false),
            // Generic words like «اصحى» alone used to wake Kaeni from
            // ordinary conversation/TV through the recognizer fallback;
            // strip them on migration, keep only real call phrases.
            wakeWords = prefs.getString(KEY_WAKE_WORDS, "يا كائني").orEmpty()
                .split(",", "،")
                .map { it.trim() }
                .filter { it.isNotBlank() && it !in GENERIC_WAKE_WORDS }
                .joinToString(",")
                .ifBlank { "يا كائني" },
            wakeSensitivity = prefs.getFloat(KEY_WAKE_SENSITIVITY, 0.55f).coerceIn(0f, 1f),
            customWakePhraseName = prefs.getString(KEY_CUSTOM_WAKE_PHRASE, "يا كو").orEmpty()
                .ifBlank { "يا كو" },
            wakeScreenOnCall = prefs.getBoolean(KEY_WAKE_SCREEN_ON_CALL, true),
            phoneActionsEnabled = prefs.getBoolean(KEY_PHONE_ACTIONS_ENABLED, true),
            followUpListeningEnabled = prefs.getBoolean(KEY_FOLLOW_UP_LISTENING, true),
            circadianNightTintEnabled = prefs.getBoolean(KEY_CIRCADIAN_NIGHT_TINT, true),
            sleepBrightness = prefs.getFloat(KEY_SLEEP_BRIGHTNESS, 0.06f).coerceIn(0.01f, 0.5f),
            awakeBrightness = prefs.getFloat(KEY_AWAKE_BRIGHTNESS, 0.70f).coerceIn(0.2f, 1.0f),
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.6f, 1.6f),
            speechPitch = prefs.getFloat(KEY_SPEECH_PITCH, 1.08f).coerceIn(0.6f, 1.6f),
            returnToSleepDelayMs = prefs.getLong(KEY_SLEEP_DELAY_MS, 1800L).coerceIn(500L, 10000L),
            showCaptions = prefs.getBoolean(KEY_SHOW_CAPTIONS, true),
            burnInShiftEnabled = prefs.getBoolean(KEY_BURN_IN_SHIFT, true),
            accentHex = prefs.getString(KEY_ACCENT_HEX, "#F2F7FA").orEmpty().ifBlank { "#F2F7FA" },
            faceStyle = FaceStyle.entries.firstOrNull {
                it.name == prefs.getString(KEY_FACE_STYLE, FaceStyle.ROBOT.name)
            } ?: FaceStyle.ROBOT
        )
    }

    fun update(transform: (KaeniSettings) -> KaeniSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        val editor = prefs.edit()
            .putString(KEY_PROVIDER, next.provider.name)
            .putString(KEY_MODEL_NAME, next.modelName.trim())
            .putString(KEY_BASE_URL, next.baseUrl.trim())
            .putString(KEY_GROQ_MODEL, next.groqModel.trim())
            .putString(KEY_OPENROUTER_MODEL, next.openRouterModel.trim())
            .putString(KEY_SYSTEM_PROMPT, next.systemPrompt.trim())
            .putString(KEY_VOICE_ENGINE, next.voiceEngine.name)
            .putBoolean(KEY_SERVICE_ENABLED_BY_USER, next.serviceEnabledByUser)
            .putBoolean(KEY_DESK_MODE_ENABLED, next.deskModeEnabled)
            .putBoolean(KEY_WAKE_WORD_ENABLED, next.wakeWordEnabled)
            .putString(KEY_WAKE_WORDS, next.wakeWords.trim())
            .putFloat(KEY_WAKE_SENSITIVITY, next.wakeSensitivity.coerceIn(0f, 1f))
            .putString(KEY_CUSTOM_WAKE_PHRASE, next.customWakePhraseName.trim().ifBlank { "يا كو" })
            .putBoolean(KEY_WAKE_SCREEN_ON_CALL, next.wakeScreenOnCall)
            .putBoolean(KEY_PHONE_ACTIONS_ENABLED, next.phoneActionsEnabled)
            .putBoolean(KEY_FOLLOW_UP_LISTENING, next.followUpListeningEnabled)
            .putBoolean(KEY_CIRCADIAN_NIGHT_TINT, next.circadianNightTintEnabled)
            .putFloat(KEY_SLEEP_BRIGHTNESS, next.sleepBrightness)
            .putFloat(KEY_AWAKE_BRIGHTNESS, next.awakeBrightness)
            .putFloat(KEY_SPEECH_RATE, next.speechRate)
            .putFloat(KEY_SPEECH_PITCH, next.speechPitch)
            .putLong(KEY_SLEEP_DELAY_MS, next.returnToSleepDelayMs)
            .putBoolean(KEY_SHOW_CAPTIONS, next.showCaptions)
            .putBoolean(KEY_BURN_IN_SHIFT, next.burnInShiftEnabled)
            .putString(KEY_ACCENT_HEX, next.accentHex)
            .putString(KEY_FACE_STYLE, next.faceStyle.name)
        SecurePrefs.putSecret(editor, KEY_API_KEY, next.apiKey)
        SecurePrefs.putSecret(editor, KEY_GROQ_API_KEY, next.groqApiKey)
        SecurePrefs.putSecret(editor, KEY_OPENROUTER_API_KEY, next.openRouterApiKey)
        editor.apply()
    }

    companion object {
        private const val PREFS_NAME = "kaeni_settings_prefs"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_GROQ_MODEL = "groq_model"
        private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"
        private const val KEY_OPENROUTER_MODEL = "openrouter_model"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_VOICE_ENGINE = "voice_engine"
        // Removed cloud-voice keys, kept only so the migration above can
        // delete them from old installs.
        private const val KEY_USE_GEMINI_TTS = "use_gemini_tts"
        private const val KEY_USE_EDGE_TTS = "use_edge_tts"
        private const val KEY_EDGE_VOICE = "edge_voice"
        private const val KEY_TTS_DEFAULT_MIGRATED = "tts_default_migrated_v1"
        private const val KEY_GEMINI_TTS_MODEL = "gemini_tts_model"
        private const val KEY_GEMINI_TTS_VOICE = "gemini_tts_voice"
        private const val KEY_GEMINI_TTS_STYLE = "gemini_tts_style"
        private const val KEY_SERVICE_ENABLED_BY_USER = "service_enabled_by_user"
        private const val KEY_DESK_MODE_ENABLED = "desk_mode_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_WORDS = "wake_words"
        private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
        private const val KEY_CUSTOM_WAKE_PHRASE = "custom_wake_phrase_name"
        private const val KEY_WAKE_SCREEN_ON_CALL = "wake_screen_on_call"
        private const val KEY_PHONE_ACTIONS_ENABLED = "phone_actions_enabled"
        private const val KEY_FOLLOW_UP_LISTENING = "follow_up_listening_enabled"
        private const val KEY_CIRCADIAN_NIGHT_TINT = "circadian_night_tint_enabled"
        private const val KEY_SLEEP_BRIGHTNESS = "sleep_brightness"
        private const val KEY_AWAKE_BRIGHTNESS = "awake_brightness"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_SPEECH_PITCH = "speech_pitch"
        private const val KEY_SLEEP_DELAY_MS = "return_to_sleep_delay_ms"
        private const val KEY_SHOW_CAPTIONS = "show_captions"
        private const val KEY_BURN_IN_SHIFT = "burn_in_shift_enabled"
        private const val KEY_ACCENT_HEX = "accent_hex"
        private const val KEY_FACE_STYLE = "face_style"
        private val GENERIC_WAKE_WORDS = setOf("اصحى", "اصحي", "كائني", "كايني")

        @Volatile
        private var INSTANCE: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SettingsRepository(context).also { INSTANCE = it }
            }
        }
    }
}
