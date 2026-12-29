package com.kaeni.assistant.ai

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * One-shot Gemini vision: a JPEG captured in memory (see
 * [com.kaeni.assistant.vision.CameraCapture]) plus a spoken Egyptian
 * question («اوصف اللي قدامك»، «اقرا الورقة دي») in, one short spoken
 * Egyptian answer out.
 *
 * Same transport as [AiClient]'s Gemini path — POST
 * `https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`
 * with the key in the `x-goog-api-key` header, zero extra dependencies.
 * The image is only ever held in memory: never written to disk, never
 * logged, and not retained after the call. It does leave the phone,
 * though — it is sent to Google as base64 `inlineData` — so callers
 * should only capture on an explicit user request.
 */
object GeminiVision {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000

    // A description is 1-3 sentences; reading a paper needs a bit more
    // room than AiClient's 180, but the cap stays tight so a vision
    // call cannot burn the free quota. Long documents will truncate.
    private const val MAX_OUTPUT_TOKENS = 256

    // CameraCapture produces a few hundred KB at ~1280px/q80. Anything
    // far above that is not our capture; refuse it instead of paying
    // to upload (and tokenise) a multi-megabyte image.
    private const val MAX_JPEG_BYTES = 5_000_000

    /** Cap on the JSON reply body; descriptions are tiny. */
    private const val MAX_RESPONSE_BYTES = 1_000_000

    private const val DEFAULT_QUESTION = "اوصف اللي قدامك باختصار."

    // Used only when the caller passes a blank model; matches the
    // app-wide Gemini default in KaeniState.
    private const val DEFAULT_MODEL = "gemini-3.5-flash-lite"

    private val MODEL_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /**
     * Asks Gemini about [jpegBytes].
     *
     * @param apiKey the user's Gemini key (sanitised like [AiClient]'s;
     * never logged or stored here).
     * @param model model id, with or without the `models/` prefix;
     * blank falls back to [DEFAULT_MODEL]. Must be a vision-capable
     * model — a text-only one fails with an Arabic error.
     * @param jpegBytes JPEG in memory; not saved anywhere.
     * @param question the user's question in Egyptian Arabic; blank
     * falls back to «اوصف اللي قدامك باختصار».
     * @return [Result.success] with a short Egyptian reply ready to
     * speak, or [Result.failure] whose message is a user-facing Arabic
     * explanation. Cancellation is rethrown, never wrapped.
     */
    suspend fun describe(
        apiKey: String,
        model: String,
        jpegBytes: ByteArray,
        question: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val key = AiClient.sanitizeApiKey(apiKey)
        if (key.isEmpty()) {
            return@withContext failure(
                "لسه مفيش مفتاح Gemini. افتح الإعدادات وحط المفتاح عشان أقدر أشوف."
            )
        }
        if (jpegBytes.isEmpty()) {
            return@withContext failure("الصورة فاضية، مقدرتش ألقط حاجة. جرب تاني.")
        }
        if (jpegBytes.size > MAX_JPEG_BYTES) {
            return@withContext failure("الصورة كبيرة أوي على الإرسال، جرب من قريب أكتر.")
        }
        val modelId = model.trim().removePrefix("models/").trim()
            .ifBlank { DEFAULT_MODEL }
        if (!MODEL_NAME.matches(modelId)) {
            return@withContext failure("اسم نموذج Gemini مش مظبوط، راجعه من الإعدادات.")
        }
        val asked = question.trim().ifBlank { DEFAULT_QUESTION }
        // Shared cooldown with AiClient chat: a key/model that just
        // hit 429 (or was rejected) is not re-uploaded an image
        // every turn.
        if (AiClient.visionCooldownRemainingMs(key, modelId) > 0L) {
            return@withContext failure(
                "خلصت حد استخدام Gemini المؤقت، استنى شوية وجرب تاني."
            )
        }

        val body = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "انت كائني، روبوت صغير على مكتب صاحبك وعندك كاميرا. " +
                                "رد بالعامية المصرية القاهرية الطبيعية في جملة لتلات جمل قصيرة، " +
                                "من غير فصحى ومن غير تنسيق أو قوائم أو إيموجي. " +
                                "اوصف بس اللي باين فعلاً في الصورة ومتخترعش تفاصيل مش شايفها. " +
                                "لو طلب يقرا ورقة أو نص، اقرا المكتوب زي ما هو باختصار. " +
                                "لو الصورة ضلمة أو مهزوزة أو الحاجة مش واضحة، قول بصراحة إنك مش شايف كويس واطلب يقربها أو ينور."
                        )
                    )
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "image/jpeg")
                                            .put(
                                                "data",
                                                Base64.encodeToString(
                                                    jpegBytes,
                                                    Base64.NO_WRAP
                                                )
                                            )
                                    )
                                )
                                .put(JSONObject().put("text", asked))
                        )
                )
            )
            // No custom temperature, same as AiClient: newer Gemini
            // models may reject or ignore it.
            put(
                "generationConfig",
                JSONObject().put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            )
        }

        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"

        try {
            // Counted when Gemini actually responds (like every
            // other Gemini request) so Settings shows the real
            // burn, not attempts that never left the phone.
            val responseText = postJson(endpoint, key, body.toString()) {
                UsageCounter.record(UsageCounter.PROVIDER_GEMINI)
            }
            currentCoroutineContext().ensureActive()
            AiClient.noteVisionSuccess(key, modelId)
            parseReply(responseText)
        } catch (e: CancellationException) {
            throw e
        } catch (_: UnknownHostException) {
            failure("مفيش اتصال بالإنترنت دلوقتي، مقدرتش أشوف الصورة.")
        } catch (_: ConnectException) {
            failure("مفيش اتصال بالإنترنت دلوقتي، مقدرتش أشوف الصورة.")
        } catch (_: SocketTimeoutException) {
            failure("النموذج أخد وقت طويل في الرد على الصورة، جرب تاني.")
        } catch (e: HttpStatusException) {
            // 429/auth failures cool this key+model down for both
            // vision and chat instead of retrying every turn.
            AiClient.noteVisionHttpError(key, modelId, e.code, e.body)
            failure(mapHttpError(e.code, e.body))
        } catch (_: IOException) {
            failure("حصلت مشكلة في الاتصال وأنا ببعت الصورة، جرب تاني.")
        } catch (_: Exception) {
            failure("حصلت مشكلة وأنا ببص على الصورة، جرب تاني.")
        }
    }

    private fun failure(message: String): Result<String> =
        Result.failure(IllegalStateException(message))

    /** Extracts the spoken text, skipping internal thought parts. */
    private fun parseReply(responseText: String): Result<String> {
        val json = runCatching { JSONObject(responseText) }.getOrNull()
            ?: return failure("وصلني رد مش مفهوم من النموذج، جرب تاني.")
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val block = json.optJSONObject("promptFeedback")
                ?.optString("blockReason").orEmpty()
            return failure(
                if (block.isNotBlank()) {
                    "النموذج رفض يبص على الصورة دي ($block)."
                } else {
                    "النموذج ماردّش على الصورة، جرب تاني."
                }
            )
        }
        val first = candidates.optJSONObject(0)
            ?: return failure("النموذج ماردّش على الصورة، جرب تاني.")
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text").orEmpty()
                if (text.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(text)
                }
            }
        }
        val cleaned = AiClient.cleanForSpeech(sb.toString())
        if (cleaned.isBlank()) {
            val finish = first.optString("finishReason").orEmpty()
            return failure(
                if (finish.isNotBlank()) {
                    "النموذج رجّع رد فاضي على الصورة ($finish)، جرب نموذج تاني."
                } else {
                    "النموذج رجّع رد فاضي على الصورة، جرب تاني."
                }
            )
        }
        // A MAX_TOKENS finish still returns the partial text: for
        // reading a paper, most of it beats an error.
        return Result.success(cleaned)
    }

    private fun postJson(
        urlStr: String,
        apiKey: String,
        payload: String,
        onResponse: () -> Unit = {}
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        return try {
            conn.outputStream.use { os ->
                os.write(payload.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            val code = conn.responseCode
            onResponse()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { input ->
                AiClient.readCapped(input, MAX_RESPONSE_BYTES)
            }.orEmpty()
            if (code !in 200..299) throw HttpStatusException(code, text)
            text
        } finally {
            conn.disconnect()
        }
    }

    /** Arabic, speakable errors; the raw server body is never echoed. */
    private fun mapHttpError(code: Int, body: String): String = when (code) {
        400 -> if (
            body.contains("API key", ignoreCase = true) ||
            body.contains("API_KEY_INVALID", ignoreCase = true)
        ) {
            "مفتاح Gemini مش صحيح أو اتنسخ ناقص."
        } else {
            "طلب الصورة اترفض (400)، غالباً النموذج ده مش بيشوف صور أو الصورة مش سليمة."
        }
        401 -> "مفتاح Gemini مرفوض (401)، غالباً غلط أو اتنسخ ناقص."
        403 -> "مفتاح Gemini ملهوش صلاحية (403)، اتأكد إنه مفعّل ومتقيد صح."
        404 -> "نموذج Gemini ده مش موجود (404)، راجع اسمه من الإعدادات."
        413 -> "الصورة كبيرة أوي على النموذج (413)، جرب من قريب أكتر."
        429 -> "خلصت حد استخدام Gemini المؤقت (429)، استنى شوية وجرب تاني."
        in 500..599 -> "سيرفر Gemini عليه ضغط دلوقتي ($code)، جرب بعد لحظة."
        else -> "خطأ من سيرفر Gemini ($code) وأنا ببعت الصورة."
    }

    private class HttpStatusException(val code: Int, val body: String) :
        Exception("HTTP $code")
}
