package com.kaeni.assistant.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

enum class WakePhrase(val defaultName: String) {
    KAENI("يا كائني"),
    CUSTOM("يا كو")
}

/**
 * On-device wake-word engine for «يا كائني» plus one user-chosen phrase
 * (any word he names in Settings and enrolls with his own voice; «يا كو»
 * is only the default example). Both phrases work with the phone open
 * (in any app) or locked with the screen off, because the foreground
 * service keeps this engine listening whenever Kaeni is idle.
 *
 * Why not Vosk / openWakeWord here?
 * - There is no small generic-Arabic Vosk model; the Arabic MGB2 model is
 *   ~318 MB, trained mostly on broadcast/MSA speech, and «كائني» is an
 *   invented name that is very likely outside its pronunciation lexicon,
 *   so a grammar-restricted recognizer may simply never emit it.
 * - openWakeWord needs a separately trained classifier plus its shared
 *   ONNX front-end; no ready «يا كائني» classifier exists.
 *
 * This engine is speaker-dependent template matching instead: the user
 * records «يا كائني» a few times in Settings, each sample becomes an
 * MFCC sequence stored only on the phone, and a light energy VAD feeds
 * speech segments to a banded DTW comparison. No network, no API key,
 * no model download. MFCC runs only on detected speech segments, not
 * continuously, so idle cost is just RMS checks on 20 ms chunks.
 *
 * Honest limits: it learns THIS user's voice in THIS room. Another
 * speaker, a far microphone, TV speech, or a very different tone can
 * miss or false-trigger. Sensitivity is adjustable in Settings.
 */
class WakeWordEngine(
    context: Context,
    private val onDetected: () -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val appContext = context.applicationContext

    private class PhraseData(
        val file: File,
        var templates: List<Array<FloatArray>> = emptyList(),
        var threshold: Float = DEFAULT_THRESHOLD
    )

    private val phrases: Map<WakePhrase, PhraseData> = mapOf(
        WakePhrase.KAENI to PhraseData(File(appContext.filesDir, TEMPLATE_FILE_NAME)),
        WakePhrase.CUSTOM to PhraseData(File(appContext.filesDir, CUSTOM_TEMPLATE_FILE_NAME))
    )
    // Negative (non-wake) samples: TV chatter or similar words that should be rejected.
    private val negativeData = PhraseData(File(appContext.filesDir, NEGATIVE_TEMPLATE_FILE_NAME))
    // Display name of the custom phrase (user-editable in Settings).
    @Volatile private var customPhraseName: String = WakePhrase.CUSTOM.defaultName

    @Volatile private var running = false
    @Volatile private var sensitivity: Float = DEFAULT_SENSITIVITY
    private var thread: Thread? = null
    private var recorder: AudioRecord? = null

    private var lastDetectionMs = 0L

    /** Total enrolled positive samples across both phrases. */
    val templateCount: Int get() = phrases.values.sumOf { it.templates.size }
    val negativeTemplateCount: Int get() = negativeData.templates.size
    fun templateCount(phrase: WakePhrase): Int = phrases.getValue(phrase).templates.size
    fun phraseName(phrase: WakePhrase): String =
        if (phrase == WakePhrase.CUSTOM) customPhraseName else phrase.defaultName
    fun enrolledPhraseNames(): List<String> =
        WakePhrase.entries.filter { templateCount(it) > 0 }.map { phraseName(it) }
    val isRunning: Boolean get() = running

    init {
        loadTemplates()
    }

    fun setSensitivity(value: Float) {
        sensitivity = value.coerceIn(0f, 1f)
    }

    fun setCustomPhraseName(name: String) {
        customPhraseName = name.trim().ifBlank { WakePhrase.CUSTOM.defaultName }
    }

    fun reloadTemplates() {
        loadTemplates()
    }

    @Synchronized
    fun start() {
        if (running) return
        if (templateCount == 0) {
            onStatus("محتاج تسجل «يا كائني» أو كلمتك ٣ مرات من الإعدادات الأول")
            return
        }
        running = true
        thread = Thread({ detectionLoop() }, "kaeni-wake-word").apply {
            isDaemon = true
            start()
        }
        val negNote = if (negativeTemplateCount > 0) " (مع فلتر $negativeTemplateCount عينة غلط)" else ""
        onStatus(
            "بيسمع " + enrolledPhraseNames().joinToString(" أو ") { "«$it»" } +
                " على الجهاز$negNote، والموبايل مفتوح أو مقفول"
        )
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        // Wait briefly for the detection thread to release the mic so
        // enrollment / command listening never fight it for AudioRecord.
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(700L) } catch (_: InterruptedException) {}
        }
    }

    /**
     * Record one enrollment sample of [phrase] (blocking; call off the
     * main thread). Detection must be stopped first so the mic is free.
     * Returns a user-facing Arabic message.
     */
    fun enrollOne(phrase: WakePhrase): String {
        val name = phraseName(phrase)
        stop()
        val pcm = captureSpeechSegment(timeoutMs = ENROLL_TIMEOUT_MS)
            ?: return "مسمعتش حاجة واضحة، قرب من الموبايل وقول «$name» تاني"
        val features = Mfcc.extract(pcm)
        if (features.size < MIN_FEATURE_FRAMES) {
            return "الصوت قصير قوي، قول «$name» بوضوح وبهدوء"
        }
        val data = phrases.getValue(phrase)
        val previousTemplates = data.templates
        val previousThreshold = data.threshold
        val updated = (data.templates + listOf(features)).takeLast(MAX_TEMPLATES)
        data.templates = updated
        data.threshold = calibrateThreshold(updated)
        if (!saveTemplates(data)) {
            // Never claim a sample was learned when it is not on disk:
            // that is exactly how samples "disappeared after a while".
            data.templates = previousTemplates
            data.threshold = previousThreshold
            return "العينة ما اتحفظتش على الموبايل، جرب تسجلها تاني"
        }
        return if (updated.size < RECOMMENDED_TEMPLATES) {
            "اتسجلت عينة ${updated.size} من $RECOMMENDED_TEMPLATES لـ«$name»، سجل تاني بنفس صوتك الطبيعي"
        } else {
            "تمام، كائني اتعلم «$name» بصوتك (${updated.size} عينات). ناديه بيها والموبايل مفتوح أو مقفول"
        }
    }

    /** Record one negative (false-wake) sample to help reject similar words or TV noise. */
    fun enrollNegative(): String {
        stop()
        val pcm = captureSpeechSegment(timeoutMs = ENROLL_TIMEOUT_MS)
            ?: return "مسمعتش حاجة واضحة، قول كلمة بتصحيه غلط وجرب تاني"
        val features = Mfcc.extract(pcm)
        if (features.size < MIN_FEATURE_FRAMES) {
            return "الصوت قصير قوي، جرب تقول الجملة اللي بتصحيه غلط تاني"
        }
        val previous = negativeData.templates
        val updated = (negativeData.templates + listOf(features)).takeLast(MAX_NEGATIVE_TEMPLATES)
        negativeData.templates = updated
        if (!saveTemplates(negativeData)) {
            negativeData.templates = previous
            return "عينة الرفض ما اتحفظتش على الموبايل، جرب تاني"
        }
        return "تمام، ضفت عينة رفض (${updated.size}). مش هيصحى على الصوت الشبيه ده!"
    }

    fun clearNegativeTemplates(): String {
        stop()
        negativeData.templates = emptyList()
        deleteTemplateFiles(negativeData)
        return "اتمسحت عينات الرفض."
    }

    fun clearTemplates(phrase: WakePhrase): String {
        val name = phraseName(phrase)
        stop()
        val data = phrases.getValue(phrase)
        data.templates = emptyList()
        data.threshold = DEFAULT_THRESHOLD
        deleteTemplateFiles(data)
        return "اتمسحت عينات «$name»، سجلها ٣ مرات من جديد لو عايزها"
    }

    // ---- Detection loop ----

    private fun detectionLoop() {
        var confirmUntilMs = 0L
        while (running) {
            val pcm = captureSpeechSegment(timeoutMs = 0L) ?: break
            if (!running) break
            val features = Mfcc.extract(pcm)
            if (features.size < MIN_FEATURE_FRAMES) continue
            val decision = matchDecision(features)
            val now = System.currentTimeMillis()
            val confirmed = decision == WakeMatchPolicy.Decision.WAKE ||
                (decision == WakeMatchPolicy.Decision.CONFIRM_NEEDED && now <= confirmUntilMs)
            if (confirmed) {
                if (now - lastDetectionMs > DETECTION_COOLDOWN_MS) {
                    lastDetectionMs = now
                    running = false
                    onDetected()
                    break
                }
            } else if (decision == WakeMatchPolicy.Decision.CONFIRM_NEEDED) {
                // Borderline match (TV / similar word territory): only a
                // second matching call within a few seconds wakes him.
                confirmUntilMs = now + CONFIRM_WINDOW_MS
            }
        }
    }

    private fun matchDecision(features: Array<FloatArray>): WakeMatchPolicy.Decision {
        var result = WakeMatchPolicy.Decision.NONE
        for (phrase in WakePhrase.entries) {
            val d = matchPhrase(features, phrase)
            if (d == WakeMatchPolicy.Decision.WAKE) return d
            if (d == WakeMatchPolicy.Decision.CONFIRM_NEEDED) result = d
        }
        return result
    }

    private fun matchPhrase(
        features: Array<FloatArray>,
        phrase: WakePhrase
    ): WakeMatchPolicy.Decision {
        val data = phrases.getValue(phrase)
        if (data.templates.isEmpty()) return WakeMatchPolicy.Decision.NONE
        val strictness = if (phrase == WakePhrase.CUSTOM && isShortPhrase(customPhraseName)) {
            SHORT_PHRASE_STRICTNESS
        } else {
            1f
        }
        // Stricter than before (was 0.85 + sensitivity*0.30): at the
        // default 55% sensitivity the gate is ~11% tighter, which is
        // the false-wake fix; the slider still loosens it on request.
        val threshold = data.threshold * (0.78f + sensitivity * 0.22f) * strictness
        var hits = 0
        var best = Float.MAX_VALUE
        for (template in data.templates) {
            val ratio = features.size.toFloat() / template.size.toFloat()
            if (ratio < 0.55f || ratio > 1.7f) continue
            val distance = Dtw.distance(features, template)
            if (distance < best) best = distance
            if (distance <= threshold) hits++
        }
        var bestNeg = Float.MAX_VALUE
        for (neg in negativeData.templates) {
            val ratio = features.size.toFloat() / neg.size.toFloat()
            if (ratio < 0.45f || ratio > 2.2f) continue
            val d = Dtw.distance(features, neg)
            if (d < bestNeg) bestNeg = d
        }
        return WakeMatchPolicy.decide(
            best = best,
            hits = hits,
            templateCount = data.templates.size,
            threshold = threshold,
            bestNegative = bestNeg
        )
    }

    private fun isShortPhrase(name: String): Boolean =
        name.replace(" ", "").length <= SHORT_PHRASE_MAX_CHARS

    private fun calibrateThreshold(samples: List<Array<FloatArray>>): Float {
        if (samples.size < 2) return DEFAULT_THRESHOLD
        val distances = mutableListOf<Float>()
        for (i in samples.indices) {
            for (j in i + 1 until samples.size) {
                distances += Dtw.distance(samples[i], samples[j])
            }
        }
        if (distances.isEmpty()) return DEFAULT_THRESHOLD
        distances.sort()
        val median = distances[distances.size / 2]
        // Same-phrase repeats vary; allow headroom over the median
        // self-distance, clamped so a bad enrollment cannot make the
        // engine accept everything or nothing.
        return (median * 1.28f).coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
    }

    /**
     * Capture one speech segment with an energy VAD.
     * timeoutMs = 0 means wait indefinitely (detection loop; stop()
     * breaks it by releasing the recorder). Returns normalized PCM in
     * [-1, 1], or null on timeout / recorder failure / stop.
     */
    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO first
    private fun captureSpeechSegment(timeoutMs: Long): FloatArray? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        val bufferSize = max(minBuffer, CHUNK_SAMPLES * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (_: Exception) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try { rec.release() } catch (_: Exception) {}
            return null
        }
        recorder = rec
        val chunk = ShortArray(CHUNK_SAMPLES)
        val preRoll = ArrayDeque<FloatArray>()
        val segment = mutableListOf<Float>()
        var noiseFloor = INITIAL_NOISE_FLOOR
        var inSpeech = false
        var speechSamples = 0
        var silenceChunks = 0
        val startedAt = System.currentTimeMillis()
        try {
            rec.startRecording()
            while (true) {
                if (!running && timeoutMs == 0L) return null
                if (timeoutMs > 0 && System.currentTimeMillis() - startedAt > timeoutMs) {
                    return null
                }
                val read = rec.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (!running && timeoutMs == 0L) return null
                    continue
                }
                val floats = FloatArray(read) { chunk[it] / 32768f }
                val rms = sqrt(floats.sumOf { (it * it).toDouble() } / read).toFloat()
                val speechThreshold = max(noiseFloor * SPEECH_RATIO, MIN_SPEECH_RMS)
                if (!inSpeech) {
                    // Track the room's noise floor only while quiet.
                    if (rms < speechThreshold) {
                        noiseFloor = (noiseFloor * 0.97f + rms * 0.03f)
                            .coerceIn(0.0005f, 0.08f)
                    }
                    preRoll.addLast(floats)
                    while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    if (rms >= speechThreshold) {
                        inSpeech = true
                        silenceChunks = 0
                        for (c in preRoll) segment.addAll(c.asIterable())
                        speechSamples = segment.size
                    }
                } else {
                    segment.addAll(floats.asIterable())
                    if (rms >= speechThreshold * 0.7f) {
                        silenceChunks = 0
                        speechSamples = segment.size
                    } else {
                        silenceChunks++
                    }
                    val longEnough = speechSamples >= MIN_SPEECH_SAMPLES
                    val ended = silenceChunks >= END_SILENCE_CHUNKS && longEnough
                    val tooLong = segment.size >= MAX_SEGMENT_SAMPLES
                    if (ended || tooLong) {
                        return if (longEnough) segment.toFloatArray() else null
                    }
                }
            }
        } catch (_: Exception) {
            return null
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            if (recorder === rec) recorder = null
        }
    }

    // ---- Template storage (on-device only) ----

    private fun loadTemplates() {
        for (data in phrases.values) loadTemplates(data)
        loadTemplates(negativeData)
    }

    private fun backupFile(data: PhraseData): File =
        File(appContext.filesDir, data.file.name + ".bak")

    private fun loadTemplates(data: PhraseData) {
        val decoded = readTemplateFile(data.file)
            ?: readTemplateFile(backupFile(data))?.also { restored ->
                // Main file missing/corrupt but backup is good: restore
                // it so enrolled samples survive a bad write or kill.
                data.templates = restored.templates
                data.threshold = restored.threshold
                saveTemplates(data)
            }
        if (decoded == null) {
            data.templates = emptyList()
            data.threshold = DEFAULT_THRESHOLD
            return
        }
        data.templates = decoded.templates
        data.threshold = decoded.threshold.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
    }

    private fun readTemplateFile(file: File): WakeTemplateCodec.Decoded? {
        if (!file.exists() || file.length() == 0L) return null
        return try {
            WakeTemplateCodec.decode(file.readBytes(), MAX_NEGATIVE_TEMPLATES)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Durable save: write temp file, fsync, keep previous good file as
     * .bak, atomically replace (never delete-then-rename, which lost
     * samples if the rename failed or the process died in between),
     * then read back and verify the count actually landed on disk.
     */
    private fun saveTemplates(data: PhraseData): Boolean {
        val tmp = File(appContext.filesDir, data.file.name + ".tmp")
        return try {
            val bytes = WakeTemplateCodec.encode(data.threshold, data.templates)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            if (data.file.exists() && readTemplateFile(data.file) != null) {
                try {
                    Files.copy(
                        data.file.toPath(), backupFile(data).toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: Exception) {
                }
            }
            try {
                Files.move(
                    tmp.toPath(), data.file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), data.file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            val verified = readTemplateFile(data.file)
            verified != null && verified.templates.size == data.templates.size
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) {}
            false
        }
    }

    private fun deleteTemplateFiles(data: PhraseData) {
        for (f in listOf(
            data.file,
            backupFile(data),
            File(appContext.filesDir, data.file.name + ".tmp")
        )) {
            try { if (f.exists()) f.delete() } catch (_: Exception) {}
        }
    }

    companion object {
        const val RECOMMENDED_TEMPLATES = 3
        private const val MAX_TEMPLATES = 5
        private const val MAX_NEGATIVE_TEMPLATES = 8
        private const val CONFIRM_WINDOW_MS = 5_000L
        private const val TEMPLATE_FILE_NAME = "kaeni_wake_templates.bin"
        private const val CUSTOM_TEMPLATE_FILE_NAME = "kaeni_wake_custom_templates.bin"
        private const val NEGATIVE_TEMPLATE_FILE_NAME = "kaeni_wake_negative_templates.bin"
        // Short custom phrases get a tighter threshold (false-wake guard).
        private const val SHORT_PHRASE_MAX_CHARS = 6
        private const val SHORT_PHRASE_STRICTNESS = 0.88f
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 320 // 20 ms
        private const val PRE_ROLL_CHUNKS = 12 // 240 ms before speech onset
        private const val END_SILENCE_CHUNKS = 18 // 360 ms of quiet ends it
        private const val MIN_SPEECH_SAMPLES = SAMPLE_RATE * 35 / 100 // 0.35 s
        private const val MAX_SEGMENT_SAMPLES = SAMPLE_RATE * 22 / 10 // 2.2 s
        private const val MIN_FEATURE_FRAMES = 22
        private const val MAX_FEATURE_FRAMES = 400
        private const val ENROLL_TIMEOUT_MS = 8_000L
        private const val DETECTION_COOLDOWN_MS = 2_500L
        private const val INITIAL_NOISE_FLOOR = 0.004f
        private const val MIN_SPEECH_RMS = 0.012f
        private const val SPEECH_RATIO = 3.2f
        private const val DEFAULT_SENSITIVITY = 0.55f
        private const val DEFAULT_THRESHOLD = 3.0f
        private const val MIN_THRESHOLD = 2.2f
        private const val MAX_THRESHOLD = 4.2f
    }
}


/**
 * Pure encode/decode for wake templates (unit-testable). Decoding is
 * partial-tolerant: a truncated/corrupt tail keeps the templates that
 * were read intact instead of discarding every enrolled sample.
 */
internal object WakeTemplateCodec {
    const val MAGIC = 0x4B41454E // "KAEN"
    private const val MAX_FEATURE_FRAMES = 400

    data class Decoded(val threshold: Float, val templates: List<Array<FloatArray>>)

    fun encode(threshold: Float, templates: List<Array<FloatArray>>): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.writeFloat(threshold)
            out.writeInt(templates.size)
            for (template in templates) {
                out.writeInt(template.size)
                out.writeInt(Mfcc.DIMENSION)
                for (frame in template) {
                    for (value in frame) out.writeFloat(value)
                }
            }
        }
        return buffer.toByteArray()
    }

    fun decode(bytes: ByteArray, maxTemplates: Int): Decoded? {
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != MAGIC) return null
                val threshold = input.readFloat()
                val count = input.readInt().coerceIn(0, maxTemplates)
                val loaded = mutableListOf<Array<FloatArray>>()
                try {
                    for (i in 0 until count) {
                        val frames = input.readInt()
                        val dim = input.readInt()
                        if (frames !in 1..MAX_FEATURE_FRAMES || dim != Mfcc.DIMENSION) {
                            break
                        }
                        loaded += Array(frames) { FloatArray(dim) { input.readFloat() } }
                    }
                } catch (_: Exception) {
                    // Keep whatever decoded cleanly before the damage.
                }
                Decoded(threshold, loaded)
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Wake decision policy (unit-testable): strong matches wake at once,
 * borderline matches need a second matching call within seconds, and
 * anything closer to a recorded negative sample is rejected.
 */
internal object WakeMatchPolicy {
    enum class Decision { NONE, CONFIRM_NEEDED, WAKE }

    // Reject when a negative sample is within this factor of the best
    // positive distance (was effectively 1.05, too weak to matter).
    const val NEGATIVE_REJECT_RATIO = 1.25f
    const val STRONG_FRACTION = 0.85f

    fun decide(
        best: Float,
        hits: Int,
        templateCount: Int,
        threshold: Float,
        bestNegative: Float
    ): Decision {
        if (best == Float.MAX_VALUE || hits == 0 || templateCount == 0) {
            return Decision.NONE
        }
        val requiredHits = if (templateCount >= 2) 2 else 1
        if (hits < requiredHits) return Decision.NONE
        if (bestNegative <= best * NEGATIVE_REJECT_RATIO) return Decision.NONE
        return when {
            best <= threshold * STRONG_FRACTION -> Decision.WAKE
            best <= threshold -> Decision.CONFIRM_NEEDED
            else -> Decision.NONE
        }
    }
}

/** MFCC features: 12 cepstral coefficients + their deltas, per-utterance normalized. */
internal object Mfcc {
    const val DIMENSION = 24
    private const val FRAME_SIZE = 400 // 25 ms at 16 kHz
    private const val HOP = 160 // 10 ms
    private const val FFT_SIZE = 512
    private const val MEL_FILTERS = 26
    private const val COEFFS = 12
    private const val SAMPLE_RATE = 16_000f
    private const val LOW_FREQ = 80f
    private const val HIGH_FREQ = 7_600f

    fun extract(pcm: FloatArray): Array<FloatArray> {
        if (pcm.size < FRAME_SIZE) return emptyArray()
        // Pre-emphasis + light DC removal.
        val signal = FloatArray(pcm.size)
        var previous = 0f
        for (i in pcm.indices) {
            signal[i] = pcm[i] - 0.97f * previous
            previous = pcm[i]
        }
        val frameCount = 1 + (signal.size - FRAME_SIZE) / HOP
        val melBank = melFilterBank()
        val base = Array(frameCount) { FloatArray(COEFFS) }
        val window = FloatArray(FRAME_SIZE) {
            (0.54 - 0.46 * cos(2.0 * PI * it / (FRAME_SIZE - 1))).toFloat()
        }
        val real = FloatArray(FFT_SIZE)
        val imag = FloatArray(FFT_SIZE)
        for (frame in 0 until frameCount) {
            real.fill(0f)
            imag.fill(0f)
            val offset = frame * HOP
            for (i in 0 until FRAME_SIZE) {
                real[i] = signal[offset + i] * window[i]
            }
            fft(real, imag)
            val power = FloatArray(FFT_SIZE / 2 + 1) {
                (real[it] * real[it] + imag[it] * imag[it]) / FFT_SIZE
            }
            val melEnergies = FloatArray(MEL_FILTERS) { filter ->
                var sum = 0f
                val weights = melBank[filter]
                for (bin in weights.indices) {
                    if (weights[bin] != 0f) sum += power[bin] * weights[bin]
                }
                ln(max(sum, 1e-10f))
            }
            for (coeff in 0 until COEFFS) {
                var sum = 0.0
                for (filter in 0 until MEL_FILTERS) {
                    sum += melEnergies[filter] *
                        cos(PI * (coeff + 1) * (filter + 0.5) / MEL_FILTERS)
                }
                base[frame][coeff] = sum.toFloat()
            }
        }
        // Append deltas, then normalize each dimension over the utterance
        // so loudness/room differences matter less than the phrase shape.
        val features = Array(frameCount) { frame ->
            FloatArray(DIMENSION) { dim ->
                if (dim < COEFFS) {
                    base[frame][dim]
                } else {
                    val prev = base[max(0, frame - 2)][dim - COEFFS]
                    val next = base[min(frameCount - 1, frame + 2)][dim - COEFFS]
                    (next - prev) * 0.5f
                }
            }
        }
        for (dim in 0 until DIMENSION) {
            var mean = 0f
            for (frame in features) mean += frame[dim]
            mean /= frameCount
            var variance = 0f
            for (frame in features) {
                val d = frame[dim] - mean
                variance += d * d
            }
            val std = sqrt(variance / frameCount).coerceAtLeast(0.35f)
            for (frame in features) {
                frame[dim] = (frame[dim] - mean) / std
            }
        }
        return features
    }

    private fun melFilterBank(): Array<FloatArray> {
        fun hzToMel(hz: Float) = 2595f * kotlin.math.log10(1f + hz / 700f)
        fun melToHz(mel: Float) = 700f * (10f.pow(mel / 2595f) - 1f)
        val lowMel = hzToMel(LOW_FREQ)
        val highMel = hzToMel(HIGH_FREQ)
        val points = FloatArray(MEL_FILTERS + 2) {
            melToHz(lowMel + (highMel - lowMel) * it / (MEL_FILTERS + 1))
        }
        val bins = IntArray(points.size) {
            ((FFT_SIZE + 1) * points[it] / SAMPLE_RATE).toInt()
                .coerceIn(0, FFT_SIZE / 2)
        }
        return Array(MEL_FILTERS) { filter ->
            val weights = FloatArray(FFT_SIZE / 2 + 1)
            val left = bins[filter]
            val center = bins[filter + 1]
            val right = bins[filter + 2]
            for (bin in left until center) {
                if (center > left) weights[bin] = (bin - left).toFloat() / (center - left)
            }
            for (bin in center until right) {
                if (right > center) weights[bin] = (right - bin).toFloat() / (right - center)
            }
            weights
        }
    }

    /** Iterative radix-2 FFT, in place. */
    private fun fft(real: FloatArray, imag: FloatArray) {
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
            val wReal = cos(angle).toFloat()
            val wImag = kotlin.math.sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var curReal = 1f
                var curImag = 0f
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
}

/** Banded dynamic time warping over MFCC sequences. */
internal object Dtw {
    fun distance(a: Array<FloatArray>, b: Array<FloatArray>): Float {
        if (a.isEmpty() || b.isEmpty()) return Float.MAX_VALUE
        val band = max(8, max(a.size, b.size) / 4)
        var previous = FloatArray(b.size + 1) { Float.MAX_VALUE }
        var current = FloatArray(b.size + 1) { Float.MAX_VALUE }
        previous[0] = 0f
        for (i in 1..a.size) {
            current.fill(Float.MAX_VALUE)
            val jStart = max(1, i - band)
            val jEnd = min(b.size, i + band)
            for (j in jStart..jEnd) {
                val cost = euclidean(a[i - 1], b[j - 1])
                val best = min(previous[j], min(current[j - 1], previous[j - 1]))
                if (best != Float.MAX_VALUE) {
                    current[j] = cost + best
                }
            }
            val swap = previous
            previous = current
            current = swap
        }
        val total = previous[b.size]
        if (total == Float.MAX_VALUE) return Float.MAX_VALUE
        return total / (a.size + b.size)
    }

    private fun euclidean(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            // Deltas (second half) weigh less than the cepstra themselves.
            val weight = if (i < a.size / 2) 1f else 0.45f
            val d = a[i] - b[i]
            sum += weight * d * d
        }
        return sqrt(sum)
    }
}
