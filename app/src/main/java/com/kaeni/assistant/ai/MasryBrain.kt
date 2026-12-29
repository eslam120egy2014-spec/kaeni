package com.kaeni.assistant.ai
import com.kaeni.assistant.data.ModelVault

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StatFs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
    private const val LOAD_TIMEOUT_MS = 35_000L
    private const val GENERATION_TIMEOUT_MS = 40_000L

    /** Grace for native code to honour a stop before we give up on it. */
    private const val STOP_GRACE_MS = 15_000L

    private val mutex = Mutex()
    private val downloadMutex = Mutex()

    /** Guards pendingLoad/engineBroken transitions. */
    private val stateLock = Any()

    /** Bumped by [deleteModel]; an earlier download aborts instead
     *  of resurrecting the deleted model. */
    @Volatile
    private var downloadGeneration = 0L

    @Volatile
    private var activeDownload: HttpURLConnection? = null

    /** length+mtime stamp of a file whose SHA-256 already matched. */
    @Volatile
    private var verifiedStamp: String? = null

    /**
     * In-flight native load, detached from the ask caller.
     * Cancelling the first ask used to mark the engine broken
     * forever; now the load keeps running here and the next ask
     * awaits the same deferred instead of stacking a second 1.5B
     * engine on top of an orphaned one.
     */
    @Volatile
    private var pendingLoad: Deferred<Engine?>? = null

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
     * 64-bit CPU + enough total RAM; checked before a ~986 MB
     * download. 32-bit phones are refused outright: a 1.5B model in a
     * 32-bit process has no address space to live in, whatever the
     * runtime's armeabi-v7a build claims. x86_64 (the emulator
     * flavour) is a real 64-bit target — the llama runtime ships an
     * x86_64 .so — so it must not be refused as if it were 32-bit;
     * that false refusal blocked emulator acceptance testing.
     */
    fun deviceCanRun(context: Context): Boolean {
        val abis = Build.SUPPORTED_ABIS
        if (!abis.contains("arm64-v8a") && !abis.contains("x86_64")) return false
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
    ): Result<Unit> = try {
        ModelVault.withSingleDownload {
            // External vault first: a reinstall restores locally,
            // zero network, instead of re-downloading.
            ModelVault.importOne(context, ModelVault.spec("masry"))
            val result = downloadInternal(context, onProgress)
            if (result.isSuccess) {
                ModelVault.exportOne(context, ModelVault.spec("masry"))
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
                        "الموبايل ده مش هيشغل المخ المصري بمعقولية " +
                            "(محتاج معالج ٦٤ بت ورام ٦ جيجا على الأقل)، " +
                            "فمش هنزّل حوالي ٩٨٦ ميجا على الفاضي."
                    )
                )
            }
            val part = partFile(context)
            var connection: HttpURLConnection? = null
            val downloadJob = currentCoroutineContext()[Job]
            // Cancelling the caller disconnects the socket so a
            // blocked read stops now, not at the read timeout.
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
                if (existing > MODEL_BYTES) {
                    part.delete()
                    existing = 0L
                }
                if (existing == MODEL_BYTES) {
                    // A complete .part is good bytes, not garbage:
                    // verify and accept it instead of deleting it
                    // or asking the server past the end (416).
                    if (sha256(part) { downloadJob?.isActive != true }
                            .equals(MODEL_SHA256, ignoreCase = true)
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
                    existing = 0L
                }
                val available =
                    StatFs(context.filesDir.absolutePath).availableBytes
                if (available <
                    (MODEL_BYTES - existing) + FREE_SPACE_MARGIN_BYTES
                ) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "المساحة الفاضية مش كفاية للمخ المصري " +
                                "(محتاج حوالي ٩٨٦ ميجا ومساحة زيادة)، فضّي مساحة الأول."
                        )
                    )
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
                    // Range past the end but the .part is not the
                    // complete verified file (handled above): drop
                    // it so the next attempt starts clean instead
                    // of looping on 416 forever.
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
                            if (downloaded + read > MODEL_BYTES) {
                                // Hard cap while streaming: a wrong
                                // or endless body must not fill disk.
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
                                (downloaded.toFloat() /
                                    MODEL_BYTES.toFloat())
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
                if (part.length() != MODEL_BYTES) {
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

    /** A fresh verified model must clear a latched broken engine. */
    fun resetBrokenEngine() {
        synchronized(stateLock) { engineBroken = false }
    }

    private fun acceptPart(context: Context, part: File) {
        resetBrokenEngine()
        close()
        val target = modelFile(context)
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        verifiedStamp = stampOf(target)
    }

    private fun stampOf(file: File): String =
        "${file.length()}:${file.lastModified()}"

    /**
     * Engine load just failed. A same-size corrupt file would pass
     * [isDownloaded] forever, so verify the hash on this failure
     * path: mismatch deletes the file (Settings then offers a
     * fresh download) and returns true; a match means the
     * runtime/device is at fault and the model stays.
     */
    private fun verifyModelOrDelete(context: Context): Boolean {
        val file = modelFile(context)
        if (!file.isFile) return true
        if (verifiedStamp == stampOf(file)) return false
        val ok = try {
            sha256(file).equals(MODEL_SHA256, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
        return if (ok) {
            verifiedStamp = stampOf(file)
            false
        } else {
            verifiedStamp = null
            try {
                file.delete()
            } catch (_: Throwable) {
            }
            true
        }
    }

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
            // Ask native code to stop before queueing on the engine
            // mutex, and bound the wait: delete must not hang
            // behind a generation that ignores its stop.
            val current = engine
            if (current != null && predicting) {
                try {
                    current.android.stopCompletion(current.contextId)
                } catch (_: Throwable) {
                }
            }
            val done = withTimeoutOrNull(STOP_GRACE_MS + 5_000L) {
                mutex.withLock {
                    stopAndReleaseLocked()
                    deleteFiles(context)
                }
                true
            }
            if (done == null) {
                // Zombie generation still holds the mutex/engine:
                // leak the engine (freeing under it would crash),
                // but the files still go. Deleting an mmap'd file
                // is safe on Linux (the inode lives until unmapped).
                engineBroken = true
                deleteFiles(context)
            }
        }
    }

    private fun deleteFiles(context: Context) {
        verifiedStamp = null
        try {
            modelFile(context).delete()
            partFile(context).delete()
        } catch (_: Throwable) {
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

    /**
     * Close before the other brain loads (RAM): stop any
     * generation and wait a bounded grace for the engine mutex,
     * instead of [close]'s best-effort tryLock leaving both
     * engines alive when an ask was in flight.
     */
    internal suspend fun closeAndWait() {
        val current = engine ?: return
        if (predicting) {
            try {
                current.android.stopCompletion(current.contextId)
            } catch (_: Throwable) {
            }
        }
        val done = withTimeoutOrNull(STOP_GRACE_MS + 5_000L) {
            mutex.withLock { stopAndReleaseLocked() }
            true
        }
        if (done == null) engineBroken = true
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
        // One on-device engine at a time: close the MediaPipe
        // engine before loading this one, under the shared gate so
        // a racing small-brain ask cannot load alongside.
        return NoKeyRouting.engineGate.withLock {
            OfflineBrain.closeAndWait()
            mutex.withLock engine@{
                if (engineBroken) return@engine null
                try {
                    val current = engine
                        ?: loadEngine(context)?.also { engine = it }
                        ?: return@engine null
                    generate(current, buildPrompt(history, userPrompt))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Includes UnsatisfiedLinkError /
                    // NoSuchMethodError from the native library:
                    // drop the engine so the next attempt starts
                    // clean, never crash the service.
                    if (!predicting) releaseLocked()
                    null
                }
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
        val deferred = synchronized(stateLock) {
            pendingLoad?.takeIf { !it.isCompleted }
                ?: stopScope.async(Dispatchers.IO) {
                    loadEngineBlocking(appContext)
                }.also { pendingLoad = it }
        }
        return try {
            val loaded = withTimeout(LOAD_TIMEOUT_MS) { deferred.await() }
            synchronized(stateLock) {
                if (pendingLoad === deferred) pendingLoad = null
            }
            if (loaded == null) {
                // Native load refused the file: a same-size
                // corrupt model is deleted for re-download; a
                // verified file stays and the next ask retries.
                withContext(Dispatchers.IO) {
                    verifyModelOrDelete(appContext)
                }
            }
            loaded
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                // Native load ignored the timeout: mark broken so
                // no second engine stacks on the orphan, but watch
                // the load — when it eventually finishes, release
                // its context and clear the broken flag instead of
                // staying dead until process restart.
                engineBroken = true
                stopScope.launch {
                    val orphan = try {
                        deferred.await()
                    } catch (_: Throwable) {
                        null
                    }
                    synchronized(stateLock) {
                        if (pendingLoad === deferred) pendingLoad = null
                        if (orphan != null && engine !== orphan) {
                            try {
                                orphan.android.releaseContext(
                                    orphan.contextId
                                )
                            } catch (_: Throwable) {
                            }
                        }
                        engineBroken = false
                    }
                }
                null
            } else {
                // Caller cancelled: the load keeps running in
                // pendingLoad and the next ask awaits it. Not
                // broken, not orphaned.
                throw e
            }
        } catch (e: Throwable) {
            synchronized(stateLock) {
                if (pendingLoad === deferred) pendingLoad = null
            }
            // A corrupt file is deleted for re-download and does
            // not mark the engine broken. A linkage error with a
            // verified file will fail identically on every retry,
            // so stop trying instead of re-attempting per utterance.
            val deleted = withContext(Dispatchers.IO) {
                verifyModelOrDelete(appContext)
            }
            if (e is Error && !deleted) engineBroken = true
            null
        }
    }

    /** Blocking native load; runs on IO via [pendingLoad]. */
    private fun loadEngineBlocking(appContext: Context): Engine? {
        val file = modelFile(appContext)
        val android = LlamaAndroid(appContext.contentResolver)
        val uri = Uri.fromFile(file)
        val pfd = appContext.contentResolver
            .openFileDescriptor(uri, "r") ?: return null
        var fdToClose: Int? = null
        try {
            // detachFd hands ownership to native code, exactly as
            // the library's own LlamaHelper does — but only once
            // startEngine succeeds. Until then the fd is ours to
            // close on every failure path.
            val fd = pfd.detachFd()
            fdToClose = fd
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
                ?: return null
            fdToClose = null // native owns the fd now
            return Engine(android, id).also { created = it }
        } finally {
            val fd = fdToClose
            if (fd != null) {
                try {
                    ParcelFileDescriptor.adoptFd(fd).close()
                } catch (_: Throwable) {
                }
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
        val memory = listOf(
            MemoryStore.promptSnippet(maxChars = 160),
            com.kaeni.assistant.data.StructuredMemory
                .promptSnippet(userPrompt, maxChars = 160)
        ).filter { it.isNotBlank() }.distinct().joinToString(" ")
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