package com.kaeni.assistant.ai
import com.kaeni.assistant.data.ModelVault

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
 * Qwen is out of the default path since 0.14.4: with any key
 * or MasryGPT downloaded it never answers (its file is kept);
 * it only speaks as the sole brain (no key, no MasryGPT). Download is ≈547 MB once (Wi-Fi strongly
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

    private const val MAX_TOKENS = 384
    private const val GENERATION_TIMEOUT_MS = 60_000L

    /** Grace for a running generation to finish before the other
     *  brain loads anyway (MediaPipe generation cannot be stopped). */
    private const val STOP_GRACE_MS = 10_000L

    private val downloadMutex = Mutex()

    /** Guards engine/generation state transitions; never held
     *  while generating, so delete/close can never hang on it. */
    private val stateLock = Any()

    /** Generation runs here, detached from the ask caller: a
     *  timeout/cancel returns to the caller while the native call
     *  finishes in the background instead of holding a mutex
     *  hostage (which used to hang deleteModel forever). */
    private val engineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @Volatile
    private var engine: LlmInference? = null

    /** The in-flight generation, if any. While it is active the
     *  engine must not be reused or closed. */
    @Volatile
    private var generationJob: Deferred<String?>? = null

    /** Close/delete asked for while generating: release the engine
     *  from the generation's completion handler instead. */
    @Volatile
    private var pendingRelease = false

    /** Bumped by [deleteModel]; an earlier download aborts instead
     *  of resurrecting the deleted model. */
    @Volatile
    private var downloadGeneration = 0L

    @Volatile
    private var activeDownload: HttpURLConnection? = null

    /** length+mtime stamp of a file whose SHA-256 already matched. */
    @Volatile
    private var verifiedStamp: String? = null

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_FILE_NAME)

    private fun partFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, PART_FILE_NAME)

    fun isDownloaded(context: Context): Boolean {
        val file = modelFile(context)
        return file.isFile && file.length() in MIN_MODEL_BYTES..MAX_MODEL_BYTES
    }

    /**
     * 64-bit CPU + enough RAM; checked before a 547 MB download.
     * x86_64 (the emulator flavour) counts: MediaPipe ships an
     * x86_64 .so, and refusing it blocked emulator acceptance
     * testing for no real reason. 32-bit ABIs stay refused.
     */
    fun deviceCanRun(context: Context): Boolean {
        val abis = Build.SUPPORTED_ABIS
        if (!abis.contains("arm64-v8a") && !abis.contains("x86_64")) return false
        val manager = context.getSystemService(ActivityManager::class.java)
            // Unknown RAM means refuse: never start a 547 MB
            // download on a guess.
            ?: return false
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
    ): Result<Unit> = try {
        ModelVault.withSingleDownload {
            // External vault first: a reinstall restores locally,
            // zero network, instead of re-downloading.
            ModelVault.importOne(context, ModelVault.spec("small"))
            val result = downloadInternal(context, onProgress)
            if (result.isSuccess) {
                ModelVault.exportOne(context, ModelVault.spec("small"))
            }
            result
        }
    } catch (e: IllegalStateException) {
        Result.failure(e)
    }

    private suspend fun downloadInternal(
        context: Context,
        onProgress: (Float) -> Unit
    ): Result<Unit> {
        // Capture before queueing on the mutex: a delete pressed
        // while this download waits must still abort it.
        val generation = downloadGeneration
        return downloadMutex.withLock {
        fun deletedMidDownload(): Boolean =
            generation != downloadGeneration
        withContext(Dispatchers.IO) {
            if (isDownloaded(context)) {
                return@withContext Result.success(Unit)
            }
            if (!deviceCanRun(context)) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "الموبايل ده مش هيشغل المخ الأوفلاين بمعقولية " +
                            "(محتاج معالج ٦٤ بت ورام أكبر)، فمش هنزّل ٥٤٧ ميجا على الفاضي."
                    )
                )
            }
            val part = partFile(context)
            var connection: HttpURLConnection? = null
            // Cancelling the caller disconnects the socket so a
            // blocked read stops now, not at the read timeout.
            val downloadJob = currentCoroutineContext()[Job]
            val cancelHandle = downloadJob?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    try {
                        connection?.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            }
            try {
                var existing = if (part.isFile) part.length() else 0L
                if (existing > MAX_MODEL_BYTES) {
                    part.delete()
                    existing = 0L
                }
                connection = (URL(MODEL_URL).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Kaeni-Android")
                    if (existing > 0L) {
                        setRequestProperty("Range", "bytes=$existing-")
                    }
                }
                activeDownload = connection
                if (deletedMidDownload()) {
                    part.delete()
                    return@withContext Result.failure(
                        IllegalStateException("اتمسح أثناء التحميل.")
                    )
                }
                val code = connection.responseCode
                if (code == 416) {
                    // The .part may already be the whole file:
                    // verify it instead of failing on 416 forever.
                    if (existing in MIN_MODEL_BYTES..MAX_MODEL_BYTES &&
                        sha256(part) { downloadJob?.isActive != true }.equals(MODEL_SHA256, ignoreCase = true)
                    ) {
                        if (deletedMidDownload()) {
                            part.delete()
                            return@withContext Result.failure(
                                IllegalStateException("اتمسح أثناء التحميل.")
                            )
                        }
                        acceptPart(context, part)
                        onProgress(1f)
                        return@withContext Result.success(Unit)
                    }
                    part.delete()
                    return@withContext Result.failure(
                        IllegalStateException(
                            "التحميل القديم مكانش سليم فاتمسح، دوس تحميل تاني."
                        )
                    )
                }
                val append = existing > 0L &&
                    code == HttpURLConnection.HTTP_PARTIAL
                if (code != HttpURLConnection.HTTP_OK && !append) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "السيرفر رد بـ $code، جرب تاني على واي فاي ثابت."
                        )
                    )
                }
                if (ModelVault.rangeDecision(existing, code) ==
                    ModelVault.RangeDecision.KEEP_PART_AND_FAIL
                ) {
                    // Server ignored the resume: keep the partial
                    // bytes instead of truncating and re-downloading
                    // everything from zero.
                    return@withContext Result.failure(
                        IllegalStateException(
                            "السيرفر ما كملش من مكان ما وقفنا، فحفظت اللي نزل " +
                                "وما بدأتش من الصفر. دوس تحميل تاني."
                        )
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
                            currentCoroutineContext().ensureActive()
                            if (deletedMidDownload()) {
                                throw IllegalStateException(
                                    "اتمسح أثناء التحميل."
                                )
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (downloaded + read > MAX_MODEL_BYTES) {
                                // Hard cap while streaming.
                                part.delete()
                                return@withContext Result.failure(
                                    IllegalStateException(
                                        "الملف اللي نزل مش سليم فاتمسح، حمّله تاني."
                                    )
                                )
                            }
                            output.write(buffer, 0, read)
                            downloaded += read
                            val progress =
                                (downloaded.toFloat() / total.toFloat())
                                    .coerceIn(0f, 1f)
                            if (progress - lastReported >= 0.005f ||
                                progress >= 1f
                            ) {
                                lastReported = progress
                                onProgress(progress)
                            }
                        }
                        output.flush()
                    }
                }

                if (deletedMidDownload()) {
                    part.delete()
                    return@withContext Result.failure(
                        IllegalStateException("اتمسح أثناء التحميل.")
                    )
                }
                if (part.length() !in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "التحميل وقف قبل ما يكمل، دوس تحميل تاني وهيكمل من مكانه."
                        )
                    )
                }
                val digest = sha256(part) {
                    downloadJob?.isActive != true
                }
                if (!digest.equals(MODEL_SHA256, ignoreCase = true)) {
                    part.delete()
                    return@withContext Result.failure(
                        IllegalStateException(
                            "الملف اللي نزل مش سليم (البصمة مش مطابقة) فاتمسح، حمّله تاني."
                        )
                    )
                }
                acceptPart(context, part)
                onProgress(1f)
                Result.success(Unit)
            } catch (e: CancellationException) {
                // Keep the .part file: the next attempt resumes.
                throw e
            } catch (e: Throwable) {
                if (deletedMidDownload()) part.delete()
                Result.failure(
                    IllegalStateException(
                        "التحميل وقف: ${e.localizedMessage ?: "مشكلة نت"}. " +
                            "اللي نزل محفوظ، دوس تحميل تاني وهيكمل من مكانه."
                    )
                )
            } finally {
                cancelHandle?.dispose()
                if (activeDownload === connection) activeDownload = null
                try {
                    connection?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
        }
    }

    private fun acceptPart(context: Context, part: File) {
        val target = modelFile(context)
        synchronized(stateLock) {
            if (generationJob?.isActive == true) {
                pendingRelease = true
            } else {
                closeEngineLocked()
            }
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        verifiedStamp = stampOf(target)
    }

    private fun stampOf(file: File): String =
        "${file.length()}:${file.lastModified()}"

    suspend fun deleteModel(context: Context) {
        // Stop any in-flight download first so it cannot resurrect
        // the model after this delete, then wait for it to unwind
        // (disconnect + generation check make that prompt).
        downloadGeneration++
        try {
            activeDownload?.disconnect()
        } catch (_: Throwable) {
        }
        downloadMutex.withLock {
            synchronized(stateLock) {
                if (generationJob?.isActive == true) {
                    // Never free the engine under a running native
                    // generation, and never hang waiting for one:
                    // release it when the generation completes.
                    // Deleting the mmap'd file itself is safe.
                    pendingRelease = true
                } else {
                    closeEngineLocked()
                }
            }
            verifiedStamp = null
            try {
                modelFile(context).delete()
                partFile(context).delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        synchronized(stateLock) {
            if (generationJob?.isActive == true) {
                pendingRelease = true
            } else {
                closeEngineLocked()
            }
        }
    }

    /**
     * Close before the other brain loads (RAM). Waits a bounded
     * grace for a running generation — MediaPipe generation cannot
     * be stopped — then defers the release to its completion
     * handler rather than freeing under it or hanging forever.
     */
    internal suspend fun closeAndWait() {
        val job = synchronized(stateLock) { generationJob }
        if (job?.isActive == true) {
            withTimeoutOrNull(STOP_GRACE_MS) {
                try {
                    job.await()
                } catch (_: Throwable) {
                }
            }
        }
        close()
    }

    /** Caller must hold [stateLock] (or be the generation itself). */
    private fun closeEngineLocked() {
        try {
            engine?.close()
        } catch (_: Throwable) {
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
        // No toggle check here: NoKeyRouting decides. With no API key
        // a downloaded brain must answer even if a toggle was left off.
        if (!isDownloaded(context) || !deviceCanRun(context)) return null
        // One on-device engine at a time: close the Masry engine
        // before loading this one, under the shared gate so a
        // racing Masry ask cannot load alongside.
        return NoKeyRouting.engineGate.withLock {
            MasryBrain.closeAndWait()
            // A previous native generation may still be finishing
            // after its caller timed out: wait briefly for it
            // instead of failing this ask instantly (zombie guard).
            val previous = synchronized(stateLock) { generationJob }
            if (previous?.isActive == true) {
                withTimeoutOrNull(10_000L) { previous.join() }
            }
            val deferred = synchronized(stateLock) {
                if (generationJob?.isActive == true) {
                    // A previous generation is still running in
                    // native code (its caller timed out or was
                    // cancelled). Do not queue behind it or reuse
                    // the engine concurrently: answer null now.
                    null
                } else {
                    pendingRelease = false
                    engineScope.async {
                        runGeneration(context, history, userPrompt)
                    }.also { job ->
                        generationJob = job
                        job.invokeOnCompletion {
                            synchronized(stateLock) {
                                if (generationJob === job) {
                                    generationJob = null
                                }
                                if (pendingRelease) {
                                    pendingRelease = false
                                    closeEngineLocked()
                                }
                            }
                        }
                    }
                }
            } ?: return@withLock null
            // Timeout/cancel only abandons the wait; the native
            // generation finishes detached and the busy guard
            // above keeps the engine exclusive until it does.
            withTimeoutOrNull(GENERATION_TIMEOUT_MS) { deferred.await() }
        }
    }

    /** Blocking native work; runs on [engineScope] (Default). */
    private fun runGeneration(
        context: Context,
        history: List<ChatMessage>,
        userPrompt: String
    ): String? {
        var createdHere = false
        var engineCreated = false
        return try {
            val existing = synchronized(stateLock) { engine }
            if (existing == null) createdHere = true
            val llm = existing ?: createEngine(context).also {
                engineCreated = true
                synchronized(stateLock) { engine = it }
            }
            val session = LlmInferenceSession.createFromOptions(
                llm,
                LlmInferenceSession.LlmInferenceSessionOptions.builder()
                    .setTopK(40)
                    .setTopP(0.95f)
                    .setTemperature(0.7f)
                    .build()
            )
            try {
                session.addQueryChunk(buildPrompt(history, userPrompt))
                cleanReply(session.generateResponse())
            } finally {
                try {
                    session.close()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            // Includes native Errors. A failed engine is not
            // retried in-place: drop it so the next attempt starts
            // clean, and let the other brains answer this one.
            synchronized(stateLock) { closeEngineLocked() }
            if (createdHere && !engineCreated) {
                verifyModelOrDelete(context)
            }
            null
        }
    }

    /**
     * Engine creation just failed. A same-size corrupt file would
     * pass [isDownloaded] forever, so verify the hash on this
     * failure path: mismatch deletes the file (Settings then
     * offers a fresh download); a match means the runtime/device
     * is at fault and the model stays.
     */
    private fun verifyModelOrDelete(context: Context) {
        val file = modelFile(context)
        if (!file.isFile) return
        if (verifiedStamp == stampOf(file)) return
        val ok = try {
            sha256(file).equals(MODEL_SHA256, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            verifiedStamp = stampOf(file)
        } else {
            verifiedStamp = null
            try {
                file.delete()
            } catch (_: Throwable) {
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
        val memory = listOf(
            MemoryStore.promptSnippet(maxChars = 160),
            com.kaeni.assistant.data.StructuredMemory
                .promptSnippet(userPrompt, maxChars = 160)
        ).filter { it.isNotBlank() }.distinct().joinToString(" ")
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

    private fun normalize(raw: String): String = com.kaeni.assistant.util.ArabicText.normalize(raw)

    private fun sha256(
        file: File,
        shouldAbort: () -> Boolean = { false }
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (shouldAbort()) throw CancellationException()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}