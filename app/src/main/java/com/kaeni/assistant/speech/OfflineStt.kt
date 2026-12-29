package com.kaeni.assistant.speech
import com.kaeni.assistant.data.ModelVault

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Offline Egyptian speech-to-text (hearing) with Midad (مِداد) by
 * Ehab Negm: https://huggingface.co/ehabnegm/Midad
 *
 * Midad is an Egyptian-Arabic-specialised FastConformer (Large,
 * ~116M parameters, warm-started from NVIDIA's Arabic
 * FastConformer) with a CTC head and a 1024-piece SentencePiece
 * tokenizer trained on Egyptian text. The `midad.q4.onnx` export
 * (4-bit matrix weights, 8-bit convolution weights, full-precision
 * compute) is a ~73 MB one-time optional download, stored in
 * private app storage and deletable from Settings, exactly like
 * the offline voice and the offline brain. Nothing is in the APK,
 * and inference runs on the onnxruntime-android already in the
 * project — no new native library.
 *
 * Licence: CC-BY-4.0 (inherited from the NVIDIA base encoder),
 * free including commercially, with attribution. Keep
 * [MODEL_ATTRIBUTION] visible wherever the app credits models.
 *
 * Why this model over the generic options (researched 2026-12-29):
 * Whisper tiny/base Arabic WER is roughly 52-67% / 48% on FLEURS
 * (unusable, and worse on dialect); Moonshine base-ar is ~141 MB
 * under a non-commercial community licence and trained mostly on
 * standard Arabic; Dolphin base CTC is ~100 MB Apache-2.0 with no
 * published Arabic accuracy; SenseVoice and Parakeet have no
 * Arabic; MMS-1B is ~2.7 GB CC-BY-NC; Vosk Arabic is a 318 MB
 * broadcast model. Midad is smaller than all of those practical
 * options and is the only one trained for Egyptian dialect.
 *
 * Quality truth, from the model card: q4 export WER 11.7% on
 * clean Egyptian speech (that set is Gemini-TTS female
 * customer-service voices, so it flatters the model), 19.0% dev /
 * 23.3% test on real speaker-disjoint Egyptian conversations.
 * Training labels were machine-generated and filtered, not human
 * gold. Limits: standard Arabic and other dialects drop in
 * accuracy, English/MSA code-switching is only partly handled,
 * numbers and named entities are the most common errors, output
 * has no punctuation and is normalised Arabic, and noisy
 * narrow-band or very short utterances are worse. Expect good
 * Egyptian command/dictation hearing with mistakes, not a
 * transcript to trust blindly.
 *
 * Interface (from the repo's reference `onnx_infer.py`): the graph
 * takes log-mel features, the NeMo preprocessor is NOT inside it.
 * This file reproduces that preprocessor exactly: pre-emphasis
 * 0.97, symmetric Hann window 400 centred in a 512 FFT, hop 160,
 * 80 Slaney mel bins (librosa, htk=false, 0-8 kHz), natural log
 * with a 2^-24 guard, per-feature mean/std normalisation
 * (ddof=1). Inputs: `audio_signal` float [1, 80, T] and `length`
 * int64 [1] = T. Output: CTC log-probs [1, T', 1025]; greedy
 * argmax, collapse repeats, drop blank id 1024, SentencePiece
 * decode. Audio over 30 s is split at quiet points like the
 * reference (one pass covers ~40 s).
 *
 * NOT YET DEVICE-VERIFIED: this implementation follows the
 * reference script step for step, but it has not run on a phone.
 * In particular the q4 graph's 4-bit weight operators must open
 * under onnxruntime-android 1.22 on arm64; if session creation
 * or inference fails for any reason, [transcribe] returns null
 * and the caller falls back to online/device recognition. The
 * first on-device run must confirm a real Egyptian utterance
 * transcribes before offline hearing is presented as available.
 */
object OfflineStt {

    const val MODEL_DISPLAY_NAME = "مِداد — سماع مصري أوفلاين"
    const val MODEL_SIZE_LABEL = "حوالي ٧٣ ميجا"
    const val MODEL_ATTRIBUTION =
        "Midad (مِداد) by Ehab Negm, CC-BY-4.0 — huggingface.co/ehabnegm/Midad"
    const val SAMPLE_RATE = 16_000

    private const val DIR_NAME = "midad"
    private const val BASE_URL =
        "https://huggingface.co/ehabnegm/Midad/resolve/main"
    private const val MODEL_NAME = "midad.q4.onnx"
    private const val TOKENIZER_NAME = "tokenizer.model"

    /**
     * One downloadable file. [approxBytes] is the size announced
     * by the model card (rounded), used for progress weighting;
     * [minBytes]..[maxBytes] is the sanity band a finished file
     * must fall into. [sha256] is null because no per-file hash
     * was published in the sources checked; pin it here after the
     * first verified on-device download and [download] will then
     * enforce it automatically.
     */
    data class ModelFile(
        val name: String,
        val approxBytes: Long,
        val minBytes: Long,
        val maxBytes: Long,
        val sha256: String? = null
    ) {
        val url: String get() = "$BASE_URL/$name"
    }

    val MODEL_FILES: List<ModelFile> = listOf(
        ModelFile(
            name = MODEL_NAME,
            approxBytes = 73_000_000L,
            minBytes = 65_000_000L,
            maxBytes = 82_000_000L
        ),
        ModelFile(
            name = TOKENIZER_NAME,
            // 1024-piece SentencePiece model; exact size was not
            // announced on the card, hence the wide band.
            approxBytes = 300_000L,
            minBytes = 50_000L,
            maxBytes = 2_000_000L
        )
    )

    private val totalApproxBytes: Long = MODEL_FILES.sumOf { it.approxBytes }

    private val downloadMutex = Mutex()
    private val sessionLock = Any()

    /** Background deletions: [deleteModel] must never block the UI. */
    private val deleteScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Set synchronously by [deleteModel] so [isDownloaded] (and the
     * Settings button reading it right after the tap) already sees
     * "gone" while the files are removed in the background.
     * Cleared by the next [download] once deletion has finished.
     */
    @Volatile
    private var deletedFlag = false

    @Volatile
    private var deletionJob: Deferred<Unit>? = null

    /**
     * Bumped by [deleteModel]; a download started before the delete
     * aborts and cleans up instead of resurrecting the model.
     */
    @Volatile
    private var downloadGeneration = 0L

    /** Live download connection, disconnected by [deleteModel]. */
    @Volatile
    private var activeDownload: HttpURLConnection? = null

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var pieces: List<String>? = null

    fun modelDir(context: Context): File =
        File(File(context.filesDir, "models"), DIR_NAME)

    fun modelFile(context: Context, file: ModelFile): File =
        File(modelDir(context), file.name)

    private fun partFile(context: Context, file: ModelFile): File =
        File(modelDir(context), "${file.name}.part")

    /** True only when every model file is present and size-sane. */
    fun isDownloaded(context: Context): Boolean =
        !deletedFlag && MODEL_FILES.all { file ->
            val f = modelFile(context, file)
            f.isFile && f.length() in file.minBytes..file.maxBytes
        }

    /**
     * Download once, resumable per file: an interrupted download
     * keeps its `.part` files and the next attempt continues each
     * with a Range request (restarting a file from zero if the
     * server ignores the range). A file is only accepted after
     * its size lands in the expected band and, once pinned, its
     * SHA-256 matches; an oversized or hash-mismatching file is
     * deleted, never kept. [onProgress] reports overall 0..1 and
     * is called from a background dispatcher.
     */
    suspend fun download(
        context: Context,
        onProgress: (Float) -> Unit
    ): Result<Unit> = try {
        ModelVault.withSingleDownload {
            // External vault first: a reinstall restores locally,
            // zero network, instead of re-downloading.
            ModelVault.importOne(context, ModelVault.spec("midad"))
            ModelVault.importOne(context, ModelVault.spec("midad-tokenizer"))
            val result = downloadInternal(context, onProgress)
            if (result.isSuccess) {
                ModelVault.exportOne(context, ModelVault.spec("midad"))
                ModelVault.exportOne(context, ModelVault.spec("midad-tokenizer"))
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
        // A delete still running in the background must finish
        // before new files are written, or it would remove them.
        deletionJob?.await()
        if (generation == downloadGeneration) deletedFlag = false
        withContext(Dispatchers.IO) {
            try {
                if (isDownloaded(context)) {
                    onProgress(1f)
                    return@withContext Result.success(Unit)
                }
                val dir = modelDir(context)
                if (!dir.exists()) dir.mkdirs()

                var completedBytes = 0L
                for (file in MODEL_FILES) {
                    val target = modelFile(context, file)
                    if (target.isFile &&
                        target.length() in file.minBytes..file.maxBytes
                    ) {
                        completedBytes += file.approxBytes
                        onProgress(progressOf(completedBytes))
                        continue
                    }
                    downloadOne(context, file, generation) { fileDone ->
                        onProgress(progressOf(completedBytes + fileDone))
                    }
                    completedBytes += file.approxBytes
                    onProgress(progressOf(completedBytes))
                }
                onProgress(1f)
                Result.success(Unit)
            } catch (e: CancellationException) {
                // Keep the .part files: the next attempt resumes.
                throw e
            } catch (e: Throwable) {
                Result.failure(
                    IllegalStateException(
                        e.message
                            ?: "التحميل وقف، اللي نزل محفوظ، دوس تحميل تاني وهيكمل من مكانه."
                    )
                )
            } finally {
                activeDownload = null
            }
        }
        }
    }

    private fun progressOf(doneApproxBytes: Long): Float =
        (doneApproxBytes.toFloat() / totalApproxBytes.toFloat())
            .coerceIn(0f, 1f)

    /** Download or resume one file; throws with an Arabic message. */
    private suspend fun downloadOne(
        context: Context,
        file: ModelFile,
        generation: Long,
        onFileProgress: (Long) -> Unit
    ) {
        fun deletedMidDownload(): Boolean = generation != downloadGeneration
        val part = partFile(context, file)
        var existing = if (part.isFile) part.length() else 0L
        if (existing > file.maxBytes) {
            part.delete()
            existing = 0L
        }

        val connection = (URL(file.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Kaeni-Android")
            if (existing > 0L) {
                setRequestProperty("Range", "bytes=$existing-")
            }
        }
        activeDownload = connection
        // Cancelling the caller disconnects the socket so a
        // blocked read stops now, not at the read timeout.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            }
        try {
            if (deletedMidDownload()) {
                part.delete()
                throw IllegalStateException("اتمسح أثناء التحميل.")
            }
            val code = connection.responseCode
            // 416: the .part already holds the whole file.
            if (code == 416 && existing in file.minBytes..file.maxBytes) {
                val pinned = file.sha256
                if (pinned != null &&
                    !sha256(part).equals(pinned, ignoreCase = true)
                ) {
                    part.delete()
                    throw IllegalStateException(
                        "الملف اللي نزل مش سليم (البصمة مش مطابقة) فاتمسح، حمّله تاني."
                    )
                }
                acceptPart(context, file, generation)
                return
            }
            if (code == 416) {
                // Range past the end but the .part is not a sane
                // complete file: drop it so the next attempt starts
                // clean instead of looping on 416 forever.
                part.delete()
                throw IllegalStateException(
                    "التحميل القديم مكانش سليم فاتمسح، دوس تحميل تاني."
                )
            }
            val append = existing > 0L &&
                code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !append) {
                throw IllegalStateException(
                    "السيرفر رد بـ $code، جرب تاني على واي فاي ثابت."
                )
            }
            if (ModelVault.rangeDecision(existing, code) ==
                ModelVault.RangeDecision.KEEP_PART_AND_FAIL
            ) {
                throw IllegalStateException(
                    "السيرفر ما كملش من مكان ما وقفنا، فحفظت اللي نزل " +
                        "وما بدأتش من الصفر. دوس تحميل تاني."
                )
            }
            if (!append) existing = 0L
            val expectedTotal = if (connection.contentLengthLong > 0L) {
                existing + connection.contentLengthLong
            } else {
                -1L
            }

            connection.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var downloaded = existing
                    var lastReported = -1L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (deletedMidDownload()) {
                            throw IllegalStateException(
                                "اتمسح أثناء التحميل."
                            )
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (downloaded + read > file.maxBytes) {
                            // Hard cap while streaming: a wrong or
                            // endless body must not fill the disk.
                            part.delete()
                            throw IllegalStateException(
                                "الملف اللي نزل مش سليم فاتمسح، حمّله تاني."
                            )
                        }
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= 512 * 1024) {
                            lastReported = downloaded
                            onFileProgress(
                                min(downloaded, file.approxBytes)
                            )
                        }
                    }
                    output.flush()
                }
            }

            if (expectedTotal > 0L && part.length() < expectedTotal) {
                throw IllegalStateException(
                    "التحميل وقف قبل ما يكمل، دوس تحميل تاني وهيكمل من مكانه."
                )
            }
            if (part.length() > file.maxBytes) {
                part.delete()
                throw IllegalStateException(
                    "الملف اللي نزل مش سليم فاتمسح، حمّله تاني."
                )
            }
            if (part.length() !in file.minBytes..file.maxBytes) {
                throw IllegalStateException(
                    "التحميل وقف قبل ما يكمل، دوس تحميل تاني وهيكمل من مكانه."
                )
            }
            val pinned = file.sha256
            if (pinned != null &&
                !sha256(part).equals(pinned, ignoreCase = true)
            ) {
                part.delete()
                throw IllegalStateException(
                    "الملف اللي نزل مش سليم (البصمة مش مطابقة) فاتمسح، حمّله تاني."
                )
            }
            acceptPart(context, file, generation)
        } finally {
            cancelHandle?.dispose()
            if (activeDownload === connection) activeDownload = null
            connection.disconnect()
        }
    }

    private fun acceptPart(
        context: Context,
        file: ModelFile,
        generation: Long
    ) {
        val part = partFile(context, file)
        if (generation != downloadGeneration) {
            part.delete()
            throw IllegalStateException("اتمسح أثناء التحميل.")
        }
        val target = modelFile(context, file)
        synchronized(sessionLock) { closeSessionLocked() }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

    /**
     * Delete the downloaded model and any partial downloads.
     * Non-blocking and safe to call from the main thread (Settings
     * does): the flag flips synchronously so [isDownloaded] is
     * already false, any in-flight download is disconnected and
     * aborted via the generation counter, and the session close +
     * file removal run on a background dispatcher — closing the
     * session may have to wait for a transcription holding
     * [sessionLock], which must never freeze the UI.
     */
    fun deleteModel(context: Context) {
        val appContext = context.applicationContext
        deletedFlag = true
        downloadGeneration++
        try {
            activeDownload?.disconnect()
        } catch (_: Throwable) {
        }
        if (deletionJob?.isActive == true) return
        deletionJob = deleteScope.async {
            synchronized(sessionLock) { closeSessionLocked() }
            for (file in MODEL_FILES) {
                try {
                    modelFile(appContext, file).delete()
                    partFile(appContext, file).delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun close() {
        synchronized(sessionLock) { closeSessionLocked() }
    }

    private fun closeSessionLocked() {
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        pieces = null
    }

    /**
     * Transcribe 16 kHz mono PCM16 audio fully on-device.
     *
     * Returns the recognised Egyptian text (normalised, no
     * punctuation), an empty string when the model ran and heard
     * nothing, or null when the model is not downloaded, the
     * audio is too short, or anything fails — callers fall back
     * to online/device recognition on null. Audio longer than
     * 30 s is split at quiet points like the reference script.
     * Runs on a background dispatcher; safe to call repeatedly,
     * the ONNX session and tokenizer are cached.
     */
    suspend fun transcribe(
        context: Context,
        pcm16kMono: ShortArray
    ): String? {
        if (!isDownloaded(context)) return null
        if (pcm16kMono.size <= HOP * 2) return null
        return withContext(Dispatchers.Default) {
            try {
                val wav = FloatArray(pcm16kMono.size) {
                    pcm16kMono[it] / 32768f
                }
                val parts = ArrayList<String>()
                var rest = wav
                while (rest.size > MAX_SEC * SAMPLE_RATE) {
                    val cut = quietCut(rest)
                    // A failed chunk must not vanish silently and
                    // leave a partial transcript looking complete:
                    // fail the whole call so the caller falls back.
                    val piece = decodeChunk(
                        context, rest.copyOfRange(0, cut)
                    ) ?: return@withContext null
                    if (piece.isNotEmpty()) parts.add(piece)
                    rest = rest.copyOfRange(cut, rest.size)
                }
                if (rest.size > HOP * 2) {
                    val piece = decodeChunk(context, rest)
                        ?: return@withContext null
                    if (piece.isNotEmpty()) parts.add(piece)
                }
                parts.joinToString(" ")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A failed session is not retried in-place: drop it
                // so the next attempt starts clean.
                synchronized(sessionLock) { closeSessionLocked() }
                null
            }
        }
    }

    /** Quietest 0.1 s step between 15 s and 30 s, as in the reference. */
    private fun quietCut(wav: FloatArray): Int {
        val lo = MIN_CUT_SEC * SAMPLE_RATE
        val hi = MAX_SEC * SAMPLE_RATE
        val step = SAMPLE_RATE / 10
        var bestStart = lo
        var bestEnergy = Double.MAX_VALUE
        var start = lo
        while (start < hi - step && start + step <= wav.size) {
            var energy = 0.0
            for (i in start until start + step) {
                energy += wav[i].toDouble() * wav[i]
            }
            if (energy < bestEnergy) {
                bestEnergy = energy
                bestStart = start
            }
            start += step
        }
        return bestStart + step / 2
    }

    private fun decodeChunk(context: Context, wav: FloatArray): String? {
        val (feats, frames) = logMelFeatures(wav)
        val vocab = pieces(context)
        val blank = vocab.size // CTC blank is the last class (1024)
        synchronized(sessionLock) {
            val env = OrtEnvironment.getEnvironment()
            val sess = session(context)
            val inputs = HashMap<String, OnnxTensor>()
            try {
                inputs["audio_signal"] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(feats),
                    longArrayOf(1, N_MELS.toLong(), frames.toLong())
                )
                inputs["length"] = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(longArrayOf(frames.toLong())),
                    longArrayOf(1)
                )
                sess.run(inputs).use { result ->
                    val tensor = result[0] as OnnxTensor
                    val shape = tensor.info.shape
                    if (shape.size != 3) return null
                    val steps = shape[1].toInt()
                    val classes = shape[2].toInt()
                    if (steps <= 0 || classes <= blank) return null
                    val logp = tensor.floatBuffer
                    val ids = ArrayList<Int>()
                    var prev = -1
                    for (t in 0 until steps) {
                        var best = 0
                        var bestValue = logp.get(t * classes)
                        for (c in 1 until classes) {
                            val v = logp.get(t * classes + c)
                            if (v > bestValue) {
                                bestValue = v
                                best = c
                            }
                        }
                        if (best != prev && best != blank) ids.add(best)
                        prev = best
                    }
                    return decodePieces(vocab, ids)
                }
            } finally {
                inputs.values.forEach {
                    try {
                        it.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun session(context: Context): OrtSession {
        session?.let { return it }
        val env = OrtEnvironment.getEnvironment()
        val file = modelFile(context, MODEL_FILES[0])
        val created = try {
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(4)
                options.setOptimizationLevel(
                    OrtSession.SessionOptions.OptLevel.ALL_OPT
                )
                env.createSession(file.absolutePath, options)
            }
        } catch (e: OrtException) {
            // No published SHA-256 exists for this model (see
            // ModelFile.sha256), so a same-size corrupt file cannot
            // be told apart by hash and isDownloaded's size band
            // would keep it forever. Delete it on session-load
            // failure so Settings offers a fresh download instead
            // of a permanent dead end. (Native Errors such as a
            // missing .so are not caught here: the file is not at
            // fault for those.)
            try {
                file.delete()
            } catch (_: Throwable) {
            }
            throw e
        }
        session = created
        return created
    }

    private fun pieces(context: Context): List<String> {
        pieces?.let { return it }
        val file = modelFile(context, MODEL_FILES[1])
        val parsed = try {
            parseSentencePieceModel(file.readBytes())
                .also {
                    require(it.isNotEmpty()) {
                        "tokenizer.model has no pieces"
                    }
                }
        } catch (e: Throwable) {
            // Same-size corrupt tokenizer: delete it so the next
            // download fetches a fresh copy instead of failing
            // every transcription forever.
            if (e is IllegalStateException ||
                e is IllegalArgumentException
            ) {
                try {
                    file.delete()
                } catch (_: Throwable) {
                }
            }
            throw e
        }
        pieces = parsed
        return parsed
    }

    /**
     * SentencePiece decode: join pieces, '▁' becomes a space.
     * Byte-fallback pieces (<0xXX>) are collected and decoded as
     * UTF-8; control/unknown pieces in angle brackets are dropped.
     */
    private fun decodePieces(vocab: List<String>, ids: List<Int>): String {
        val out = StringBuilder()
        val pendingBytes = ArrayList<Byte>()
        fun flushBytes() {
            if (pendingBytes.isNotEmpty()) {
                out.append(
                    String(
                        ByteArray(pendingBytes.size) { pendingBytes[it] },
                        Charsets.UTF_8
                    )
                )
                pendingBytes.clear()
            }
        }
        for (id in ids) {
            val piece = vocab.getOrNull(id) ?: continue
            val byteValue = BYTE_PIECE.matchEntire(piece)
                ?.groupValues?.get(1)?.toIntOrNull(16)
            when {
                byteValue != null -> pendingBytes.add(byteValue.toByte())
                piece.length > 1 && piece.startsWith("<") &&
                    piece.endsWith(">") -> Unit // <unk>/<s>/</s> etc.
                else -> {
                    flushBytes()
                    out.append(piece.replace('▁', ' '))
                }
            }
        }
        flushBytes()
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }

    private val BYTE_PIECE = Regex("<0x([0-9A-Fa-f]{2})>")

    /**
     * Minimal protobuf reader for SentencePiece's ModelProto:
     * field 1 is the repeated SentencePiece message, whose field 1
     * is the piece string. Everything else is skipped by wire
     * type, so no protobuf library is needed for decode-only use.
     *
     * Bounds-checked: every length is validated against the bytes
     * actually remaining and [pos] only moves forward, so a corrupt
     * tokenizer throws instead of looping forever (a negative or
     * overflowing length used to rewind the cursor).
     */
    internal fun parseSentencePieceModel(bytes: ByteArray): List<String> {
        val pieces = ArrayList<String>()
        var pos = 0

        fun corrupt(): Nothing =
            throw IllegalStateException("corrupt tokenizer.model")

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= bytes.size || shift >= 64) corrupt()
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            return result
        }

        fun readLength(limit: Int): Int {
            val length = readVarint()
            if (length < 0L || length > (limit - pos).toLong()) corrupt()
            return length.toInt()
        }

        fun skipField(wireType: Int, limit: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> {
                    if (limit - pos < 8) corrupt()
                    pos += 8
                }
                2 -> pos += readLength(limit)
                5 -> {
                    if (limit - pos < 4) corrupt()
                    pos += 4
                }
                else -> corrupt()
            }
            if (pos > limit) corrupt()
        }

        while (pos < bytes.size) {
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 0x7).toInt()
            if (field <= 0) corrupt()
            if (field == 1 && wireType == 2) {
                val length = readLength(bytes.size)
                val end = pos + length
                var piece = ""
                while (pos < end) {
                    val innerTag = readVarint()
                    val innerField = (innerTag ushr 3).toInt()
                    val innerWire = (innerTag and 0x7).toInt()
                    if (innerField <= 0) corrupt()
                    if (innerField == 1 && innerWire == 2) {
                        val pieceLength = readLength(end)
                        piece = String(
                            bytes, pos, pieceLength, Charsets.UTF_8
                        )
                        pos += pieceLength
                    } else {
                        skipField(innerWire, end)
                    }
                }
                if (pos != end) corrupt()
                pieces.add(piece)
                if (pieces.size > MAX_PIECES) corrupt()
            } else {
                skipField(wireType, bytes.size)
            }
        }
        return pieces
    }

    private const val MAX_PIECES = 100_000

    // ---- NeMo log-mel preprocessor (reference onnx_infer.py) ----

    private const val N_FFT = 512
    private const val WIN = 400
    private const val HOP = 160
    private const val N_MELS = 80
    private const val PREEMPH = 0.97f
    private const val MAX_SEC = 30
    private const val MIN_CUT_SEC = 15
    private val LOG_GUARD = Math.pow(2.0, -24.0)

    /** Symmetric Hann window, as torch.hann_window(periodic=False). */
    private val WINDOW = FloatArray(WIN) {
        (0.5 - 0.5 * cos(2.0 * PI * it / (WIN - 1))).toFloat()
    }

    /**
     * Log-mel features shaped [80, T] flattened row-major, plus T.
     * Mirrors the reference: pre-emphasis, 256-sample zero pad on
     * both sides, frames every 160 samples, power spectrum,
     * Slaney mel filterbank, log, per-feature normalisation.
     */
    private fun logMelFeatures(wav: FloatArray): Pair<FloatArray, Int> {
        val frames = wav.size / HOP + 1
        val emphasised = FloatArray(wav.size)
        if (wav.isNotEmpty()) {
            emphasised[0] = wav[0]
            for (i in 1 until wav.size) {
                emphasised[i] = wav[i] - PREEMPH * wav[i - 1]
            }
        }

        val filters = melFilters()
        val mel = FloatArray(N_MELS * frames)
        val real = DoubleArray(N_FFT)
        val imag = DoubleArray(N_FFT)
        val power = DoubleArray(N_FFT / 2 + 1)
        val windowOffset = (N_FFT - WIN) / 2

        for (t in 0 until frames) {
            real.fill(0.0)
            imag.fill(0.0)
            // Padded index t*HOP + j maps to sample t*HOP + j - 256.
            for (j in 0 until WIN) {
                val sampleIndex = t * HOP + windowOffset + j - N_FFT / 2
                val sample = if (sampleIndex in emphasised.indices) {
                    emphasised[sampleIndex]
                } else {
                    0f
                }
                real[windowOffset + j] = (sample * WINDOW[j]).toDouble()
            }
            fft(real, imag)
            for (k in power.indices) {
                power[k] = real[k] * real[k] + imag[k] * imag[k]
            }
            for (m in 0 until N_MELS) {
                val filter = filters[m]
                var sum = 0.0
                for (k in filter.start until filter.end) {
                    sum += filter.weights[k - filter.start] * power[k]
                }
                mel[m * frames + t] = ln(sum + LOG_GUARD).toFloat()
            }
        }

        // Per-feature normalisation: mean/std over time, ddof=1.
        for (m in 0 until N_MELS) {
            val base = m * frames
            var mean = 0.0
            for (t in 0 until frames) mean += mel[base + t]
            mean /= frames
            var variance = 0.0
            for (t in 0 until frames) {
                val d = mel[base + t] - mean
                variance += d * d
            }
            val std = sqrt(
                if (frames > 1) variance / (frames - 1) else 0.0
            ) + 1e-5
            for (t in 0 until frames) {
                mel[base + t] = ((mel[base + t] - mean) / std).toFloat()
            }
        }
        return mel to frames
    }

    private class MelFilter(
        val start: Int,
        val end: Int,
        val weights: DoubleArray
    )

    @Volatile
    private var cachedFilters: List<MelFilter>? = null

    /**
     * librosa.filters.mel(sr=16000, n_fft=512, n_mels=80, fmin=0,
     * fmax=8000, norm="slaney", htk=False), stored sparsely.
     */
    private fun melFilters(): List<MelFilter> {
        cachedFilters?.let { return it }
        val melMin = hzToMelSlaney(0.0)
        val melMax = hzToMelSlaney(SAMPLE_RATE / 2.0)
        val melPoints = DoubleArray(N_MELS + 2) {
            melMin + (melMax - melMin) * it / (N_MELS + 1)
        }
        val hzPoints = DoubleArray(N_MELS + 2) { melToHzSlaney(melPoints[it]) }
        val binCount = N_FFT / 2 + 1
        val filters = ArrayList<MelFilter>(N_MELS)
        for (m in 0 until N_MELS) {
            val left = hzPoints[m]
            val centre = hzPoints[m + 1]
            val right = hzPoints[m + 2]
            // Slaney area normalisation.
            val enorm = 2.0 / (right - left)
            var start = binCount
            var end = 0
            val weights = DoubleArray(binCount)
            for (k in 0 until binCount) {
                val freq = k.toDouble() * SAMPLE_RATE / N_FFT
                val lower = (freq - left) / (centre - left)
                val upper = (right - freq) / (right - centre)
                val weight = max(0.0, min(lower, upper)) * enorm
                weights[k] = weight
                if (weight > 0.0) {
                    if (k < start) start = k
                    end = k + 1
                }
            }
            if (start >= end) {
                filters.add(MelFilter(0, 0, DoubleArray(0)))
            } else {
                filters.add(
                    MelFilter(start, end, weights.copyOfRange(start, end))
                )
            }
        }
        cachedFilters = filters
        return filters
    }

    private fun hzToMelSlaney(hz: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp // 15
        val logStep = ln(6.4) / 27.0
        return if (hz < minLogHz) {
            hz / fSp
        } else {
            minLogMel + ln(hz / minLogHz) / logStep
        }
    }

    private fun melToHzSlaney(mel: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp // 15
        val logStep = ln(6.4) / 27.0
        return if (mel < minLogMel) {
            mel * fSp
        } else {
            minLogHz * exp(logStep * (mel - minLogMel))
        }
    }

    /** Iterative radix-2 FFT, in place; size must be a power of 2. */
    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wReal = cos(angle)
            val wImag = sin(angle)
            var i = 0
            while (i < n) {
                var curReal = 1.0
                var curImag = 0.0
                for (k in 0 until length / 2) {
                    val even = i + k
                    val odd = i + k + length / 2
                    val oddReal = real[odd] * curReal - imag[odd] * curImag
                    val oddImag = real[odd] * curImag + imag[odd] * curReal
                    real[odd] = real[even] - oddReal
                    imag[odd] = imag[even] - oddImag
                    real[even] += oddReal
                    imag[even] += oddImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                i += length
            }
            length = length shl 1
        }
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