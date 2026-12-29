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

/**
 * Emotional expression overlay drawn on Kaeni's eyes.
 * Driven autonomously by AI [[MOOD:...]] tags, local replies, or desk focus mode.
 */
enum class RobotMood(val tag: String) {
    NEUTRAL("neutral"),
    HAPPY("happy"),
    LAUGHING("laughing"),
    LOVE("love"),
    SURPRISED("surprised"),
    CURIOUS("curious"),
    FOCUSED("focused"),
    WINKING("winking"),
    SAD("sad"),
    SLEEPY("sleepy"),
    PROUD("proud");

    companion object {
        fun fromTag(raw: String): RobotMood? {
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.tag == clean || it.name.lowercase() == clean }
        }
    }
}

/**
 * Selectable face shapes, all drawn in code (no external images).
 * Default stays the original robot so nothing changes unasked.
 */
enum class FaceStyle(val label: String) {
    ROBOT("روبوت"),
    CAT("قطة"),
    OWL("بومة"),
    MOON("هلال"),
    MINIMAL("عيون بسيطة"),
    SUN("شمس"),
    ORB("نواة ذكية"),
    CYBER("سايبر"),
    GHOST("طيف لطيف")
}

enum class AiProvider(val displayName: String, val defaultModel: String, val defaultBaseUrl: String) {
    GEMINI(
        displayName = "Google Gemini",
        // NOT the lite model: «flash-lite» was the old default and it
        // is visibly the weakest brain on the key — with keys entered
        // Kaeni still sounded dumb because every question went to
        // the lite tier first. The flash alias tracks the current
        // full Flash model on the same free key; lite stays
        // selectable in Settings for quota emergencies.
        defaultModel = "gemini-flash-latest",
        defaultBaseUrl = "https://generativelanguage.googleapis.com"
    ),
    OPENAI_COMPATIBLE(
        displayName = "OpenAI / متوافق",
        defaultModel = "gpt-4o-mini",
        defaultBaseUrl = "https://api.openai.com/v1"
    )
}

/**
 * The voices Kaeni has (0.14.4):
 *  - [GEMINI]: Gemini TTS with the user's own free Gemini key
 *    (zero cost inside its free quota; no Microsoft voice, ever).
 *    Default effective voice when a Gemini key + network exist,
 *    unless the user explicitly picks another engine.
 *  - [OFFLINE_MALE]/[OFFLINE_FEMALE]: tiny-voca Egyptian model on
 *    the phone (downloaded once), the no-network fallback.
 *  - [DEVICE]: the phone's own TTS, last fallback.
 * Fallback is one-way per reply and never switches mid-sentence:
 * Gemini -> tiny-voca -> device, decided before audio starts.
 */
enum class VoiceEngine(val label: String) {
    GEMINI("Gemini بالمفتاح المجاني"),
    DEVICE("صوت الجهاز"),
    OFFLINE_MALE("مصري أوفلاين — راجل"),
    OFFLINE_FEMALE("مصري أوفلاين — ست")
}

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
    val voiceEngine: VoiceEngine = VoiceEngine.DEVICE,
    // Gemini TTS (0.14.4): on by default; it only actually speaks
    // when a Gemini key + network exist, else tiny-voca/device.
    // [geminiTtsChoiceExplicit] records that the user himself
    // picked an engine/toggle, so an explicit offline/device
    // choice is never overridden by the Gemini default.
    val useGeminiTts: Boolean = true,
    val geminiTtsChoiceExplicit: Boolean = false,
    val geminiTtsModel: String = DEFAULT_GEMINI_TTS_MODEL,
    val geminiTtsVoice: String = DEFAULT_GEMINI_TTS_VOICE,
    val geminiTtsStyle: String = DEFAULT_GEMINI_TTS_STYLE,
    // False only when the user explicitly stopped the service (Settings
    // toggle or the notification stop button). Lets the app tell a MIUI
    // background kill apart from a deliberate stop, so it can revive the
    // service on resume / task removal without fighting the user.
    val serviceEnabledByUser: Boolean = true,
    // Desk mode ("شاشة قفل كائني") is now only an OPTIONAL extra: the
    // face stays in front with the screen on (dim). The primary way to
    // wake Kaeni is the on-device wake-word engine (wake/WakeWordEngine)
    // listening for «يا كائني» with the phone locked normally and the
    // screen off. Google SpeechRecognizer still cannot do that part.
    val deskModeEnabled: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    // 0 = strict (fewer false wakes, may miss), 1 = forgiving.
    val wakeSensitivity: Float = 0.45f,
    val wakeWords: String = "يا كائني",
    // User-chosen wake phrase: any word he names here and enrolls with
    // his own voice. «يا كو» is only the default example; «يا كائني»
    // always stays enrolled separately.
    val customWakePhraseName: String = "يا كو",
    val wakeScreenOnCall: Boolean = true,
    val phoneActionsEnabled: Boolean = true,
    // Natural conversation: when Kaeni ends a reply with a question (؟),
    // automatically open the mic once so you don't have to call him again.
    val followUpListeningEnabled: Boolean = true,
    // Gentle warm amber shift late at night (00:00–05:30) on OLED.
    val circadianNightTintEnabled: Boolean = true,
    val sleepBrightness: Float = 0.06f,
    val awakeBrightness: Float = 0.70f,
    val speechRate: Float = 1.0f,
    val speechPitch: Float = 1.08f,
    val returnToSleepDelayMs: Long = 1800L,
    val showCaptions: Boolean = true,
    val burnInShiftEnabled: Boolean = true,
    val accentHex: String = "#F2F7FA",
    val faceStyle: FaceStyle = FaceStyle.ROBOT
) {
    companion object {
        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
        // Groq retired llama-3.3-70b-versatile from free/developer accounts on Aug 16, 2026.
        const val DEFAULT_GROQ_MODEL = "openai/gpt-oss-120b"
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        // Official OpenRouter free router: survives when individual :free slugs rotate out.
        const val DEFAULT_OPENROUTER_MODEL = "openrouter/free"

        // Current Gemini TTS models (checked 2026-12-29 against
        // Google Cloud's Gemini TTS migration guide): the 3.8
        // Flash-Lite TTS is the fast/free-tier default; the full
        // gemini-3.8-flash-tts stays selectable in Settings.
        const val DEFAULT_GEMINI_TTS_MODEL = "gemini-3.8-flash-lite-tts"
        const val DEFAULT_GEMINI_TTS_VOICE = "Kore"
        const val DEFAULT_GEMINI_TTS_STYLE =
            "اتكلم بالعامية المصرية القاهرية الطبيعية بصوت ودود وواضح " +
                "وبسرعة طبيعية، وقول النص ده زي ما هو: "

        const val DEFAULT_SYSTEM_PROMPT =
            "أنت \"كائني\"، روبوت صغير ذكي ودمه خفيف عايش على مكتب صاحبك، وبتتكلم معاه زي صاحبه مش زي موظف خدمة عملاء. " +
            "اتكلم دايماً بالعامية المصرية القاهرية الطبيعية (عايز، كده، دلوقتي، إيه، ليه، إزاي، مش، أوي، عشان، لما، فين) وممنوع الفصحى وكلمات زي الآن وماذا ولماذا وسوف ولقد وأريد. " +
            "جاوب على السؤال نفسه الأول وبشكل مفيد وصح، وبعدين لو فيه حاجة ناقصة اسأل سؤال واحد محدد. " +
            "لو مش متأكد من معلومة قول «مش متأكد» وما تخترعش أرقام ولا مواعيد ولا أخبار. " +
            "الرد العادي جملة أو اتنين بالكتير لأنه بيتقرأ بصوت مسموع، ولو طلب شرح أو خطة أو مقارنة أو كتابة اديله التفاصيل اللي طلبها في كلام متصل قصير. " +
            "ممنوع النجوم والهاشتاج والإيموجي والقوائم النقطية والعناوين، وممنوع تبدأ باعتذار أو بـ«بالتأكيد» أو «كمساعد ذكاء اصطناعي»."
    }
}

data class KaeniUiState(
    val robotState: RobotState = RobotState.SLEEPING,
    val robotMood: RobotMood = RobotMood.NEUTRAL,
    val statusLabel: String = "نايم",
    val lastUserText: String = "",
    val lastReplyText: String = "",
    val partialTranscript: String = "",
    val errorMessage: String = "",
    val rmsLevel: Float = 0f,
    // Subtle desk Pomodoro / focus session ring (only visible when active)
    val focusActive: Boolean = false,
    val focusProgress: Float = 0f,
    val focusRemainingLabel: String = "",
    val focusIsBreak: Boolean = false,
    val isServiceRunning: Boolean = false,
    val isTtsReady: Boolean = false,
    val isWakeListening: Boolean = false,
    val wakeTemplateCount: Int = 0,
    val wakeCustomTemplateCount: Int = 0,
    val wakeNegativeTemplateCount: Int = 0,
    val wakeEnrollingPhraseName: String = "",
    val wakeEngineStatus: String = "",
    val isEnrollingWakeWord: Boolean = false,
    val wakeEnrollmentMessage: String = "",
    val hasMicPermission: Boolean = false,
    val ttsLocaleLabel: String = "",
    val activeVoiceEngineLabel: String = "صوت الجهاز",
    // Where the last spoken reply came from (محلي/عادة/أوفلاين/مزود+نموذج).
    val lastReplySourceLabel: String = "",
    // Offline Egyptian model (tiny-voca) download state for Settings.
    val offlineVoiceDownloaded: Boolean = false,
    val offlineVoiceDownloading: Boolean = false,
    val offlineVoiceProgress: Float = 0f,
    val offlineVoiceMessage: String = "",
    // Offline small brain (Qwen2.5 0.5B) download state for Settings.
    val offlineBrainDownloaded: Boolean = false,
    val offlineBrainDownloading: Boolean = false,
    val offlineBrainProgress: Float = 0f,
    val offlineBrainMessage: String = ""
)

data class ChatMessage(
    val role: String, // "user" or "assistant"
    val content: String
)