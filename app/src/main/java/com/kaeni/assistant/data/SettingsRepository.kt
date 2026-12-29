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
 * Exposes a reactive StateFlow so both the Foreground Service and
 * Compose UI stay in sync.
 *
 * Data-safety contract (0.12.2 review fixes):
 *  - [update] is atomic: read-transform-persist runs under one lock,
 *    so concurrent updates from UI and service cannot erase each
 *    other.
 *  - Only fields that actually changed are written — in particular
 *    secrets are never rewritten by an unrelated update, so a
 *    temporarily undecryptable API key can no longer be wiped by
 *    e.g. a brightness change. An undecryptable secret is preserved
 *    until the user explicitly enters a new non-blank value.
 *  - If encrypting a changed secret fails, [update] throws and
 *    nothing is applied: no plaintext fallback, no lost old value,
 *    in-memory state unchanged.
 *  - Model-name migration away from retired models runs ONCE (flag
 *    [KEY_MODEL_MIGRATION_DONE]); afterwards a deliberate user
 *    choice of those names sticks.
 */
class SettingsRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<KaeniSettings> = _settings.asStateFlow()

    // ---- Type-safe preference reads --------------------------------
    // A value whose stored type changed across versions must fall
    // back to the default instead of crashing singleton creation
    // with ClassCastException on every launch.

    private fun safeString(key: String, default: String): String =
        (prefs.all[key] as? String) ?: default

    private fun safeBoolean(key: String, default: Boolean): Boolean =
        (prefs.all[key] as? Boolean) ?: default

    private fun safeFloat(key: String, default: Float): Float =
        ((prefs.all[key] as? Number)?.toFloat() ?: default)
            .takeIf { it.isFinite() } ?: default

    private fun safeLong(key: String, default: Long): Long =
        (prefs.all[key] as? Number)?.toLong() ?: default

    private fun loadFromPrefs(): KaeniSettings {
        val providerName = safeString(KEY_PROVIDER, AiProvider.GEMINI.name)
        val provider = AiProvider.entries.firstOrNull { it.name == providerName }
            ?: AiProvider.GEMINI

        // One-time migration away from retired model names. After
        // the flag is set, whatever model is stored is the user's
        // choice and is respected verbatim on every later load.
        val migrateModels = !safeBoolean(KEY_MODEL_MIGRATION_DONE, false)

        val storedModel = safeString(KEY_MODEL_NAME, provider.defaultModel)
            .ifBlank { provider.defaultModel }
            .removePrefix("models/")
        // One-time v2 upgrade (0.14.3): installs still on the old
        // WEAK defaults move to the stronger default once. After
        // the flag is set, re-picking lite/free is an explicit
        // user choice and sticks forever.
        val migrateWeakDefaults =
            !safeBoolean(KEY_MODEL_MIGRATION_V2_DONE, false)
        val modelName = if (
            provider == AiProvider.GEMINI &&
            ((migrateModels && storedModel in RETIRED_GEMINI_MODELS) ||
                (migrateWeakDefaults &&
                    storedModel == OLD_WEAK_GEMINI_DEFAULT))
        ) {
            AiProvider.GEMINI.defaultModel
        } else {
            storedModel
        }
        // Microsoft Edge voice was removed completely and stays
        // removed: drop its old keys. Gemini TTS keys are LIVE
        // again (0.14.4, user's own free key) and are read below;
        // an old stored choice/model/voice/style is preserved.
        if (prefs.contains(KEY_USE_EDGE_TTS) || prefs.contains(KEY_EDGE_VOICE)) {
            prefs.edit()
                .remove(KEY_USE_EDGE_TTS).remove(KEY_EDGE_VOICE)
                .remove(KEY_TTS_DEFAULT_MIGRATED)
                .apply()
        }
        val voiceEngine = VoiceEngine.entries.firstOrNull {
            it.name == safeString(KEY_VOICE_ENGINE, VoiceEngine.DEVICE.name)
        } ?: VoiceEngine.DEVICE
        val storedGroqModel = safeString(KEY_GROQ_MODEL, KaeniSettings.DEFAULT_GROQ_MODEL)
            .ifBlank { KaeniSettings.DEFAULT_GROQ_MODEL }
        val groqModel = if (migrateModels && storedGroqModel in RETIRED_GROQ_MODELS) {
            KaeniSettings.DEFAULT_GROQ_MODEL
        } else {
            storedGroqModel
        }
        val storedOpenRouterModel =
            safeString(KEY_OPENROUTER_MODEL, KaeniSettings.DEFAULT_OPENROUTER_MODEL)
                .ifBlank { KaeniSettings.DEFAULT_OPENROUTER_MODEL }
        val openRouterModel = if (
            migrateModels && storedOpenRouterModel in RETIRED_OPENROUTER_MODELS
        ) {
            KaeniSettings.DEFAULT_OPENROUTER_MODEL
        } else {
            storedOpenRouterModel
        }
        // Same one-time rule for the persona: a stored prompt that
        // is exactly the OLD default becomes the new default; any
        // prompt the user edited himself is untouched.
        val storedPrompt = safeString(
            KEY_SYSTEM_PROMPT, KaeniSettings.DEFAULT_SYSTEM_PROMPT
        )
        val systemPrompt = when {
            storedPrompt.isBlank() -> KaeniSettings.DEFAULT_SYSTEM_PROMPT
            migrateWeakDefaults &&
                storedPrompt.trim() == OLD_DEFAULT_SYSTEM_PROMPT ->
                KaeniSettings.DEFAULT_SYSTEM_PROMPT
            else -> storedPrompt
        }
        if (migrateModels || migrateWeakDefaults) {
            // Persist migrated values + flags together, confirmed,
            // so the migration cannot silently re-run next launch.
            prefs.edit()
                .putString(KEY_MODEL_NAME, modelName)
                .putString(KEY_GROQ_MODEL, groqModel)
                .putString(KEY_OPENROUTER_MODEL, openRouterModel)
                .putString(KEY_SYSTEM_PROMPT, systemPrompt)
                .putBoolean(KEY_MODEL_MIGRATION_DONE, true)
                .putBoolean(KEY_MODEL_MIGRATION_V2_DONE, true)
                .commit()
        }
        return KaeniSettings(
            provider = provider,
            // Undecryptable secrets load as "" for the UI, but the
            // ciphertext stays in prefs: update() only writes a
            // secret when its value actually changed (see below).
            apiKey = SecurePrefs.getSecret(prefs, KEY_API_KEY),
            modelName = modelName,
            baseUrl = safeString(KEY_BASE_URL, provider.defaultBaseUrl)
                .ifBlank { provider.defaultBaseUrl },
            groqApiKey = SecurePrefs.getSecret(prefs, KEY_GROQ_API_KEY),
            groqModel = groqModel,
            openRouterApiKey = SecurePrefs.getSecret(prefs, KEY_OPENROUTER_API_KEY),
            openRouterModel = openRouterModel,
            systemPrompt = systemPrompt,
            voiceEngine = voiceEngine,
            // Gemini TTS defaults ON (it only speaks with a Gemini
            // key + network); a stored old value wins verbatim.
            useGeminiTts = safeBoolean(KEY_USE_GEMINI_TTS, true),
            geminiTtsChoiceExplicit =
                safeBoolean(KEY_GEMINI_TTS_CHOICE_EXPLICIT, false),
            geminiTtsModel = safeString(
                KEY_GEMINI_TTS_MODEL, KaeniSettings.DEFAULT_GEMINI_TTS_MODEL
            ).trim().removePrefix("models/")
                .ifBlank { KaeniSettings.DEFAULT_GEMINI_TTS_MODEL },
            geminiTtsVoice = safeString(
                KEY_GEMINI_TTS_VOICE, KaeniSettings.DEFAULT_GEMINI_TTS_VOICE
            ).trim().ifBlank { KaeniSettings.DEFAULT_GEMINI_TTS_VOICE },
            geminiTtsStyle = safeString(
                KEY_GEMINI_TTS_STYLE, KaeniSettings.DEFAULT_GEMINI_TTS_STYLE
            ),
            serviceEnabledByUser = safeBoolean(KEY_SERVICE_ENABLED_BY_USER, true),
            deskModeEnabled = safeBoolean(KEY_DESK_MODE_ENABLED, false),
            wakeWordEnabled = safeBoolean(KEY_WAKE_WORD_ENABLED, false),
            // Generic words like «اصحى» alone used to wake Kaeni from
            // ordinary conversation/TV through the recognizer fallback;
            // strip them on migration, keep only real call phrases.
            wakeWords = normalizeWakeWords(safeString(KEY_WAKE_WORDS, "يا كائني")),
            wakeSensitivity = safeFloat(KEY_WAKE_SENSITIVITY, 0.45f).coerceIn(0f, 1f),
            customWakePhraseName = safeString(KEY_CUSTOM_WAKE_PHRASE, "يا كو")
                .ifBlank { "يا كو" },
            wakeScreenOnCall = safeBoolean(KEY_WAKE_SCREEN_ON_CALL, true),
            phoneActionsEnabled = safeBoolean(KEY_PHONE_ACTIONS_ENABLED, true),
            followUpListeningEnabled = safeBoolean(KEY_FOLLOW_UP_LISTENING, true),
            circadianNightTintEnabled = safeBoolean(KEY_CIRCADIAN_NIGHT_TINT, true),
            sleepBrightness = safeFloat(KEY_SLEEP_BRIGHTNESS, 0.06f).coerceIn(0.01f, 0.5f),
            awakeBrightness = safeFloat(KEY_AWAKE_BRIGHTNESS, 0.70f).coerceIn(0.2f, 1.0f),
            speechRate = safeFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.6f, 1.6f),
            speechPitch = safeFloat(KEY_SPEECH_PITCH, 1.08f).coerceIn(0.6f, 1.6f),
            returnToSleepDelayMs = safeLong(KEY_SLEEP_DELAY_MS, 1800L)
                .coerceIn(500L, 10000L),
            showCaptions = safeBoolean(KEY_SHOW_CAPTIONS, true),
            burnInShiftEnabled = safeBoolean(KEY_BURN_IN_SHIFT, true),
            accentHex = normalizeAccentHex(safeString(KEY_ACCENT_HEX, "#F2F7FA")),
            faceStyle = FaceStyle.entries.firstOrNull {
                it.name == safeString(KEY_FACE_STYLE, FaceStyle.ROBOT.name)
            } ?: FaceStyle.ROBOT
        )
    }

    /**
     * Atomically applies [transform] and persists only the fields
     * that changed. The in-memory value is normalized exactly the
     * way it is stored, so state and disk never disagree.
     *
     * @throws IllegalStateException if a changed secret cannot be
     * encrypted or confirmed on disk; in that case nothing from
     * this update is applied and previous values stay intact.
     */
    @Synchronized
    fun update(transform: (KaeniSettings) -> KaeniSettings) {
        val old = _settings.value
        val next = normalize(transform(old))
        if (next == old) return

        val editor = prefs.edit()
        var secretChanged = false

        // Secrets first: putSecret encrypts before staging, so a
        // failure throws here with the editor still unapplied and
        // the stored ciphertext untouched.
        fun stageSecret(key: String, oldValue: String, newValue: String) {
            if (newValue == oldValue) return
            if (newValue.isBlank() &&
                SecurePrefs.isUndecryptable(prefs, key)
            ) {
                // Loaded "" was "undecryptable", not "user cleared
                // it". Preserve the ciphertext; only an explicit
                // new non-blank secret may replace it.
                return
            }
            SecurePrefs.putSecret(editor, key, newValue)
            secretChanged = true
        }
        stageSecret(KEY_API_KEY, old.apiKey, next.apiKey)
        stageSecret(KEY_GROQ_API_KEY, old.groqApiKey, next.groqApiKey)
        stageSecret(KEY_OPENROUTER_API_KEY, old.openRouterApiKey, next.openRouterApiKey)

        if (next.provider != old.provider) {
            editor.putString(KEY_PROVIDER, next.provider.name)
        }
        if (next.modelName != old.modelName) {
            editor.putString(KEY_MODEL_NAME, next.modelName)
        }
        if (next.baseUrl != old.baseUrl) editor.putString(KEY_BASE_URL, next.baseUrl)
        if (next.groqModel != old.groqModel) {
            editor.putString(KEY_GROQ_MODEL, next.groqModel)
        }
        if (next.openRouterModel != old.openRouterModel) {
            editor.putString(KEY_OPENROUTER_MODEL, next.openRouterModel)
        }
        if (next.systemPrompt != old.systemPrompt) {
            editor.putString(KEY_SYSTEM_PROMPT, next.systemPrompt)
        }
        if (next.voiceEngine != old.voiceEngine) {
            editor.putString(KEY_VOICE_ENGINE, next.voiceEngine.name)
        }
        if (next.useGeminiTts != old.useGeminiTts) {
            editor.putBoolean(KEY_USE_GEMINI_TTS, next.useGeminiTts)
        }
        if (next.geminiTtsChoiceExplicit != old.geminiTtsChoiceExplicit) {
            editor.putBoolean(
                KEY_GEMINI_TTS_CHOICE_EXPLICIT, next.geminiTtsChoiceExplicit
            )
        }
        if (next.geminiTtsModel != old.geminiTtsModel) {
            editor.putString(KEY_GEMINI_TTS_MODEL, next.geminiTtsModel)
        }
        if (next.geminiTtsVoice != old.geminiTtsVoice) {
            editor.putString(KEY_GEMINI_TTS_VOICE, next.geminiTtsVoice)
        }
        if (next.geminiTtsStyle != old.geminiTtsStyle) {
            editor.putString(KEY_GEMINI_TTS_STYLE, next.geminiTtsStyle)
        }
        if (next.serviceEnabledByUser != old.serviceEnabledByUser) {
            editor.putBoolean(KEY_SERVICE_ENABLED_BY_USER, next.serviceEnabledByUser)
        }
        if (next.deskModeEnabled != old.deskModeEnabled) {
            editor.putBoolean(KEY_DESK_MODE_ENABLED, next.deskModeEnabled)
        }
        if (next.wakeWordEnabled != old.wakeWordEnabled) {
            editor.putBoolean(KEY_WAKE_WORD_ENABLED, next.wakeWordEnabled)
        }
        if (next.wakeWords != old.wakeWords) {
            editor.putString(KEY_WAKE_WORDS, next.wakeWords)
        }
        if (next.wakeSensitivity != old.wakeSensitivity) {
            editor.putFloat(KEY_WAKE_SENSITIVITY, next.wakeSensitivity)
        }
        if (next.customWakePhraseName != old.customWakePhraseName) {
            editor.putString(KEY_CUSTOM_WAKE_PHRASE, next.customWakePhraseName)
        }
        if (next.wakeScreenOnCall != old.wakeScreenOnCall) {
            editor.putBoolean(KEY_WAKE_SCREEN_ON_CALL, next.wakeScreenOnCall)
        }
        if (next.phoneActionsEnabled != old.phoneActionsEnabled) {
            editor.putBoolean(KEY_PHONE_ACTIONS_ENABLED, next.phoneActionsEnabled)
        }
        if (next.followUpListeningEnabled != old.followUpListeningEnabled) {
            editor.putBoolean(KEY_FOLLOW_UP_LISTENING, next.followUpListeningEnabled)
        }
        if (next.circadianNightTintEnabled != old.circadianNightTintEnabled) {
            editor.putBoolean(KEY_CIRCADIAN_NIGHT_TINT, next.circadianNightTintEnabled)
        }
        if (next.sleepBrightness != old.sleepBrightness) {
            editor.putFloat(KEY_SLEEP_BRIGHTNESS, next.sleepBrightness)
        }
        if (next.awakeBrightness != old.awakeBrightness) {
            editor.putFloat(KEY_AWAKE_BRIGHTNESS, next.awakeBrightness)
        }
        if (next.speechRate != old.speechRate) {
            editor.putFloat(KEY_SPEECH_RATE, next.speechRate)
        }
        if (next.speechPitch != old.speechPitch) {
            editor.putFloat(KEY_SPEECH_PITCH, next.speechPitch)
        }
        if (next.returnToSleepDelayMs != old.returnToSleepDelayMs) {
            editor.putLong(KEY_SLEEP_DELAY_MS, next.returnToSleepDelayMs)
        }
        if (next.showCaptions != old.showCaptions) {
            editor.putBoolean(KEY_SHOW_CAPTIONS, next.showCaptions)
        }
        if (next.burnInShiftEnabled != old.burnInShiftEnabled) {
            editor.putBoolean(KEY_BURN_IN_SHIFT, next.burnInShiftEnabled)
        }
        if (next.accentHex != old.accentHex) {
            editor.putString(KEY_ACCENT_HEX, next.accentHex)
        }
        if (next.faceStyle != old.faceStyle) {
            editor.putString(KEY_FACE_STYLE, next.faceStyle.name)
        }

        if (secretChanged) {
            // Secrets are critical: confirm the disk write before
            // claiming the new state in memory.
            if (!editor.commit()) {
                throw IllegalStateException(
                    "Could not confirm saving settings securely; previous values kept"
                )
            }
        } else {
            editor.apply()
        }
        _settings.value = next
    }

    /** Same normalization loadFromPrefs applies, so memory == disk. */
    private fun normalize(s: KaeniSettings): KaeniSettings = s.copy(
        apiKey = s.apiKey.trim(),
        modelName = s.modelName.trim().removePrefix("models/")
            .ifBlank { s.provider.defaultModel },
        baseUrl = s.baseUrl.trim().ifBlank { s.provider.defaultBaseUrl },
        groqApiKey = s.groqApiKey.trim(),
        groqModel = s.groqModel.trim().ifBlank { KaeniSettings.DEFAULT_GROQ_MODEL },
        openRouterApiKey = s.openRouterApiKey.trim(),
        openRouterModel = s.openRouterModel.trim()
            .ifBlank { KaeniSettings.DEFAULT_OPENROUTER_MODEL },
        systemPrompt = s.systemPrompt.trim()
            .ifBlank { KaeniSettings.DEFAULT_SYSTEM_PROMPT },
        geminiTtsModel = s.geminiTtsModel.trim().removePrefix("models/")
            .ifBlank { KaeniSettings.DEFAULT_GEMINI_TTS_MODEL },
        geminiTtsVoice = s.geminiTtsVoice.trim()
            .ifBlank { KaeniSettings.DEFAULT_GEMINI_TTS_VOICE },
        wakeWords = normalizeWakeWords(s.wakeWords),
        wakeSensitivity = finiteOr(s.wakeSensitivity, 0.45f).coerceIn(0f, 1f),
        customWakePhraseName = s.customWakePhraseName.trim().ifBlank { "يا كو" },
        sleepBrightness = finiteOr(s.sleepBrightness, 0.06f).coerceIn(0.01f, 0.5f),
        awakeBrightness = finiteOr(s.awakeBrightness, 0.70f).coerceIn(0.2f, 1.0f),
        speechRate = finiteOr(s.speechRate, 1.0f).coerceIn(0.6f, 1.6f),
        speechPitch = finiteOr(s.speechPitch, 1.08f).coerceIn(0.6f, 1.6f),
        returnToSleepDelayMs = s.returnToSleepDelayMs.coerceIn(500L, 10000L),
        accentHex = normalizeAccentHex(s.accentHex)
    )

    private fun finiteOr(value: Float, default: Float): Float =
        if (value.isFinite()) value else default

    private fun normalizeWakeWords(raw: String): String = raw
        .split(",", "،")
        .map { it.trim() }
        .filter { it.isNotBlank() && it !in GENERIC_WAKE_WORDS }
        .joinToString(",")
        .ifBlank { "يا كائني" }

    private fun normalizeAccentHex(raw: String): String {
        val trimmed = raw.trim()
        return if (Regex("^#[0-9A-Fa-f]{6}$").matches(trimmed)) {
            trimmed.uppercase()
        } else {
            "#F2F7FA"
        }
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
        private const val KEY_MODEL_MIGRATION_DONE = "model_migration_v1_done"
        private const val KEY_MODEL_MIGRATION_V2_DONE =
            "model_migration_v2_weak_defaults_done"
        // The pre-0.14.3 default brain: weakest tier on the key.
        private const val OLD_WEAK_GEMINI_DEFAULT = "gemini-3.5-flash-lite"
        // Exact pre-0.14.3 default persona, for the one-time swap.
        private const val OLD_DEFAULT_SYSTEM_PROMPT =
            "أنت \"كائني\"، مساعد صوتي ذكي ولطيف على شكل روبوت صغير عايش على مكتب المستخدم. " +
                "اتكلم دايماً بالعامية المصرية الطبيعية الودودة والذكية (لهجة قاهرية يومية طبيعية). " +
                "ردودك قصيرة جداً وواضحة ومناسبة للنطق الصوتي: جملة أو اتنين بالكتير، إلا لو المستخدم طلب تفاصيل صراحة. " +
                "ممنوع تستخدم علامات تنسيق زي النجوم أو الهاشتاج أو الإيموجي أو القوائم النقطية لأن ردك بيتقرأ بصوت مسموع."
        // Gemini TTS keys (live since 0.14.4; same names as the
        // pre-removal install so an old choice survives upgrade).
        private const val KEY_USE_GEMINI_TTS = "use_gemini_tts"
        private const val KEY_GEMINI_TTS_CHOICE_EXPLICIT =
            "gemini_tts_choice_explicit"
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
        private val RETIRED_GEMINI_MODELS = setOf(
            "gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash"
        )
        private val RETIRED_GROQ_MODELS = setOf(
            "llama-3.3-70b-versatile", "llama-3.1-8b-instant"
        )
        private val RETIRED_OPENROUTER_MODELS = setOf(
            "meta-llama/llama-3.3-70b-instruct:free"
        )

        @Volatile
        private var INSTANCE: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SettingsRepository(context).also { INSTANCE = it }
            }
        }
    }
}
