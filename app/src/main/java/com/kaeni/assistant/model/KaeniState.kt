package com.kaeni.assistant.model

/**
 * High-level visual and behavioral state of the Kaeni robot assistant.
 */
enum class RobotState {
    SLEEPING,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR
}

enum class AiProvider(val displayName: String, val defaultModel: String, val defaultBaseUrl: String) {
    GEMINI(
        displayName = "Google Gemini",
        defaultModel = "gemini-3.5-flash-lite",
        defaultBaseUrl = "https://generativelanguage.googleapis.com"
    ),
    OPENAI_COMPATIBLE(
        displayName = "OpenAI / متوافق",
        defaultModel = "gpt-4o-mini",
        defaultBaseUrl = "https://api.openai.com/v1"
    )
}

data class GeminiVoiceOption(
    val id: String,
    val label: String
)

val GeminiVoicePresets = listOf(
    GeminiVoiceOption("Achird", "ودود"),
    GeminiVoiceOption("Puck", "حيوي"),
    GeminiVoiceOption("Sulafat", "دافي"),
    GeminiVoiceOption("Charon", "هادي ورزين"),
    GeminiVoiceOption("Zephyr", "مشرق"),
    GeminiVoiceOption("Leda", "خفيف")
)

data class KaeniSettings(
    val provider: AiProvider = AiProvider.GEMINI,
    val apiKey: String = "",
    val modelName: String = AiProvider.GEMINI.defaultModel,
    val baseUrl: String = AiProvider.GEMINI.defaultBaseUrl,
    // Free fallback brains: if the primary provider hits its limit (429) or
    // errors, AiClient automatically tries these in the same request.
    val groqApiKey: String = "",
    val groqModel: String = DEFAULT_GROQ_MODEL,
    val openRouterApiKey: String = "",
    val openRouterModel: String = DEFAULT_OPENROUTER_MODEL,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    // Device TextToSpeech is the default (free, no quota). Gemini TTS is
    // opt-in only because every reply burns the Google key's free limit.
    val useGeminiTts: Boolean = false,
    val geminiTtsModel: String = DEFAULT_TTS_MODEL,
    val geminiTtsVoice: String = "Achird",
    val geminiTtsStyle: String = DEFAULT_TTS_STYLE,
    // False only when the user explicitly stopped the service (Settings
    // toggle or the notification stop button). Lets the app tell a MIUI
    // background kill apart from a deliberate stop, so it can revive the
    // service on resume / task removal without fighting the user.
    val serviceEnabledByUser: Boolean = true,
    // Desk mode ("شاشة قفل كائني"): Kaeni IS the lock screen. The face
    // activity stays in front with the screen on (dim, sleeping face), so
    // the system never really locks. If the user presses Power anyway,
    // the service brings the face back over the lock immediately.
    // This is the only reliable way to wake by voice: SpeechRecognizer
    // does not work with the screen off on most phones (the Google
    // recognition service dies / errors silently), so in desk mode the
    // screen stays on and the wake-word loop actually hears.
    val deskModeEnabled: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val wakeWords: String = "كائني,يا كائني,اصحى",
    val wakeScreenOnCall: Boolean = true,
    val phoneActionsEnabled: Boolean = true,
    val sleepBrightness: Float = 0.06f,
    val awakeBrightness: Float = 0.70f,
    val speechRate: Float = 1.0f,
    val speechPitch: Float = 1.08f,
    val returnToSleepDelayMs: Long = 1800L,
    val showCaptions: Boolean = true,
    val burnInShiftEnabled: Boolean = true,
    val accentHex: String = "#F2F7FA"
) {
    companion object {
        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
        const val DEFAULT_GROQ_MODEL = "llama-3.3-70b-versatile"
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        const val DEFAULT_OPENROUTER_MODEL = "meta-llama/llama-3.3-70b-instruct:free"

        const val DEFAULT_TTS_MODEL = "gemini-3.8-flash-lite-tts"
        const val STUDIO_TTS_MODEL = "gemini-3.8-flash-tts"
        const val DEFAULT_TTS_STYLE =
            "natural warm authentic Egyptian Arabic accent (Cairene colloquial), friendly relaxed desk companion"

        const val DEFAULT_SYSTEM_PROMPT =
            "أنت \"كائني\"، مساعد صوتي ذكي ولطيف على شكل روبوت صغير عايش على مكتب المستخدم. " +
            "اتكلم دايماً بالعامية المصرية الطبيعية الودودة والذكية (لهجة قاهرية يومية طبيعية). " +
            "ردودك قصيرة جداً وواضحة ومناسبة للنطق الصوتي: جملة أو اتنين بالكتير، إلا لو المستخدم طلب تفاصيل صراحة. " +
            "ممنوع تستخدم علامات تنسيق زي النجوم أو الهاشتاج أو الإيموجي أو القوائم النقطية لأن ردك بيتقرأ بصوت مسموع."
    }
}

data class KaeniUiState(
    val robotState: RobotState = RobotState.SLEEPING,
    val statusLabel: String = "نايم",
    val lastUserText: String = "",
    val lastReplyText: String = "",
    val partialTranscript: String = "",
    val errorMessage: String = "",
    val rmsLevel: Float = 0f,
    val isServiceRunning: Boolean = false,
    val isTtsReady: Boolean = false,
    val isWakeListening: Boolean = false,
    val hasMicPermission: Boolean = false,
    val ttsLocaleLabel: String = "",
    val activeVoiceEngineLabel: String = "صوت الجهاز"
)

data class ChatMessage(
    val role: String, // "user" or "assistant"
    val content: String
)

