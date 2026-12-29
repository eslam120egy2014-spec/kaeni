package com.kaeni.assistant.ai

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.model.ChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * The small offline brain for everyday talk.
 *
 * Model choice, honestly: Qwen2.5-0.5B-Instruct, 8-bit MediaPipe
 * `.task` build from litert-community (Apache-2.0, public download,
 * no account or licence gate). It is the smallest model found that
 * (a) understands Arabic reasonably, (b) downloads anonymously in
 * one file, and (c) runs through a maintained-enough Android
 * runtime (MediaPipe LLM Inference, CPU backend) without forcing a
 * Kotlin/AGP upgrade on the whole app. Smaller options exist on
 * paper (Gemma 3 270M ≈ 304 MB) but its official download is
 * licence-gated and its Arabic chat is weaker; int4 Qwen builds
 * (≈265–360 MB) need LiteRT-LM, whose current releases require a
 * newer Kotlin than this project uses.
 *
 * The truth about quality: a 0.5B model on the phone is much
 * weaker than the free online brains — Egyptian dialect is
 * approximate and sometimes formal or broken, reasoning is shallow,
 * and it can state wrong things confidently. That is why routing
 * sends only short everyday talk here and keeps hard questions on
 * the free online keys. Download is ≈547 MB once (Wi-Fi strongly
 * recommended), stored in private app storage, verified by
 * SHA-256, deletable from Settings. Inference needs roughly
 * 1–1.5 GB of free RAM while answering and a 64-bit (arm64) phone;
 * on the Redmi Note 15 class of hardware expect seconds, not
 * instant, especially the first answer after opening Kaeni.
 */
object OfflineBrain {

    const val MODEL_DISPLAY_NAME = "Qwen2.5 0.5B (عربي/متعدد اللغات)"
    const val MODEL_SIZE_LABEL = "حوالي ٥٤٧ ميجا"
    private const val MODEL_URL =
        "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/" +
            "resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task" +
            "?download=true"
    private const val MODEL_SHA256 =
        "e608953f169aeb1bd7b9155fec2559825e08453fc209b84eda3a781ed0452fd2"
    private const val MODEL_FILE_NAME = "qwen2.5-0.5b-instruct-q8.task"
    private const val PART_FILE_NAME = "$MODEL_FILE_NAME.part"

    /** Plausible size band; the SHA-256 is the real check. */
    private const val MIN_MODEL_BYTES = 500_000_000L
    private const val MAX_MODEL_BYTES = 600_000_000L

    private const val MAX_TOKENS = 1024
    private const val GENERATION_TIMEOUT_MS = 60_000L

    private val mutex = Mutex()

    @Volatile
    private var engine: LlmInference? = null

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_FILE_NAME)

    private fun partFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, PART_FILE_NAME)

    fun isDownloaded(context: Context): Boolean {
        val file = modelFile(context)
        return file.isFile && file.length() in MIN_MODEL_BYTES..MAX_MODEL_BYTES
    }

    /** 64-bit ARM + enough RAM; checked before a 547 MB download. */
    fun deviceCanRun(context: Context): Boolean {
        if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) return false
        val manager = context.getSystemService(ActivityManager::class.java)
            ?: return true
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        // Total RAM, not momentary free RAM: below ~3.5 GB the model
        // plus Kaeni's voice/wake engines will fight and get killed.
        return info.totalMem >= 3_500_000_000L
    }

    /**
     * Download once, resumable: an interrupted download keeps its
     * .part file and the next attempt continues with a Range
     * request. The finished file is only accepted after its
     * SHA-256 matches; a corrupt download is deleted, never run.
     */
    suspend fun download(
        context: Context,
        onProgress: (Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (isDownloaded(context)) return@withContext Result.success(Unit)
        if (!deviceCanRun(context)) {
            return@withContext Result.failure(
                IllegalStateException(
                    "الموبايل ده مش هيشغل المخ الأوفلاين بمعقولية " +
                        "(محتاج معالج ٦٤ بت ورام أكبر)، فمش هنزّل ٥٤٧ ميجا على الفاضي."
                )
            )
        }
        val part = partFile(context)
        try {
            var existing = if (part.isFile) part.length() else 0L
            if (existing > MAX_MODEL_BYTES) {
                part.delete()
                existing = 0L
            }
            val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Kaeni-Android")
                if (existing > 0L) {
                    setRequestProperty("Range", "bytes=$existing-")
                }
            }
            val code = connection.responseCode
            val append = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !append) {
                connection.disconnect()
                return@withContext Result.failure(
                    IllegalStateException("السيرفر رد بـ $code، جرب تاني على واي فاي ثابت.")
                )
            }
            if (!append) existing = 0L
            val total = if (connection.contentLengthLong > 0L) {
                existing + connection.contentLengthLong
            } else {
                547_000_000L
            }
            connection.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var downloaded = existing
                    var lastReported = -1f
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val progress = (downloaded.toFloat() / total.toFloat())
                            .coerceIn(0f, 1f)
                        if (progress - lastReported >= 0.005f || progress >= 1f) {
                            lastReported = progress
                            onProgress(progress)
                        }
                    }
                    output.flush()
                }
            }
            connection.disconnect()

            if (part.length() !in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "التحميل وقف قبل ما يكمل، دوس تحميل تاني وهيكمل من مكانه."
                    )
                )
            }
            val digest = sha256(part)
            if (!digest.equals(MODEL_SHA256, ignoreCase = true)) {
                part.delete()
                return@withContext Result.failure(
                    IllegalStateException(
                        "الملف اللي نزل مش سليم (البصمة مش مطابقة) فاتمسح، حمّله تاني."
                    )
                )
            }
            val target = modelFile(context)
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            onProgress(1f)
            Result.success(Unit)
        } catch (e: Exception) {
            // Keep the .part file: the next attempt resumes.
            Result.failure(
                IllegalStateException(
                    "التحميل وقف: ${e.localizedMessage ?: "مشكلة نت"}. " +
                        "اللي نزل محفوظ، دوس تحميل تاني وهيكمل من مكانه."
                )
            )
        }
    }

    suspend fun deleteModel(context: Context) {
        mutex.withLock {
            closeEngineLocked()
            try {
                modelFile(context).delete()
                partFile(context).delete()
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        // Best-effort from service teardown; generation holds the
        // mutex, so only close when nothing is running.
        if (mutex.tryLock()) {
            try {
                closeEngineLocked()
            } finally {
                mutex.unlock()
            }
        }
    }

    private fun closeEngineLocked() {
        try {
            engine?.close()
        } catch (_: Exception) {
        }
        engine = null
    }

    /**
     * Answer one everyday utterance fully on-device, or null when
     * the model is missing/disabled/fails/times out so the caller
     * can fall back to the free online brains.
     */
    suspend fun ask(
        context: Context,
        history: List<ChatMessage>,
        userPrompt: String
    ): String? {
        if (!AssistantPrefs.offlineBrainEnabled) return null
        if (!isDownloaded(context) || !deviceCanRun(context)) return null
        return withTimeoutOrNull(GENERATION_TIMEOUT_MS) {
            mutex.withLock {
                withContext(Dispatchers.Default) {
                    try {
                        val llm = engine ?: createEngine(context).also { engine = it }
                        val session = LlmInferenceSession.createFromOptions(
                            llm,
                            LlmInferenceSession.LlmInferenceSessionOptions.builder()
                                .setTopK(40)
                                .setTopP(0.95f)
                                .setTemperature(0.7f)
                                .build()
                        )
                        try {
                            val raw = session.generateResponse(
                                buildPrompt(history, userPrompt)
                            )
                            cleanReply(raw)
                        } finally {
                            try {
                                session.close()
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                        // A failed engine is not retried in-place: drop
                        // it so the next attempt starts clean, and let
                        // the online brains answer this one.
                        closeEngineLocked()
                        null
                    }
                }
            }
        }
    }

    private fun createEngine(context: Context): LlmInference {
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile(context).absolutePath)
            .setMaxTokens(MAX_TOKENS)
            // CPU on purpose: the GPU delegate is the crash-prone
            // path on mid-range Mali/Adreno phones, and a native
            // crash cannot be caught. CPU is slower but stable.
            .setPreferredBackend(LlmInference.Backend.CPU)
            .build()
        return LlmInference.createFromOptions(context.applicationContext, options)
    }

    private fun buildPrompt(history: List<ChatMessage>, userPrompt: String): String {
        val memory = MemoryStore.promptSnippet(maxChars = 220)
        val system = buildString {
            append(
                "أنت «كائني»، مساعد صوتي صغير ودود. رد دايماً بالعامية " +
                    "المصرية البسيطة، جملة أو اتنين بالكتير، من غير " +
                    "نجوم ولا هاشتاج ولا إيموجي ولا قوائم. لو مش عارف " +
                    "قول مش عارف بصراحة ومتخترعش معلومة."
            )
            if (memory.isNotBlank()) append(" ").append(memory)
        }
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
        // Only the last exchange: the small model's context and
        // speed both punish long history.
        for (message in history.takeLast(2)) {
            val role = if (message.role == "assistant") "assistant" else "user"
            sb.append("<|im_start|>").append(role).append('\n')
                .append(message.content.take(160)).append("<|im_end|>\n")
        }
        sb.append("<|im_start|>user\n")
            .append(userPrompt.trim().take(400))
            .append("<|im_end|>\n<|im_start|>assistant\n")
        return sb.toString()
    }

    private fun cleanReply(raw: String?): String? {
        var text = raw.orEmpty()
            .substringBefore("<|im_end|>")
            .substringBefore("<|im_start|>")
            .replace(Regex("[*#`_>]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return null
        // Spoken reply: keep at most two sentences / ~320 chars.
        val sentences = text.split(Regex("(?<=[.!؟?])\\s+"))
            .filter { it.isNotBlank() }
        if (sentences.size > 2) {
            text = sentences.take(2).joinToString(" ")
        }
        if (text.length > 320) {
            text = text.take(320).substringBeforeLast(' ').trim() + "."
        }
        return text.ifBlank { null }
    }

    /**
     * Routing rule: short everyday talk goes to the offline brain;
     * anything that needs real thinking, current facts, writing,
     * code, comparison or a plan stays on the free online keys
     * first (the 0.5B model would only embarrass itself there).
     */
    fun isHardQuestion(rawText: String): Boolean {
        val text = normalize(rawText)
        if (text.isBlank()) return false
        val words = text.split(" ").filter { it.isNotBlank() }
        if (words.size > 28 || text.length > 200) return true
        return HARD_MARKERS.any { text.contains(it) }
    }

    private val HARD_MARKERS = listOf(
        "اشرح", "شرح", "ليه", "لماذا", "ازاي اعمل", "ازاي ابدا",
        "خطه", "قارن", "مقارنه", "اكتب", "ترجم", "ترجمه", "كود",
        "برمجه", "برنامج", "حلل", "تحليل", "لخص", "ملخص", "مقال",
        "ابحث", "دور علي", "اخبار", "سعر", "الطقس", "الجو",
        "فتوي", "حكم شرعي", "دكتور", "علاج", "قانون", "محامي",
        "استثمار", "مشروع", "تسويق", "اعلان", "قرار", "اختار بين",
        "ايه الفرق", "الفرق بين", "معني كلمه", "يعني ايه"
    )

    private fun normalize(raw: String): String = raw
        .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ى', 'ي')
        .replace('ة', 'ه')
        .replace('ئ', 'ي')
        .replace('ؤ', 'و')
        .replace(Regex("[؟?!.،,؛:]"), " ")
        .replace(Regex("\\s+"), " ")
        .lowercase(Locale.getDefault())
        .trim()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
