package com.kaeni.assistant.ai

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.nehuatl.llamacpp.LlamaAndroid
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The optional Egyptian offline brain, next to (not instead of)
 * [OfflineBrain].
 *
 * Model: MasryGPT-Chat-1.5B — Qwen2.5-1.5B-Instruct fine-tuned for
 * Egyptian Arabic by Islam-ALnashar (Apache-2.0, same licence as the
 * Qwen base). The upstream repo
 * (huggingface.co/Islam-ALnashar/MasryGPT-Chat-1.5B, which the older
 * ISLAM-PO/... name redirects to) ships only a 3.09 GB safetensors
 * file and its README still lists GGUF conversion as a TODO, so the
 * GGUF used here is the community quantisation by mradermacher
 * (huggingface.co/mradermacher/MasryGPT-Chat-1.5B-GGUF, Apache-2.0,
 * base_model pointing at the upstream repo). Q4_K_M was verified
 * against the Hugging Face API on 2026-12-29: 986,049,280 bytes,
 * LFS SHA-256 below. The download URL pins the exact repo revision
 * so the pinned hash can never drift under us.
 *
 * Runtime: io.github.ljcamargo:llamacpp-kotlin (llama.cpp JNI, MIT
 * wrapper / Apache-2.0 in its POM), used through its lower-level
 * [LlamaAndroid] API because the friendlier LlamaHelper.predict()
 * exposes no n_predict/temperature/stop parameters — generation
 * would run until EOS or a full context. Here generation is capped
 * (n_predict cap, EOS, timeout + native stop).
 *
 * Honest limits: this is a 1.5B model, roughly 3x the compute of the
 * 0.5B [OfflineBrain]. Expect a few seconds to load (mmap, warm page
 * cache) and on the order of 5–15 tokens/sec on a Redmi Note 15
 * class phone, so a one/two-sentence Arabic reply typically takes
 * several seconds and sustained chatting will warm the phone and
 * drain battery noticeably. RAM: the mmap'd weights are ~0.99 GB of
 * file-backed pages plus KV/compute buffers; budget roughly
 * 1.3–1.8 GB of process footprint while answering. Do NOT keep this
 * engine and the MediaPipe engine alive at the same time on a 6–8 GB
 * phone — call [close] on one before using the other. Quality:
 * Egyptian dialect is the whole point and should be far better than
 * the 0.5B, but it is still a small model: shallow reasoning, can
 * state wrong things confidently. Short everyday talk only.
 *
 * Nothing here is wired into routing or Settings yet; the integrator
 * decides when to offer the download and when to ask this brain.
 * [ask] therefore does not check any preference flag.
 */
object MasryBrain {

    const val MODEL_DISPLAY_NAME = "MasryGPT مصري 1.5B (عامية مصرية)"
    const val MODEL_SIZE_LABEL = "حوالي ٩٨٦ ميجا"

    /** Exact byte size of the Q4_K_M GGUF (HF API, 2026-12-29). */
    const val MODEL_BYTES = 986_049_280L

    /** LFS SHA-256 of the Q4_K_M GGUF (HF API, 2026-12-29). */
    const val MODEL_SHA256 =
        "69fd9b27171cfea3f8f3001f6645c59c97b52e86d02e3ce80d80263c7d8af752"

    /**
     * Pinned to repo revision f4344baaddebf7b81f6add0c233dafbcb8cc1278
     * of mradermacher/MasryGPT-Chat-1.5B-GGUF so [MODEL_SHA256] stays
     * valid even if that repo is re-quantised later.
     */
    const val MODEL_URL =
        "https://huggingface.co/mradermacher/MasryGPT-Chat-1.5B-GGUF/" +
            "resolve/f4344baaddebf7b81f6add0c233dafbcb8cc1278/" +
            "MasryGPT-Chat-1.5B.Q4_K_M.gguf?download=true"

    private const val MODEL_FILE_NAME = "masrygpt-chat-1.5b-q4_k_m.gguf"
    private const val PART_FILE_NAME = "$MODEL_FILE_NAME.part"

    /** Spare room demanded on top of the download itself. */
    private const val FREE_SPACE_MARGIN_BYTES = 200_000_000L

    private const val CONTEXT_TOKENS = 1024
    private const val MAX_PREDICT_TOKENS = 110
    private const val THREADS = 4
    private const val LOAD_TIMEOUT_MS = 60_000L
    private const val GENERATION_TIMEOUT_MS = 90_000L

    /** Grace for native code to honour a stop before we give up on it. */
    private const val STOP_GRACE_MS = 15_000L

    private val mutex = Mutex()

    /** Fire-and-forget native stops from non-suspend callers. */
    private val stopScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private class Engine(val android: LlamaAndroid, val contextId: Int) {
        /**
         * Where streamed tokens go. The library registers its token
         * callback once, at startEngine time, and its native
         * doCompletion returns an EMPTY map (verified in the
         * library's jni.cpp) — the callback is the only way reply
         * text ever reaches Kotlin. [generate] installs a sink for
         * the duration of one completion and clears it afterwards;
         * generations are serialised by [mutex], so one sink is safe.
         */
        @Volatile
        var tokenSink: ((String) -> Unit)? = null
    }

    @Volatile
    private var engine: Engine? = null

    /**
     * True after native code ignored a stop/timeout. The engine is
     * then leaked on purpose: freeing a llama context while its
     * completion thread is still inside it is a use-after-free crash,
     * which is worse than losing the RAM until process death. [ask]
     * returns null while broken; only a process restart recovers.
     */
    @Volatile
    private var engineBroken = false

    @Volatile
    private var predicting = false

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_FILE_NAME)

    private fun partFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, PART_FILE_NAME)

    fun isDownloaded(context: Context): Boolean {
        val file = modelFile(context)
        return file.isFile && file.length() == MODEL_BYTES
    }

    /**
     * 64-bit ARM + enough total RAM; checked before a ~986 MB
     * download. 32-bit phones are refused outright: a 1.5B model in a
     * 32-bit process has no address space to live in, whatever the
     * runtime's armeabi-v7a build claims.
     */
    fun deviceCanRun(context: Context): Boolean {
        if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) return false
        val manager = context.getSystemService(ActivityManager::class.java)
            ?: return false
        if (manager.isLowRamDevice) return false
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        // Total RAM, not momentary free RAM. Below ~5 GB (i.e. under
        // the 6 GB device class) the mmap'd weights plus Kaeni's
        // voice/wake engines will fight and get killed.
        return info.totalMem >= 5_000_000_000L
    }

    /**
     * Download once, resumable: an interrupted download keeps its
     * .part file and the next attempt continues with a Range
     * request. The finished file is only accepted after its exact
     * size and SHA-256 match; a corrupt download is deleted, never
     * run.
     */
    suspend fun download(
        context: Context,
        onProgress: (Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (isDownloaded(context)) return@withContext Result.success(Unit)
        if (!deviceCanRun(context)) {
            return@withContext Result.failure(
                IllegalStateException(
                    "الموبايل ده مش هيشغل المخ المصري بمعقولية " +
                        "(محتاج معالج ٦٤ بت ورام ٦ جيجا على الأقل)، " +
                        "فمش هنزّل حوالي ٩٨٦ ميجا على الفاضي."
                )
            )
        }
        val part = partFile(context)
        try {
            var existing = if (part.isFile) part.length() else 0L
            if (existing >= MODEL_BYTES) {
                part.delete()
                existing = 0L
            }
            val available = StatFs(context.filesDir.absolutePath).availableBytes
            if (available < (MODEL_BYTES - existing) + FREE_SPACE_MARGIN_BYTES) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "المساحة الفاضية مش كفاية للمخ المصري " +
                            "(محتاج حوالي ٩٨٦ ميجا ومساحة زيادة)، فضّي مساحة الأول."
                    )
                )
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
                        if (downloaded > MODEL_BYTES) break
                        val progress = (downloaded.toFloat() / MODEL_BYTES.toFloat())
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

            if (part.length() != MODEL_BYTES) {
                if (part.length() > MODEL_BYTES) part.delete()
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
        } catch (e: CancellationException) {
            // Keep the .part file: the next attempt resumes.
            throw e
        } catch (e: Exception) {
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
            stopAndReleaseLocked()
            try {
                // Deleting an mmap'd file is safe on Linux (the inode
                // lives until unmapped), so this is fine even if a
                // broken engine still holds it.
                modelFile(context).delete()
                partFile(context).delete()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Best-effort release from service teardown. If a generation is
     * running, ask native code to stop and let the [ask] call that
     * owns it do the releasing — freeing the context from here while
     * its thread is inside llama.cpp would crash the process.
     */
    fun close() {
        val current = engine ?: return
        if (predicting) {
            stopScope.launch {
                try {
                    current.android.stopCompletion(current.contextId)
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (mutex.tryLock()) {
            try {
                releaseLocked()
            } finally {
                mutex.unlock()
            }
        }
    }

    private fun releaseLocked() {
        val current = engine ?: return
        engine = null
        if (engineBroken) return // leaked on purpose, see engineBroken
        try {
            current.android.releaseContext(current.contextId)
        } catch (_: Throwable) {
            // releaseContext dereferences its map with !! in the
            // library; a double release must not take Kaeni down.
        }
    }

    /** Stop any generation, wait for native code to leave, release. */
    private suspend fun stopAndReleaseLocked() {
        val current = engine ?: return
        if (predicting && !engineBroken) {
            try {
                current.android.stopCompletion(current.contextId)
            } catch (_: Throwable) {
            }
            val deadline = System.currentTimeMillis() + STOP_GRACE_MS
            while (predicting && System.currentTimeMillis() < deadline) {
                delay(100)
            }
            if (predicting) engineBroken = true
        }
        releaseLocked()
    }

    /**
     * Answer one everyday utterance fully on-device, or null when the
     * model is missing, the device cannot run it, or generation
     * fails/times out, so the caller can fall back to [OfflineBrain]
     * or the free online brains. Never throws for model problems;
     * only caller cancellation propagates (after stopping native
     * generation).
     */
    suspend fun ask(
        context: Context,
        history: List<ChatMessage>,
        userPrompt: String
    ): String? {
        if (engineBroken) return null
        if (!isDownloaded(context) || !deviceCanRun(context)) return null
        return mutex.withLock {
            if (engineBroken) return@withLock null
            try {
                val current = engine ?: loadEngine(context)?.also { engine = it }
                    ?: return@withLock null
                generate(current, buildPrompt(history, userPrompt))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Includes UnsatisfiedLinkError / NoSuchMethodError
                // from the native library: drop the engine so the
                // next attempt starts clean, never crash the service.
                if (!predicting) releaseLocked()
                null
            }
        }
    }

    /**
     * Load the GGUF via mmap of the private file. Blocking native
     * call, so it runs on IO with a timeout; a load that ignores the
     * timeout marks the engine broken instead of being freed under
     * its own thread.
     */
    private suspend fun loadEngine(context: Context): Engine? {
        val appContext = context.applicationContext
        val file = modelFile(appContext)
        return supervisorScope {
            val deferred = async(Dispatchers.IO) {
                val android = LlamaAndroid(appContext.contentResolver)
                val uri = Uri.fromFile(file)
                val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
                    ?: return@async null
                // detachFd hands ownership to native code, exactly as
                // the library's own LlamaHelper does.
                val fd = pfd.detachFd()
                // Engine is created after startEngine returns its id,
                // but the token callback must be registered with
                // startEngine itself; route through a holder that
                // generate() fills in via Engine.tokenSink.
                var created: Engine? = null
                val result = android.startEngine(
                    mapOf(
                        "model" to uri.toString(),
                        "model_fd" to fd,
                        // mmap: weights stay file-backed pages instead
                        // of a second ~1 GB heap copy. Internal
                        // storage is the path mmap is good at.
                        "use_mmap" to true,
                        "use_mlock" to false,
                        "n_ctx" to CONTEXT_TOKENS,
                        "n_batch" to 256,
                        "n_threads" to THREADS,
                        "n_gpu_layers" to 0,
                        "embedding" to false,
                        "vocab_only" to false,
                        "lora" to "",
                        "lora_scaled" to 1.0,
                        "rope_freq_base" to 0.0,
                        "rope_freq_scale" to 0.0
                    )
                ) { token -> created?.tokenSink?.invoke(token) }
                val id = (result?.get("contextId") as? Number)?.toInt()
                    ?: return@async null
                Engine(android, id).also { created = it }
            }
            try {
                withTimeout(LOAD_TIMEOUT_MS) { deferred.await() }
            } catch (e: CancellationException) {
                // Caller gone or load timed out: native load may still
                // finish and leak a context we can no longer reach.
                // Mark broken so we never stack a second 1.5B engine
                // on top of an orphaned one.
                engineBroken = true
                if (e is kotlinx.coroutines.TimeoutCancellationException) null else throw e
            } catch (e: Throwable) {
                // A linkage error (missing .so variant, stdlib skew)
                // will fail identically on every retry; stop trying
                // instead of re-attempting a 1.5B load per utterance.
                if (e is Error) engineBroken = true
                null
            }
        }
    }

    private suspend fun generate(current: Engine, prompt: String): String? {
        // Tokens arrive on the completion thread through the sink;
        // launchCompletion only returns after the last token, so
        // reading the builder after await() is safe.
        val text = StringBuilder()
        current.tokenSink = { token -> text.append(token) }
        return supervisorScope {
            predicting = true
            val deferred = async(Dispatchers.Default) {
                try {
                    current.android.launchCompletion(
                        current.contextId,
                        mapOf(
                            "prompt" to prompt,
                            "emit_partial_completion" to true,
                            "n_predict" to MAX_PREDICT_TOKENS,
                            "temperature" to 0.6,
                            "top_k" to 40,
                            "top_p" to 0.9,
                            "penalty_repeat" to 1.1
                            // No "stop" list: the library's jni.cpp
                            // accepts the parameter and ignores it.
                            // EOS (<|im_end|>) + n_predict are the
                            // real brakes, plus the timeout below.
                        )
                    )
                } finally {
                    predicting = false
                }
            }
            try {
                withTimeout(GENERATION_TIMEOUT_MS) { deferred.await() }
                cleanReply(text.toString())
            } catch (e: CancellationException) {
                // Timeout or caller cancellation: stop native
                // generation and wait for its thread to leave before
                // returning, so the context is never freed (or reused)
                // under a running completion.
                withContext(NonCancellable) {
                    try {
                        current.android.stopCompletion(current.contextId)
                    } catch (_: Throwable) {
                    }
                    val finished = withTimeoutOrNull(STOP_GRACE_MS) {
                        deferred.await()
                        true
                    }
                    if (finished == null) engineBroken = true
                }
                if (e is kotlinx.coroutines.TimeoutCancellationException) null else throw e
            } catch (_: Throwable) {
                if (!predicting) releaseLocked()
                null
            } finally {
                current.tokenSink = null
            }
        }
    }

    private fun buildPrompt(history: List<ChatMessage>, userPrompt: String): String {
        val memory = MemoryStore.promptSnippet(maxChars = 220)
        val system = buildString {
            append(
                "أنت «كائني»، مساعد صوتي صغير ودود بيتكلم عامية مصرية. " +
                    "رد دايماً بالعامية المصرية البسيطة زي ما المصريين " +
                    "بيتكلموا، جملة أو اتنين بالكتير، من غير نجوم ولا " +
                    "هاشتاج ولا إيموجي ولا قوائم. لو مش عارف قول مش " +
                    "عارف بصراحة ومتخترعش معلومة."
            )
            if (memory.isNotBlank()) append(" ").append(memory)
        }
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
        // Only the last exchange: context is 1024 tokens and Arabic
        // tokenises expensively, so long history costs real seconds.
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
