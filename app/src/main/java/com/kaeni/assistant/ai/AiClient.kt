package com.kaeni.assistant.ai

import com.kaeni.assistant.actions.PhoneAction
import com.kaeni.assistant.actions.PhoneActionExecutor
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.model.AiProvider
import com.kaeni.assistant.model.ChatMessage
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.util.ArabicText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

sealed class AiResult {
    data class Success(
        val reply: String,
        val action: PhoneAction? = null,
        val mood: RobotMood? = null
    ) : AiResult()
    data class Error(val userMessage: String) : AiResult()
}

sealed class ModelsResult {
    data class Success(val models: List<String>) : ModelsResult()
    data class Error(val userMessage: String) : ModelsResult()
}

/**
 * Lightweight zero-dependency AI REST client supporting Google Gemini
 * and any OpenAI-compatible Chat Completions endpoint.
 */
object AiClient {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 28_000

    // Short spoken replies; enough headroom so reasoning models
    // (gpt-oss / openrouter/free / Gemini 3.x) never exhaust the budget
    // before emitting the actual Arabic reply.
    private const val MAX_OUTPUT_TOKENS = 420
    // Only the last exchange, truncated: history was quietly burning
    // input tokens on every single request.
    private const val MAX_HISTORY_SENT = 2
    private const val MAX_HISTORY_CHARS = 160
    private const val RATE_LIMIT_COOLDOWN_MS = 2 * 60_000L

    /** Wrong/rejected key or unknown model: retrying every turn
     *  only burns time; cool down long. Fixing the key/model
     *  changes the cooldown key, and test requests bypass it. */
    private const val AUTH_COOLDOWN_MS = 15 * 60_000L

    /** Whole failover chain budget: three providers at
     *  connect+read timeouts each used to stack past two minutes. */
    private const val OVERALL_TIMEOUT_MS = 45_000L

    /** Cap on an HTTP response body; replies are tiny JSON. */
    private const val MAX_RESPONSE_BYTES = 1_000_000

    // Skip providers that just returned 429 so replies stay snappy instead of
    // wasting a round-trip on an exhausted key every single turn.
    private val providerCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val providerCooldownReason = ConcurrentHashMap<String, Int>()

    fun clearCooldowns() {
        providerCooldownUntilMs.clear()
        providerCooldownReason.clear()
    }

    /**
     * How long a target stays skipped after an HTTP error (pure,
     * unit-tested). 0 = try again next turn.
     */
    internal fun httpCooldownMs(code: Int, body: String): Long = when {
        code == 429 -> RATE_LIMIT_COOLDOWN_MS
        code == 401 || code == 403 || code == 404 -> AUTH_COOLDOWN_MS
        code == 400 && (body.contains("API key", ignoreCase = true) ||
            body.contains("API_KEY_INVALID", ignoreCase = true)) ->
            AUTH_COOLDOWN_MS
        else -> 0L
    }

    private fun noteHttpError(key: String, code: Int, body: String) {
        val cooldown = httpCooldownMs(code, body)
        if (cooldown > 0L) {
            providerCooldownUntilMs[key] =
                System.currentTimeMillis() + cooldown
            providerCooldownReason[key] = code
        }
    }

    private fun noteSuccess(key: String) {
        providerCooldownUntilMs.remove(key)
        providerCooldownReason.remove(key)
    }

    private fun cooldownKeyFor(
        baseUrl: String,
        modelName: String,
        apiKey: String
    ): String =
        baseUrl.trimEnd('/') + "|" +
            modelName.trim().removePrefix("models/") + "|" +
            apiKey.takeLast(6)

    /**
     * Identity for failover de-duplication (pure, unit-tested).
     * Includes the model: the same base+key with a different model
     * is a real alternative, not a duplicate.
     */
    internal fun brainDistinctKey(
        provider: AiProvider,
        baseUrl: String,
        modelName: String,
        apiKey: String
    ): String =
        provider.name + "|" + baseUrl.trimEnd('/') + "|" +
            modelName.trim().removePrefix("models/") + "|" + apiKey

    // -- Shared cooldown with GeminiVision (same Gemini key/model) --

    private fun geminiCooldownKey(apiKey: String, model: String): String =
        cooldownKeyFor(
            AiProvider.GEMINI.defaultBaseUrl,
            model.ifBlank { AiProvider.GEMINI.defaultModel },
            sanitizeApiKey(apiKey)
        )

    /** Ms left on a vision target's cooldown, 0 when it may run. */
    internal fun visionCooldownRemainingMs(
        apiKey: String,
        model: String
    ): Long {
        val until = providerCooldownUntilMs[
            geminiCooldownKey(apiKey, model)
        ] ?: return 0L
        return (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    internal fun noteVisionHttpError(
        apiKey: String,
        model: String,
        code: Int,
        body: String
    ) = noteHttpError(geminiCooldownKey(apiKey, model), code, body)

    internal fun noteVisionSuccess(apiKey: String, model: String) =
        noteSuccess(geminiCooldownKey(apiKey, model))

    /** Read a response body with a hard size cap (unit-tested). */
    internal fun readCapped(input: InputStream, maxBytes: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("response too large")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun sanitizeApiKey(raw: String): String {
        return raw
            .replace(Regex("[\\u200B-\\u200D\\uFEFF\\s\"']+"), "")
            .trim()
    }

    /** One brain to try: the primary provider, then free fallbacks. */
    private data class BrainTarget(
        val name: String,
        val provider: AiProvider,
        val apiKey: String,
        val modelName: String,
        val baseUrl: String
    ) {
        val cooldownKey: String
            get() = cooldownKeyFor(
                baseUrl.ifBlank { provider.defaultBaseUrl },
                modelName.ifBlank { provider.defaultModel },
                apiKey
            )
    }

    /**
     * Builds the failover chain: primary provider first, then Groq, then
     * OpenRouter (only those with a key entered, duplicates removed).
     * All three have free tiers, so rotating between them keeps Kaeni
     * answering at zero cost when one key hits its daily/minute limit.
     */
    private fun brainChain(settings: KaeniSettings): List<BrainTarget> {
        val targets = mutableListOf<BrainTarget>()
        val primaryKey = sanitizeApiKey(settings.apiKey)
        if (primaryKey.isNotEmpty()) {
            targets += BrainTarget(
                name = settings.provider.displayName,
                provider = settings.provider,
                apiKey = primaryKey,
                modelName = settings.modelName,
                baseUrl = settings.baseUrl
            )
        }
        val groqKey = sanitizeApiKey(settings.groqApiKey)
        if (groqKey.isNotEmpty()) {
            targets += BrainTarget(
                name = "Groq",
                provider = AiProvider.OPENAI_COMPATIBLE,
                apiKey = groqKey,
                modelName = settings.groqModel.ifBlank { KaeniSettings.DEFAULT_GROQ_MODEL },
                baseUrl = KaeniSettings.GROQ_BASE_URL
            )
        }
        val openRouterKey = sanitizeApiKey(settings.openRouterApiKey)
        if (openRouterKey.isNotEmpty()) {
            targets += BrainTarget(
                name = "OpenRouter",
                provider = AiProvider.OPENAI_COMPATIBLE,
                apiKey = openRouterKey,
                modelName = settings.openRouterModel.ifBlank { KaeniSettings.DEFAULT_OPENROUTER_MODEL },
                baseUrl = KaeniSettings.OPENROUTER_BASE_URL
            )
        }
        return targets.distinctBy {
            brainDistinctKey(it.provider, it.baseUrl, it.modelName, it.apiKey)
        }
    }

    /** True when at least one online brain key is entered. */
    fun hasAnyKey(settings: KaeniSettings): Boolean = brainChain(settings).isNotEmpty()

    suspend fun ask(
        settings: KaeniSettings,
        history: List<ChatMessage>,
        userPrompt: String,
        reportErrors: Boolean = false,
        bypassCooldown: Boolean = false,
        batteryPercent: Int? = null,
        isCharging: Boolean = false
    ): AiResult = withContext(Dispatchers.IO) {
        val fullChain = brainChain(settings)
        if (fullChain.isEmpty()) {
            return@withContext AiResult.Error(
                "لسه مفيش مفتاح API. افتح الإعدادات وحط مفتاح مجاني عشان أقدر أرد عليك."
            )
        }

        val now = System.currentTimeMillis()
        val deadlineMs = now + OVERALL_TIMEOUT_MS
        // Only an explicit Settings connection test may bypass
        // cooldown, so fixing a key can be verified at once.
        // reportErrors merely controls error wording; normal turns
        // skip cooling-down targets — including when there is only
        // one provider: re-hitting an exhausted/wrong key every
        // turn was the old behaviour this cooldown prevents.
        val activeChain = if (bypassCooldown) {
            fullChain
        } else {
            fullChain.filter {
                (providerCooldownUntilMs[it.cooldownKey] ?: 0L) <= now
            }
        }
        if (activeChain.isEmpty()) {
            val sawLimit = fullChain.any {
                providerCooldownReason[it.cooldownKey] == 429
            }
            val sawAuth = fullChain.any {
                val r = providerCooldownReason[it.cooldownKey]
                r == 401 || r == 403 || r == 404
            }
            return@withContext AiResult.Error(
                when {
                    sawLimit -> "أنا تعبت شوية وخلصت طاقتي النهاردة يا صاحبي (429)، جربني بعد شوية."
                    sawAuth -> "مفتاح الذكاء الاصطناعي أو اسم النموذج محتاج مراجعة في الإعدادات يا صاحبي."
                    else -> "دماغي مش راضية تشتغل دلوقتي يا صاحبي، جربني كمان شوية."
                }
            )
        }

        // Short context = fewer tokens burned on every single request.
        val recentHistory = history.takeLast(MAX_HISTORY_SENT).map {
            it.copy(content = it.content.take(MAX_HISTORY_CHARS))
        }

        var lastError: AiResult.Error? = null
        var sawLimit = false
        // Each provider is tried exactly once. No retry on the same
        // provider: a failed/limited key only burns more quota.
        for (target in activeChain) {
            // Cancellation must stop the chain, never fall through
            // to the next provider.
            currentCoroutineContext().ensureActive()
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs < 1_000L) {
                lastError = AiResult.Error(
                    "النموذج أخد وقت طويل في الرد، جرب تاني."
                )
                break
            }
            try {
                val raw = when (target.provider) {
                    AiProvider.GEMINI -> callGemini(
                        settings, target, recentHistory, userPrompt,
                        batteryPercent, isCharging,
                        timeoutMs = remainingMs,
                        // Counted when the provider actually
                        // responds, not for attempts that never
                        // left the phone.
                        onResponse = {
                            UsageCounter.record(counterName(target))
                        }
                    )
                    AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatible(
                        settings, target, recentHistory, userPrompt,
                        batteryPercent = batteryPercent,
                        isCharging = isCharging,
                        timeoutMs = remainingMs,
                        onResponse = {
                            UsageCounter.record(counterName(target))
                        }
                    )
                }
                currentCoroutineContext().ensureActive()
                noteSuccess(target.cooldownKey)
                val parsed = PhoneActionExecutor.parseTags(raw)
                val cleaned = cleanForSpeech(parsed.cleanText)
                if (cleaned.isBlank() && parsed.action == null) {
                    lastError = AiResult.Error("وصلني رد فاضي من النموذج، جرب نموذج تاني أو أعد المحاولة.")
                    continue
                }
                val spoken = cleaned.ifBlank { "حاضر يا صاحبي، بنفذ لك." }
                return@withContext AiResult.Success(
                    reply = spoken,
                    action = if (settings.phoneActionsEnabled) parsed.action else null,
                    mood = parsed.mood
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnknownHostException) {
                // No internet at all: rotating providers won't help.
                return@withContext AiResult.Error("مفيش اتصال بالإنترنت دلوقتي.")
            } catch (_: ConnectException) {
                // Connection refused/unreachable: same early exit,
                // the other providers share this network.
                return@withContext AiResult.Error("مفيش اتصال بالإنترنت دلوقتي.")
            } catch (_: SocketTimeoutException) {
                lastError = AiResult.Error("النموذج أخد وقت طويل في الرد، جرب تاني.")
            } catch (e: HttpStatusException) {
                if (e.code == 429) sawLimit = true
                noteHttpError(target.cooldownKey, e.code, e.body)
                lastError = AiResult.Error(mapHttpError(e.code, e.body))
            } catch (e: EmptyResponseException) {
                lastError = AiResult.Error(e.userMessage)
            } catch (e: Exception) {
                lastError = AiResult.Error("حصلت مشكلة في الاتصال: ${e.localizedMessage ?: "خطأ غير معروف"}")
            }
        }
        return@withContext lastError
            ?: AiResult.Error(
                if (sawLimit) {
                    "أنا تعبت شوية وخلصت طاقتي النهاردة يا صاحبي (429)، جربني بعد شوية."
                } else {
                    "دماغي مش راضية تشتغل دلوقتي يا صاحبي، جربني كمان شوية."
                }
            )
    }

    private fun counterName(target: BrainTarget): String = when {
        target.name == "Groq" -> UsageCounter.PROVIDER_GROQ
        target.name == "OpenRouter" -> UsageCounter.PROVIDER_OPENROUTER
        target.provider == AiProvider.GEMINI -> UsageCounter.PROVIDER_GEMINI
        else -> UsageCounter.PROVIDER_OPENAI
    }

    /** Tests the Groq fallback key alone (one tiny request, counted). */
    suspend fun testGroq(settings: KaeniSettings): AiResult {
        val key = sanitizeApiKey(settings.groqApiKey)
        if (key.isEmpty()) return AiResult.Error("حط مفتاح Groq الأول وبعدين دوس اختبر.")
        return testTarget(
            settings,
            BrainTarget(
                name = "Groq",
                provider = AiProvider.OPENAI_COMPATIBLE,
                apiKey = key,
                modelName = settings.groqModel.ifBlank { KaeniSettings.DEFAULT_GROQ_MODEL },
                baseUrl = KaeniSettings.GROQ_BASE_URL
            )
        )
    }

    /** Tests the OpenRouter fallback key alone (one tiny request, counted). */
    suspend fun testOpenRouter(settings: KaeniSettings): AiResult {
        val key = sanitizeApiKey(settings.openRouterApiKey)
        if (key.isEmpty()) return AiResult.Error("حط مفتاح OpenRouter الأول وبعدين دوس اختبر.")
        return testTarget(
            settings,
            BrainTarget(
                name = "OpenRouter",
                provider = AiProvider.OPENAI_COMPATIBLE,
                apiKey = key,
                modelName = settings.openRouterModel
                    .ifBlank { KaeniSettings.DEFAULT_OPENROUTER_MODEL },
                baseUrl = KaeniSettings.OPENROUTER_BASE_URL
            )
        )
    }

    private suspend fun testTarget(
        settings: KaeniSettings,
        target: BrainTarget
    ): AiResult = withContext(Dispatchers.IO) {
        try {
            val raw = callOpenAiCompatible(
                settings, target, emptyList(),
                "قولي أهلاً بالعامية المصرية في جملة قصيرة جداً.",
                maxTokens = 120,
                onResponse = {
                    UsageCounter.record(counterName(target))
                }
            )
            currentCoroutineContext().ensureActive()
            noteSuccess(target.cooldownKey)
            val cleaned = cleanForSpeech(raw)
            if (cleaned.isBlank()) {
                AiResult.Error("${target.name} رد فاضي، راجع اسم النموذج.")
            } else {
                AiResult.Success(cleaned)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: UnknownHostException) {
            AiResult.Error("مفيش نت، مقدرتش أوصل لـ ${target.name}.")
        } catch (_: ConnectException) {
            AiResult.Error("مفيش نت، مقدرتش أوصل لـ ${target.name}.")
        } catch (_: SocketTimeoutException) {
            AiResult.Error("${target.name} أخد وقت طويل في الرد، جرب تاني.")
        } catch (e: HttpStatusException) {
            noteHttpError(target.cooldownKey, e.code, e.body)
            AiResult.Error(
                when (e.code) {
                    401, 403 -> "مفتاح ${target.name} غلط أو مرفوض (${e.code})."
                    429 -> "حد ${target.name} المجاني خلص دلوقتي (429)، استنى شوية."
                    404 -> "نموذج ${target.name} ده مش موجود (404)، راجع اسمه."
                    else -> mapHttpError(e.code, e.body)
                }
            )
        } catch (e: Exception) {
            AiResult.Error("مشكلة في اختبار ${target.name}: ${e.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    suspend fun testConnection(settings: KaeniSettings): AiResult {
        return ask(
            settings = settings,
            history = emptyList(),
            userPrompt = "قولي أهلاً بالعامية المصرية في جملة قصيرة جداً.",
            reportErrors = true,
            bypassCooldown = true
        )
    }

    /**
     * Fetches Gemini models enabled for the user's API key that support generateContent.
     */
    suspend fun listGeminiModels(settings: KaeniSettings): ModelsResult = withContext(Dispatchers.IO) {
        val key = sanitizeApiKey(settings.apiKey)
        if (key.isEmpty()) {
            return@withContext ModelsResult.Error("حط مفتاح الـ API الأول عشان أجيبلك النماذج المتاحة.")
        }
        val base = settings.baseUrl.trimEnd('/').ifBlank { AiProvider.GEMINI.defaultBaseUrl }
        val endpoint = "$base/v1beta/models?pageSize=100"
        try {
            val text = getJson(
                endpoint,
                mapOf("x-goog-api-key" to key),
                onResponse = {
                    UsageCounter.record(UsageCounter.PROVIDER_GEMINI)
                }
            )
            currentCoroutineContext().ensureActive()
            val arr = JSONObject(text).optJSONArray("models") ?: JSONArray()
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGen = false
                for (j in 0 until methods.length()) {
                    if (methods.optString(j) == "generateContent") {
                        supportsGen = true
                        break
                    }
                }
                if (!supportsGen) continue
                val id = obj.optString("name").removePrefix("models/").trim()
                if (id.isNotBlank() &&
                    id.startsWith("gemini") &&
                    !id.contains("embedding") &&
                    !id.contains("imagen") &&
                    !id.contains("tts") &&
                    !id.contains("live") &&
                    !id.contains("transcribe") &&
                    !id.contains("nano-banana") &&
                    !id.contains("image") &&
                    !id.contains("omni") &&
                    !id.contains("robotics")
                ) {
                    list.add(id)
                }
            }
            if (list.isEmpty()) {
                ModelsResult.Error("ملقتش نماذج محادثة متاحة على المفتاح ده.")
            } else {
                // Sort preferred fast/current models first
                val priority = listOf("gemini-3.5-flash-lite", "gemini-helium", "gemini-flash-latest", "gemini-3.6-flash", "gemini-3.8-flash")
                val sorted = list.distinct().sortedWith(
                    compareBy<String> { id ->
                        val idx = priority.indexOf(id)
                        if (idx >= 0) idx else 100
                    }.thenBy { it }
                )
                ModelsResult.Success(sorted.take(12))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: UnknownHostException) {
            ModelsResult.Error("مفيش اتصال بالإنترنت دلوقتي.")
        } catch (_: ConnectException) {
            ModelsResult.Error("مفيش اتصال بالإنترنت دلوقتي.")
        } catch (_: SocketTimeoutException) {
            ModelsResult.Error("الطلب أخد وقت طويل، جرب تاني.")
        } catch (e: HttpStatusException) {
            noteHttpError(
                cooldownKeyFor(base, settings.modelName, key), e.code, e.body
            )
            ModelsResult.Error(mapHttpError(e.code, e.body))
        } catch (e: Exception) {
            ModelsResult.Error("مقدرتش أجيب النماذج: ${e.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    private fun callGemini(
        settings: KaeniSettings,
        target: BrainTarget,
        history: List<ChatMessage>,
        userPrompt: String,
        batteryPercent: Int? = null,
        isCharging: Boolean = false,
        timeoutMs: Long = OVERALL_TIMEOUT_MS,
        onResponse: () -> Unit = {}
    ): String {
        val base = target.baseUrl.trimEnd('/').ifBlank { AiProvider.GEMINI.defaultBaseUrl }
        val model = target.modelName.trim()
            .removePrefix("models/")
            .ifBlank { AiProvider.GEMINI.defaultModel }
        val endpoint = "$base/v1beta/models/$model:generateContent"

        val contents = JSONArray()
        for (msg in history) {
            val role = if (msg.role == "assistant") "model" else "user"
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", msg.content)))
            )
        }
        // Ensure last turn is always role "user"
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
        )

        val effectiveSystem = buildEffectiveSystemPrompt(settings, userPrompt, batteryPercent, isCharging)
        val useMinimalThinking = model.startsWith("gemini-3")
        fun buildGeminiBody(includeThinking: Boolean): JSONObject = JSONObject().apply {
            if (effectiveSystem.isNotBlank()) {
                put(
                    "system_instruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", effectiveSystem))
                    )
                )
            }
            put("contents", contents)
            val genConfig = JSONObject().put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            if (includeThinking) {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
            }
            put("generationConfig", genConfig)
        }

        val responseText = try {
            postJson(
                urlStr = endpoint,
                headers = mapOf("x-goog-api-key" to target.apiKey),
                payload = buildGeminiBody(includeThinking = useMinimalThinking).toString(),
                timeoutMs = timeoutMs,
                onResponse = onResponse
            )
        } catch (e: HttpStatusException) {
            if (useMinimalThinking && e.code == 400 &&
                (e.body.contains("thinking", ignoreCase = true) ||
                    e.body.contains("Unknown name", ignoreCase = true))
            ) {
                postJson(
                    urlStr = endpoint,
                    headers = mapOf("x-goog-api-key" to target.apiKey),
                    payload = buildGeminiBody(includeThinking = false).toString(),
                    timeoutMs = timeoutMs,
                    onResponse = onResponse
                )
            } else {
                throw e
            }
        }

        val json = JSONObject(responseText)
        val promptBlock = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val detail = if (promptBlock.isNotBlank()) " ($promptBlock)" else ""
            throw EmptyResponseException("النموذج ماردّش بنص$detail.")
        }

        val first = candidates.getJSONObject(0)
        val finishReason = first.optString("finishReason").orEmpty()
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                // Skip internal reasoning/thought parts so TTS only speaks the final answer
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text").orEmpty()
                if (text.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(text)
                }
            }
        }

        val result = sb.toString().trim()
        if (result.isBlank()) {
            val reasonText = if (finishReason.isNotBlank()) " ($finishReason)" else ""
            throw EmptyResponseException("النموذج رجّع رد فاضي$reasonText. جرب نموذج gemini-3.5-flash-lite.")
        }
        return result
    }

    private fun callOpenAiCompatible(
        settings: KaeniSettings,
        target: BrainTarget,
        history: List<ChatMessage>,
        userPrompt: String,
        maxTokens: Int = MAX_OUTPUT_TOKENS,
        batteryPercent: Int? = null,
        isCharging: Boolean = false,
        timeoutMs: Long = OVERALL_TIMEOUT_MS,
        onResponse: () -> Unit = {}
    ): String {
        val base = target.baseUrl.trimEnd('/').ifBlank { AiProvider.OPENAI_COMPATIBLE.defaultBaseUrl }
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val model = target.modelName.trim().ifBlank { AiProvider.OPENAI_COMPATIBLE.defaultModel }

        val effectiveSystem = buildEffectiveSystemPrompt(settings, userPrompt, batteryPercent, isCharging)
        val messages = JSONArray()
        if (effectiveSystem.isNotBlank()) {
            messages.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", effectiveSystem)
            )
        }
        for (msg in history) {
            messages.put(
                JSONObject()
                    .put("role", msg.role)
                    .put("content", msg.content)
            )
        }
        messages.put(
            JSONObject()
                .put("role", "user")
                .put("content", userPrompt)
        )

        val useLowReasoning = model.contains("gpt-oss", ignoreCase = true)
        fun buildOpenAiBody(includeReasoningEffort: Boolean): JSONObject = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.7)
            .put("max_tokens", maxTokens)
            .apply {
                if (includeReasoningEffort) {
                    put("reasoning_effort", "low")
                }
            }

        val headers = buildMap {
            put("Authorization", "Bearer ${target.apiKey}")
            if (base.contains("openrouter.ai")) {
                put("X-Title", "Kaeni")
            }
        }

        val responseText = try {
            postJson(
                urlStr = endpoint,
                headers = headers,
                payload = buildOpenAiBody(includeReasoningEffort = useLowReasoning).toString(),
                timeoutMs = timeoutMs,
                onResponse = onResponse
            )
        } catch (e: HttpStatusException) {
            if (useLowReasoning && e.code == 400 &&
                e.body.contains("reasoning", ignoreCase = true)
            ) {
                postJson(
                    urlStr = endpoint,
                    headers = headers,
                    payload = buildOpenAiBody(includeReasoningEffort = false).toString(),
                    timeoutMs = timeoutMs,
                    onResponse = onResponse
                )
            } else {
                throw e
            }
        }

        val json = JSONObject(responseText)
        val choices = json.optJSONArray("choices")
            ?: throw EmptyResponseException("النموذج ماردّش باختيارات نصية.")
        if (choices.length() == 0) {
            throw EmptyResponseException("النموذج رجّع رد فاضي.")
        }
        val first = choices.getJSONObject(0)
        val finishReason = first.optString("finish_reason").orEmpty()
        val messageObj = first.optJSONObject("message")
        val contentText = extractOpenAiMessageText(messageObj)
        if (contentText.isBlank()) {
            val detail = if (finishReason.isNotBlank()) " ($finishReason)" else ""
            throw EmptyResponseException("النموذج رجّع رد فاضي$detail.")
        }
        return contentText
    }

    internal fun extractOpenAiMessageText(messageObj: JSONObject?): String {
        if (messageObj == null) return ""
        val raw = messageObj.opt("content")
        return when (raw) {
            is String -> raw.trim()
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until raw.length()) {
                    val part = raw.opt(i)
                    val text = when (part) {
                        is String -> part
                        is JSONObject -> part.optString("text").orEmpty()
                        else -> ""
                    }
                    if (text.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(text.trim())
                    }
                }
                sb.toString().trim()
            }
            else -> ""
        }
    }

    private fun getJson(
        urlStr: String,
        headers: Map<String, String>,
        timeoutMs: Long = OVERALL_TIMEOUT_MS,
        onResponse: () -> Unit = {}
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
                .coerceAtMost(timeoutMs.coerceAtLeast(1L).toInt())
            readTimeout = READ_TIMEOUT_MS
                .coerceAtMost(timeoutMs.coerceAtLeast(1L).toInt())
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return readResponse(conn, onResponse)
    }

    private fun postJson(
        urlStr: String,
        headers: Map<String, String>,
        payload: String,
        timeoutMs: Long = OVERALL_TIMEOUT_MS,
        onResponse: () -> Unit = {}
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
                .coerceAtMost(timeoutMs.coerceAtLeast(1L).toInt())
            readTimeout = READ_TIMEOUT_MS
                .coerceAtMost(timeoutMs.coerceAtLeast(1L).toInt())
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        return try {
            conn.outputStream.use { os ->
                os.write(payload.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            readResponse(conn, onResponse)
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    private fun readResponse(
        conn: HttpURLConnection,
        onResponse: () -> Unit = {}
    ): String {
        return try {
            val code = conn.responseCode
            // The provider answered: this request really went out
            // (usage counting hooks in here, not before sending).
            onResponse()
            val stream = if (code in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream
            }
            val text = stream?.use { input ->
                readCapped(input, MAX_RESPONSE_BYTES)
            }.orEmpty()

            if (code !in 200..299) {
                throw HttpStatusException(code, text)
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val obj = JSONObject(body)
            val errObj = obj.optJSONObject("error")
            val msg = errObj?.optString("message").orEmpty()
            msg.ifBlank { obj.optString("message").orEmpty() }
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(180)
        } catch (_: Exception) {
            body.replace(Regex("\\s+"), " ").trim().take(120)
        }
    }

    private fun mapHttpError(code: Int, body: String): String {
        val detail = extractErrorMessage(body)
        val suffix = if (detail.isNotBlank()) "\n($detail)" else ""
        return when (code) {
            400 -> {
                if (detail.contains("API key", ignoreCase = true) ||
                    detail.contains("API_KEY_INVALID", ignoreCase = true)
                ) {
                    "مفتاح الـ API مش صحيح أو اتنسخ ناقص.$suffix"
                } else {
                    "الطلب اترفض (400)، راجع اسم النموذج أو المفتاح.$suffix"
                }
            }
            401 -> "مفتاح الـ API مرفوض (401)، غالباً غلط أو اتنسخ ناقص.$suffix"
            403 -> "مفتاح الـ API ملهوش صلاحية (403)، اتأكد إنه مفعّل ومتقيد صح.$suffix"
            404 -> "اسم النموذج ده مش موجود (404). اضغط «جلب النماذج» واختار واحد شغال.$suffix"
            429 -> "خلصت حد الاستخدام المؤقت للمفتاح (429)، استنى شوية أو جرب نموذج تاني.$suffix"
            in 500..599 -> "سيرفر الذكاء الاصطناعي عليه ضغط دلوقتي ($code)، جرب بعد لحظة.$suffix"
            else -> "خطأ من السيرفر ($code).$suffix"
        }
    }

    /**
     * Compact, context-aware system prompt: includes current Egyptian date/time,
     * battery level, reminders/notes count, and a tiny [[MOOD:...]] instruction.
     * The actions manual is only attached when the utterance looks actionable.
     */
    internal fun buildEffectiveSystemPrompt(
        settings: KaeniSettings,
        userPrompt: String,
        batteryPercent: Int? = null,
        isCharging: Boolean = false
    ): String {
        val custom = settings.systemPrompt.trim()
        val base = if (custom.isNotBlank() &&
            custom != KaeniSettings.DEFAULT_SYSTEM_PROMPT.trim()
        ) {
            custom.take(300) +
                "\nرد بجملة أو اتنين بالكتير بالعامية المصرية الطبيعية. ممنوع الفصحى، ومن غير تنسيق."
        } else {
            "انت كائني، روبوت صغير ذكي ودمه خفيف على مكتب صاحبك. " +
                "رد بجملة أو اتنين بالكتير بالعامية المصرية القاهرية الطبيعية (عايز، كده، دلوقتي، إيه، ليه، إزاي، مش، أوي). " +
                "ممنوع الفصحى وكلمات زي الآن وماذا ولماذا وسوف ولقد وأريد، ومن غير تنسيق أو قوائم أو إيموجي."
        }

        val moodHint = "في آخر ردك ضيف تاج إحساس واحد بس مناسب لردك زي [[MOOD:happy]] أو laughing أو love أو curious أو surprised أو focused أو winking أو sad أو sleepy أو proud."

        val contextParts = mutableListOf<String>()
        contextParts += "دلوقتي: ${ArabicText.promptTimeStamp()}"
        if (batteryPercent != null) {
            contextParts += "بطارية: $batteryPercent%" + if (isCharging) " (بيشحن)" else ""
        }
        val todayRemCount = runCatching { ReminderStore.dueToday().size }.getOrDefault(0)
        if (todayRemCount > 0) contextParts += "تذكيرات النهاردة: $todayRemCount"
        val notesCount = runCatching { QuickNotesStore.items().size }.getOrDefault(0)
        if (notesCount > 0) contextParts += "قائمة طلبات: $notesCount"
        val contextLine = contextParts.joinToString(" | ")

        val memory = runCatching {
            listOf(
                MemoryStore.promptSnippet(maxChars = 260),
                com.kaeni.assistant.data.StructuredMemory
                    .promptSnippet(userPrompt, maxChars = 260)
            ).filter { it.isNotBlank() }.distinct().joinToString("\n")
        }.getOrDefault("")
        val assembled = buildString {
            append(base)
            append('\n').append(contextLine)
            if (memory.isNotBlank()) append('\n').append(memory)
            append('\n').append(moodHint)
        }
        if (!settings.phoneActionsEnabled || !looksLikePhoneCommand(userPrompt)) {
            return assembled
        }
        val actionsDoc = "لو طلب تنفيذ أمر أو حفظ حاجة، اكتب تاج واحد: " +
            "[[ACTION:{\"type\":\"OPEN_APP\",\"app\":\"اسم\"}]] أو " +
            "OPEN_MAP(query,navigate) أو OPEN_UBER(destination) أو " +
            "SET_ALARM(hour,minute) أو SET_TIMER(seconds) أو " +
            "YOUTUBE_SEARCH/WEB_SEARCH(query) أو DIAL_NUMBER(phone) أو " +
            "OPEN_WHATSAPP(phone,text) أو WHATSAPP_TO_NAME(name,text) أو " +
            "VACUUM(command:start|stop|dock) أو FLASHLIGHT(on:true|false) أو " +
            "VOLUME(action:up|down|mute|unmute) أو REMEMBER(text) أو " +
            "ADD_NOTE(text) أو ADD_REMINDER(text,delayMinutes أو hour,minute,dayOffset) أو " +
            "START_FOCUS(minutes,isBreak) أو STOP_FOCUS."
        return "$assembled\n$actionsDoc"
    }

    internal fun looksLikePhoneCommand(userPrompt: String): Boolean {
        val p = ArabicText.normalize(userPrompt)
        return listOf(
            "افتح", "شغل", "وديني", "وصلني", "اتصل", "كلم", "واتساب", "ابعت", "مكنسه",
            "يوتيوب", "خريطه", "اوبر", "منبه", "تايمر", "تذكير", "فكرني", "ذكرني",
            "دور علي", "ابحث", "روح بيا", "عايز اروح", "كشاف", "فلاش", "الصوت", "اكتم",
            "افتكر", "احفظ", "سجل", "ضيف", "اكتب", "قائمه", "تركيز", "مذاكره", "بومودورو",
            "بحب", "بكره", "عندي معاد", "نور", "تكييف", "مروحه", "تلفزيون"
        ).any { p.contains(it) }
    }

    /**
     * Strips markdown artifacts and any leftover action/mood tags so speech sounds natural in Arabic.
     */
    fun cleanForSpeech(input: String): String {
        return input
            .replace(Regex("\\[\\[ACTION:.*?\\]\\]", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("\\[\\[MOOD:.*?\\]\\]", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("[*#_`~]+"), "")
            .replace(Regex("\\[(.*?)\\]\\(.*?\\)"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private class HttpStatusException(val code: Int, val body: String) : Exception("HTTP $code")
    private class EmptyResponseException(val userMessage: String) : Exception(userMessage)
}