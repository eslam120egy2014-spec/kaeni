package com.kaeni.assistant.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.kaeni.assistant.util.KaeniDiagnostics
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
        @Volatile var templates: List<Array<FloatArray>> = emptyList(),
        @Volatile var threshold: Float = DEFAULT_THRESHOLD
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
    @Volatile private var thread: Thread? = null
    @Volatile private var recorder: AudioRecord? = null
    // Bumped by every stop()/start()/enroll/clear. A detection or
    // enrollment capture that started under an older generation must
    // never detect, commit a sample, or resurrect cleared templates.
    @Volatile private var generation = 0L
    private val stateLock = Any()
    // Serializes template load/save/clear/commit so a clear racing an
    // enrollment cannot be undone by the enrollment saving afterwards.
    private val dataLock = Any()

    // Confirm-window + cooldown state for repeated calls; pure and
    // unit-tested (WakeConfirmTracker below).
    private val confirmTracker = WakeConfirmTracker()
    @Volatile private var lastNearMissLogMs = 0L
    // Session-only auto-negatives: near-miss segments that were
    // structurally rejected (tail-only / wrong duration / faint)
    // are remembered for this listening session so the same TV /
    // video sound cannot keep crossing the gate. In-memory only:
    // they die with the session and can never permanently poison
    // his real call the way a persisted bad sample could.
    private val sessionNegatives = ArrayDeque<Array<FloatArray>>()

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
        synchronized(dataLock) { loadTemplates() }
    }

    fun start() {
        val gen: Long
        synchronized(stateLock) {
            val existing = thread
            if (running && existing != null && existing.isAlive) return
            // A dead detection thread must never leave `running` stuck
            // true with nobody listening (the old silent-death bug).
            running = false
            thread = null
            if (templateCount == 0) {
                onStatusSafely(
                    "محتاج تسجل «يا كائني» أو كلمتك ٣ مرات من الإعدادات الأول"
                )
                return
            }
            generation++
            gen = generation
            // A fresh listening session must never inherit the last
            // cycle's cooldown: calling again right after Kaeni
            // slept/errored used to be swallowed for 2.5 s, which
            // read exactly as «بندهله مش بيرد».
            confirmTracker.resetForNewSession()
            running = true
            thread = Thread({ detectionLoop(gen) }, "kaeni-wake-word").apply {
                isDaemon = true
                start()
            }
        }
        val negNote = if (negativeTemplateCount > 0) " (مع فلتر $negativeTemplateCount عينة غلط)" else ""
        onStatusSafely(
            "بيسمع " + enrolledPhraseNames().joinToString(" أو ") { "«$it»" } +
                " على الجهاز$negNote، والموبايل مفتوح أو مقفول"
        )
    }

    fun stop() {
        val rec: AudioRecord?
        synchronized(stateLock) {
            generation++
            running = false
            rec = recorder
            recorder = null
            thread = null
        }
        // Stopping/releasing the recorder is what unblocks a capture
        // thread parked in read(); the generation bump above makes
        // sure that thread (even if it wakes up late, in MFCC/match)
        // cannot detect or commit anything after this stop. We do not
        // join on the caller's thread: stop() is called from the main
        // thread and a long join froze the face, while 700 ms was too
        // short to guarantee anything. Identity + generation guards
        // make the late thread harmless instead.
        try { rec?.stop() } catch (_: Exception) {}
        try { rec?.release() } catch (_: Exception) {}
    }

    private fun onStatusSafely(message: String) {
        try { onStatus(message) } catch (_: Exception) {}
    }

    private fun isCurrent(gen: Long): Boolean = gen == generation

    /**
     * Record one enrollment sample of [phrase] (blocking; call off the
     * main thread). Detection must be stopped first so the mic is free.
     * Returns a user-facing Arabic message.
     */
    fun enrollOne(phrase: WakePhrase): String {
        val name = phraseName(phrase)
        stop()
        val gen = generation
        val capture = captureSpeechSegment(timeoutMs = ENROLL_TIMEOUT_MS, gen = gen)
        if (capture.truncated) {
            return "الكلام كان طويل قوي، قول «$name» بس لوحدها من غير جملة بعدها"
        }
        val pcm = capture.pcm
            ?: return "مسمعتش حاجة واضحة، قرب من الموبايل وقول «$name» تاني"
        if (!isCurrent(gen)) return "التسجيل اتلغى، جرب تاني"
        val features = Mfcc.extract(pcm)
        if (features.size < MIN_FEATURE_FRAMES) {
            return "الصوت قصير قوي، قول «$name» بوضوح وبهدوء"
        }
        val data = phrases.getValue(phrase)
        synchronized(dataLock) {
            // A clear/stop that landed while we were recording or
            // extracting must win: never resurrect cleared samples.
            if (!isCurrent(gen)) return "التسجيل اتلغى، جرب تاني"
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
    }

    /** Record one negative (false-wake) sample to help reject similar words or TV noise. */
    fun enrollNegative(): String {
        stop()
        val gen = generation
        val pcm = captureSpeechSegment(timeoutMs = ENROLL_TIMEOUT_MS, gen = gen).pcm
            ?: return "مسمعتش حاجة واضحة، قول كلمة بتصحيه غلط وجرب تاني"
        if (!isCurrent(gen)) return "التسجيل اتلغى، جرب تاني"
        val features = Mfcc.extract(pcm)
        if (features.size < MIN_FEATURE_FRAMES) {
            return "الصوت قصير قوي، جرب تقول الجملة اللي بتصحيه غلط تاني"
        }
        synchronized(dataLock) {
            if (!isCurrent(gen)) return "التسجيل اتلغى، جرب تاني"
            val previous = negativeData.templates
            val updated = (negativeData.templates + listOf(features)).takeLast(MAX_NEGATIVE_TEMPLATES)
            negativeData.templates = updated
            if (!saveTemplates(negativeData)) {
                negativeData.templates = previous
                return "عينة الرفض ما اتحفظتش على الموبايل، جرب تاني"
            }
            return "تمام، ضفت عينة رفض (${updated.size}). مش هيصحى على الصوت الشبيه ده!"
        }
    }

    fun clearNegativeTemplates(): String {
        stop()
        val deleted = synchronized(dataLock) {
            negativeData.templates = emptyList()
            deleteTemplateFiles(negativeData)
        }
        return if (deleted) {
            "اتمسحت عينات الرفض."
        } else {
            "معرفتش أمسح عينات الرفض من الموبايل، جرب تاني"
        }
    }

    fun clearTemplates(phrase: WakePhrase): String {
        val name = phraseName(phrase)
        stop()
        val data = phrases.getValue(phrase)
        val deleted = synchronized(dataLock) {
            data.templates = emptyList()
            data.threshold = DEFAULT_THRESHOLD
            deleteTemplateFiles(data)
        }
        return if (deleted) {
            "اتمسحت عينات «$name»، سجلها ٣ مرات من جديد لو عايزها"
        } else {
            "معرفتش أمسح عينات «$name» من الموبايل، جرب تاني"
        }
    }

    // ---- Detection loop ----

    private fun detectionLoop(gen: Long) {
        var consecutiveErrors = 0
        while (running && isCurrent(gen)) {
            try {
                val capture = captureSpeechSegment(timeoutMs = 0L, gen = gen)
                if (!running || !isCurrent(gen)) break
                val pcm = capture.pcm
                if (pcm == null) {
                    if (capture.recorderError) {
                        // Mic revoked / busy / recorder died: back off
                        // and retry instead of dying silently with
                        // `running` still true, and never busy-spin.
                        consecutiveErrors++
                        if (consecutiveErrors == 1 ||
                            consecutiveErrors % 20 == 0
                        ) {
                            KaeniDiagnostics.log(
                                "wake_mic_error",
                                "streak=$consecutiveErrors"
                            )
                        }
                        if (consecutiveErrors == 3 || consecutiveErrors % 20 == 0) {
                            onStatusSafely(
                                "الميكروفون مش متاح دلوقتي للصحيان، هيحاول تاني لوحده"
                            )
                        }
                        val backoffMs = minOf(
                            500L shl minOf(consecutiveErrors - 1, 4),
                            8_000L
                        )
                        try { Thread.sleep(backoffMs) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                consecutiveErrors = 0
                if (capture.truncated) {
                    // Continuous speech that hit the segment cap
                    // (a video sentence, TV dialogue) is not an
                    // isolated call, however it ends — «جملة
                    // بتنتهي بكاف أو كو» must never wake him.
                    // Never even match it.
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastNearMissLogMs >=
                        NEAR_MISS_LOG_THROTTLE_MS
                    ) {
                        lastNearMissLogMs = nowMs
                        KaeniDiagnostics.log(
                            "wake_reject",
                            "reason=continuous_speech_truncated " +
                                "speech_ms=${capture.speechMs}"
                        )
                    }
                    continue
                }
                val features = Mfcc.extract(pcm)
                if (features.size < MIN_FEATURE_FRAMES) continue
                if (!running || !isCurrent(gen)) break
                val outcome = matchDecision(
                    features, capture.segmentRms, capture.peakRms,
                    capture.noiseFloor, capture.speechMs
                )
                val now = System.currentTimeMillis()
                logNearMiss(outcome, capture, now)
                learnSessionNegative(features, outcome)
                if (confirmTracker.onDecision(outcome.decision, now)) {
                    KaeniDiagnostics.log(
                        "wake_detected",
                        "reason=${outcome.reason} " +
                            "confidence=${"%.2f".format(outcome.confidence)} " +
                            "ratio=${"%.2f".format(outcome.bestRatio)} " +
                            "hits=${outcome.hits}/${outcome.templateCount} " +
                            "rms=${"%.3f".format(capture.segmentRms)} " +
                            "peak=${"%.3f".format(capture.peakRms)} " +
                            "noise=${"%.3f".format(capture.noiseFloor)} " +
                            "speech_ms=${capture.speechMs}"
                    )
                    synchronized(stateLock) {
                        if (!isCurrent(gen)) return
                        running = false
                        if (thread === Thread.currentThread()) thread = null
                    }
                    try { onDetected() } catch (_: Exception) {}
                    break
                }
            } catch (_: Exception) {
                if (!running || !isCurrent(gen)) break
                consecutiveErrors++
                try { Thread.sleep(500L) } catch (_: InterruptedException) {}
            }
        }
        synchronized(stateLock) {
            if (thread === Thread.currentThread()) {
                thread = null
                if (isCurrent(gen)) running = false
            }
        }
    }

    /** One phrase's match result, with the numbers diagnostics need
     *  to explain a call that did not wake him. Ratios are relative
     *  to the effective threshold (1.0 = exactly at the gate). */
    internal class MatchOutcome(
        val decision: WakeMatchPolicy.Decision,
        val bestRatio: Float,
        val hits: Int,
        val templateCount: Int,
        val negativeRatio: Float,
        /** Why this segment was accepted/rejected, for diagnostics. */
        val reason: String = "no_templates"
    ) {
        /** 1.0 = perfect match, 0.0 = at/over the gate. */
        val confidence: Float
            get() = if (bestRatio == Float.MAX_VALUE) 0f
            else (1f - bestRatio).coerceIn(0f, 1f)
    }

    private fun matchDecision(
        features: Array<FloatArray>,
        segmentRms: Float,
        peakRms: Float,
        noiseFloor: Float,
        speechMs: Long
    ): MatchOutcome {
        var result: MatchOutcome? = null
        for (phrase in WakePhrase.entries) {
            val outcome = matchPhrase(
                features, phrase, segmentRms, peakRms, noiseFloor,
                speechMs
            )
            if (outcome.decision == WakeMatchPolicy.Decision.WAKE) {
                return outcome
            }
            // Keep the closest call for diagnostics / confirmation.
            if (result == null || outcome.bestRatio < result.bestRatio) {
                result = outcome
            }
        }
        return result ?: MatchOutcome(
            WakeMatchPolicy.Decision.NONE, Float.MAX_VALUE, 0, 0,
            Float.MAX_VALUE
        )
    }

    /**
     * A plausible call that did not wake him must leave a written
     * reason («سبب عدم الرد»): how close it was, how many templates
     * agreed, and whether a negative sample vetoed it. Throttled
     * and only for near misses, so TV chatter cannot flood the log.
     * Numbers only — never speech content.
     */
    private fun logNearMiss(
        outcome: MatchOutcome,
        capture: CaptureOutcome,
        nowMs: Long
    ) {
        if (outcome.decision == WakeMatchPolicy.Decision.WAKE) return
        // Structural rejects (tail-only shape, wrong duration, low
        // energy) are exactly the video false-wake family: log
        // them even when the DTW distance itself was not close.
        val structural = outcome.reason in STRUCTURAL_REJECT_REASONS
        if (!structural && outcome.bestRatio > NEAR_MISS_RATIO) return
        if (nowMs - lastNearMissLogMs < NEAR_MISS_LOG_THROTTLE_MS) return
        lastNearMissLogMs = nowMs
        KaeniDiagnostics.log(
            "wake_reject",
            "reason=${outcome.reason} " +
                "confidence=${"%.2f".format(outcome.confidence)} " +
                "ratio=${"%.2f".format(outcome.bestRatio)} " +
                "hits=${outcome.hits}/${outcome.templateCount} " +
                "neg=${"%.2f".format(outcome.negativeRatio)} " +
                "rms=${"%.3f".format(capture.segmentRms)} " +
                "peak=${"%.3f".format(capture.peakRms)} " +
                "noise=${"%.3f".format(capture.noiseFloor)} " +
                "speech_ms=${capture.speechMs}"
        )
    }

    private fun matchPhrase(
        features: Array<FloatArray>,
        phrase: WakePhrase,
        segmentRms: Float,
        peakRms: Float,
        noiseFloor: Float,
        speechMs: Long
    ): MatchOutcome {
        val data = phrases.getValue(phrase)
        val templates = data.templates
        val negativeTemplates = negativeData.templates
        if (templates.isEmpty()) {
            return MatchOutcome(
                WakeMatchPolicy.Decision.NONE, Float.MAX_VALUE, 0, 0,
                Float.MAX_VALUE, reason = "no_templates"
            )
        }
        // A short phrase («يا كو») is the false-wake magnet: any
        // video sentence ending in كاف/«كو» resembles its tail.
        // It gets a tighter gate, tighter duration windows, an
        // energy floor and a full-phrase shape check below, while
        // the main phrase keeps the looser missed-call tuning.
        val shortPhrase = phrase == WakePhrase.CUSTOM &&
            isShortPhrase(customPhraseName)
        val strictness = if (shortPhrase) SHORT_PHRASE_STRICTNESS else 1f
        val threshold = WakeMatchPolicy.thresholdFor(
            calibrated = data.threshold,
            sensitivity = sensitivity,
            strictness = strictness
        )
        var hits = 0
        var nearHits = 0
        var best = Float.MAX_VALUE
        var bestTemplate: Array<FloatArray>? = null
        var durationRejected = 0
        for (template in templates) {
            val frameRatio = features.size.toFloat() / template.size.toFloat()
            if (!WakeMatchPolicy.durationRatioAllowed(frameRatio, shortPhrase) ||
                !WakeMatchPolicy.speechDurationAllowed(
                    speechMs, template.size, shortPhrase
                )
            ) {
                // Too short = just the final word («كو» alone);
                // too long = a whole video sentence. Neither is
                // the full call phrase, whatever its ending.
                durationRejected++
                continue
            }
            val distance = Dtw.distance(features, template)
            if (distance < best) {
                best = distance
                bestTemplate = template
            }
            if (distance <= threshold) {
                hits++
            } else if (distance <= threshold * NEAR_HIT_FACTOR) {
                nearHits++
            }
        }
        var bestNeg = Float.MAX_VALUE
        // Session auto-negatives veto only when clearly closer
        // than the positive match (see WakeMatchPolicy), so a
        // learned TV sound cannot swallow his real call.
        var bestSessionNeg = Float.MAX_VALUE
        synchronized(sessionNegatives) {
            for (neg in sessionNegatives) {
                val ratio = features.size.toFloat() / neg.size.toFloat()
                if (ratio < 0.45f || ratio > 2.2f) continue
                val d = Dtw.distance(features, neg)
                if (d < bestSessionNeg) bestSessionNeg = d
            }
        }
        for (neg in negativeTemplates) {
            val ratio = features.size.toFloat() / neg.size.toFloat()
            if (ratio < 0.45f || ratio > 2.2f) continue
            val d = Dtw.distance(features, neg)
            if (d < bestNeg) bestNeg = d
        }
        // One template inside the gate plus another just outside it
        // is still two samples of his voice agreeing this was the
        // phrase; requiring both strictly inside was a common
        // silent miss. The best distance itself must still pass.
        val effectiveHits = if (hits == 1 && nearHits >= 1) 2 else hits
        // Full-phrase shape: the beginning («يا…») and the ending
        // must both resemble the enrolled phrase. A segment that
        // only matches the tail (…كاف / …كو) is rejected here
        // even when whole-segment DTW warped it inside the gate.
        val shapeOk = bestTemplate == null || WakeShapePolicy.headTailOk(
            features, bestTemplate, threshold, shortPhrase
        )
        val energyOk = WakeMatchPolicy.energyOk(
            segmentRms, peakRms, noiseFloor, shortPhrase
        )
        val decision = WakeMatchPolicy.decide(
            best = best,
            hits = effectiveHits,
            templateCount = templates.size,
            threshold = threshold,
            bestNegative = bestNeg,
            bestSessionNegative = bestSessionNeg,
            shortPhrase = shortPhrase,
            shapeOk = shapeOk,
            energyOk = energyOk
        )
        val reason = when {
            decision == WakeMatchPolicy.Decision.WAKE -> "full_phrase_match"
            decision == WakeMatchPolicy.Decision.CONFIRM_NEEDED ->
                "borderline_needs_second_call"
            bestTemplate == null && durationRejected > 0 ->
                "duration_mismatch_tail_or_sentence"
            !shapeOk -> "tail_only_shape_mismatch"
            !energyOk -> "low_energy"
            bestSessionNeg <= best * WakeMatchPolicy.SESSION_NEGATIVE_RATIO ->
                "session_negative_veto"
            bestNeg <= best * WakeMatchPolicy.NEGATIVE_REJECT_RATIO ->
                "negative_sample_veto"
            effectiveHits < 2 && templates.size >= 2 ->
                "only_${effectiveHits}_template_hit"
            else -> "distance_above_threshold"
        }
        return MatchOutcome(
            decision = decision,
            bestRatio = if (best == Float.MAX_VALUE) {
                Float.MAX_VALUE
            } else {
                best / threshold
            },
            hits = effectiveHits,
            templateCount = templates.size,
            negativeRatio = if (bestNeg == Float.MAX_VALUE) {
                Float.MAX_VALUE
            } else {
                bestNeg / threshold
            },
            reason = reason
        )
    }

    /**
     * Remember a structurally-rejected near miss for this session.
     * Only segments that came close (ratio <= 1.30) yet were
     * rejected for shape/duration/energy are learned — those are
     * the repeating TV/video sounds. A genuine call that merely
     * scored borderline is never learned against himself.
     */
    private fun learnSessionNegative(
        features: Array<FloatArray>,
        outcome: MatchOutcome
    ) {
        if (outcome.decision != WakeMatchPolicy.Decision.NONE) return
        if (outcome.reason !in STRUCTURAL_REJECT_REASONS) return
        if (outcome.bestRatio > AUTO_NEGATIVE_MAX_RATIO) return
        synchronized(sessionNegatives) {
            // Dedupe: the same repeating sound is stored once.
            for (existing in sessionNegatives) {
                val ratio = features.size.toFloat() / existing.size.toFloat()
                if (ratio in 0.7f..1.4f &&
                    Dtw.distance(features, existing) < AUTO_NEGATIVE_DEDUPE_DISTANCE
                ) {
                    return
                }
            }
            sessionNegatives.addLast(features)
            while (sessionNegatives.size > MAX_SESSION_NEGATIVES) {
                sessionNegatives.removeFirst()
            }
        }
        KaeniDiagnostics.log(
            "wake_auto_negative",
            "reason=${outcome.reason} " +
                "ratio=${"%.2f".format(outcome.bestRatio)} " +
                "stored=${synchronized(sessionNegatives) { sessionNegatives.size }}"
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

    private class CaptureOutcome(
        val pcm: FloatArray?,
        val recorderError: Boolean,
        /** Segment hit the length cap: continuous speech, not a call. */
        val truncated: Boolean = false,
        val segmentRms: Float = 0f,
        /** Loudest 20 ms chunk RMS inside the segment. */
        val peakRms: Float = 0f,
        val noiseFloor: Float = 0f,
        /** Span of actual loud speech inside the segment, ms. */
        val speechMs: Long = 0L
    )

    /**
     * Capture one speech segment with an energy VAD.
     * timeoutMs = 0 means wait indefinitely (detection loop; stop()
     * breaks it by releasing the recorder and bumping [gen]).
     * A null pcm with recorderError=false is ordinary silence / a
     * too-short noise / timeout; recorderError=true means the mic
     * itself failed and the caller must back off, not spin or die.
     */
    @SuppressLint("MissingPermission")
    private fun createAudioRecordWithFallback(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )
        for (source in sources) {
            val candidate = try {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (_: Exception) {
                null
            }
            if (candidate != null) {
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate
                }
                try { candidate.release() } catch (_: Exception) {}
            }
        }
        return null
    }

    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO first
    private fun captureSpeechSegment(timeoutMs: Long, gen: Long): CaptureOutcome {
        fun stopped(): Boolean = !isCurrent(gen) || (timeoutMs == 0L && !running)
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return CaptureOutcome(null, recorderError = true)
        val bufferSize = max(minBuffer, CHUNK_SAMPLES * 4)
        val rec = createAudioRecordWithFallback(bufferSize)
            ?: return CaptureOutcome(null, recorderError = true)
        // Register under stateLock so a stop() racing recorder
        // creation either sees this recorder (and stops it) or has
        // already bumped the generation (and we never start it).
        synchronized(stateLock) {
            if (stopped()) {
                try { rec.release() } catch (_: Exception) {}
                return CaptureOutcome(null, recorderError = false)
            }
            recorder = rec
        }
        val chunk = ShortArray(CHUNK_SAMPLES)
        val preRoll = ArrayDeque<FloatArray>()
        val segment = mutableListOf<Float>()
        var noiseFloor = INITIAL_NOISE_FLOOR
        var noiseAtOnset = INITIAL_NOISE_FLOOR
        var inSpeech = false
        var speechSamples = 0
        var samplesRead = 0L
        var firstSpeechSample = -1L
        var lastSpeechSampleEnd = 0L
        var silenceChunks = 0
        var peakRms = 0f
        var consecutiveBadReads = 0
        val startedAt = System.currentTimeMillis()
        try {
            rec.startRecording()
            if (stopped()) return CaptureOutcome(null, recorderError = false)
            while (true) {
                if (stopped()) return CaptureOutcome(null, recorderError = false)
                if (timeoutMs > 0 && System.currentTimeMillis() - startedAt > timeoutMs) {
                    return CaptureOutcome(null, recorderError = false)
                }
                val read = rec.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (stopped()) return CaptureOutcome(null, recorderError = false)
                    // Never busy-spin on a dead/busy recorder.
                    consecutiveBadReads++
                    if (consecutiveBadReads >= MAX_BAD_READS) {
                        return CaptureOutcome(null, recorderError = true)
                    }
                    try { Thread.sleep(25L) } catch (_: InterruptedException) {}
                    continue
                }
                consecutiveBadReads = 0
                val chunkStartSample = samplesRead
                samplesRead += read
                val floats = FloatArray(read) { chunk[it] / 32768f }
                val rms = sqrt(floats.sumOf { (it * it).toDouble() } / read).toFloat()
                val speechThreshold = WakeVadPolicy.speechThreshold(noiseFloor)
                if (!inSpeech) {
                    // Track the room's noise floor only while quiet.
                    if (rms < speechThreshold) {
                        noiseFloor = WakeVadPolicy.nextNoiseFloor(
                            noiseFloor, rms
                        )
                    }
                    preRoll.addLast(floats)
                    while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    if (rms >= speechThreshold) {
                        inSpeech = true
                        noiseAtOnset = noiseFloor
                        if (firstSpeechSample < 0L) {
                            firstSpeechSample = chunkStartSample
                        }
                        lastSpeechSampleEnd = samplesRead
                        silenceChunks = 0
                        for (c in preRoll) segment.addAll(c.asIterable())
                        speechSamples = segment.size
                    }
                } else {
                    if (rms > peakRms) peakRms = rms
                    segment.addAll(floats.asIterable())
                    if (rms >= WakeVadPolicy.silenceThreshold(noiseAtOnset)) {
                        silenceChunks = 0
                        speechSamples = segment.size
                        lastSpeechSampleEnd = samplesRead
                    } else {
                        silenceChunks++
                    }
                    val longEnough = speechSamples >= MIN_SPEECH_SAMPLES
                    val ended = silenceChunks >= END_SILENCE_CHUNKS && longEnough
                    val tooLong = segment.size >= MAX_SEGMENT_SAMPLES
                    if (ended || tooLong) {
                        if (!longEnough) return CaptureOutcome(null, recorderError = false)
                        val pcm = segment.toFloatArray()
                        val segmentRms = sqrt(
                            pcm.sumOf { (it * it).toDouble() } / pcm.size
                        ).toFloat()
                        // SNR gate: constant room/TV noise that merely
                        // crossed a capped threshold is not speech.
                        // Rejecting it here also stops the noise floor
                        // from being the only line of defence.
                        if (!WakeVadPolicy.isSpeechSegment(segmentRms, noiseAtOnset)) {
                            return CaptureOutcome(null, recorderError = false)
                        }
                        val speechMs = if (firstSpeechSample >= 0L) {
                            (lastSpeechSampleEnd - firstSpeechSample) *
                                1000L / SAMPLE_RATE
                        } else {
                            0L
                        }
                        return CaptureOutcome(
                            pcm,
                            recorderError = false,
                            truncated = tooLong && !ended,
                            segmentRms = segmentRms,
                            peakRms = peakRms,
                            noiseFloor = noiseAtOnset,
                            speechMs = speechMs
                        )
                    }
                }
            }
        } catch (_: Exception) {
            return CaptureOutcome(null, recorderError = !stopped())
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            synchronized(stateLock) {
                if (recorder === rec) recorder = null
            }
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
        val main = readTemplateFile(data.file)
        val backup = readTemplateFile(backupFile(data))
        // A partially-corrupt main file (some templates decoded, tail
        // lost) must not shadow a complete .bak: pick whichever copy
        // actually holds more usable samples, preferring a complete
        // file, then the main file, on ties.
        val chosen = when {
            main == null -> backup
            backup == null -> main
            backup.templates.size > main.templates.size -> backup
            backup.templates.size == main.templates.size &&
                backup.complete && !main.complete -> backup
            else -> main
        }
        if (chosen == null) {
            data.templates = emptyList()
            data.threshold = DEFAULT_THRESHOLD
            return
        }
        data.templates = chosen.templates
        data.threshold = chosen.threshold.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        if (chosen === backup && chosen.templates.isNotEmpty()) {
            // Restore the good copy over the damaged main file.
            // saveTemplates only refreshes .bak from a complete main
            // file, so this cannot overwrite the good backup with
            // the partial main it is repairing.
            saveTemplates(data)
        }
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
    private fun saveTemplates(data: PhraseData): Boolean = synchronized(dataLock) {
        // Unique temp per save: a single shared .tmp let concurrent
        // saves/clears clobber each other mid-write.
        val tmp = File(
            appContext.filesDir,
            data.file.name + "." + System.nanoTime() + ".tmp"
        )
        try {
            val bytes = WakeTemplateCodec.encode(data.threshold, data.templates)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            // Only a complete main file may become the backup; copying
            // a partial main over a good .bak destroyed the last
            // intact copy of the user's samples.
            val existing = if (data.file.exists()) readTemplateFile(data.file) else null
            if (existing != null && existing.complete && existing.templates.isNotEmpty()) {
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
            verified != null && verified.complete &&
                verified.templates.size == data.templates.size
        } catch (_: Exception) {
            false
        } finally {
            try { if (tmp.exists()) tmp.delete() } catch (_: Exception) {}
        }
    }

    /** True only when every copy is actually gone from disk. */
    private fun deleteTemplateFiles(data: PhraseData): Boolean {
        val targets = mutableListOf(data.file, backupFile(data))
        try {
            appContext.filesDir.listFiles { f ->
                f.name.startsWith(data.file.name + ".") && f.name.endsWith(".tmp")
            }?.let { targets.addAll(it) }
        } catch (_: Exception) {
        }
        var allGone = true
        for (f in targets) {
            try {
                if (f.exists() && !f.delete()) allGone = false
            } catch (_: Exception) {
                allGone = false
            }
            if (f.exists()) allGone = false
        }
        return allGone
    }

    companion object {
        const val RECOMMENDED_TEMPLATES = 3
        private const val MAX_TEMPLATES = 5
        private const val MAX_NEGATIVE_TEMPLATES = 8
        private const val NEAR_HIT_FACTOR = 1.18f
        private const val NEAR_MISS_RATIO = 1.4f
        private const val NEAR_MISS_LOG_THROTTLE_MS = 10_000L
        private val STRUCTURAL_REJECT_REASONS = setOf(
            "duration_mismatch_tail_or_sentence",
            "tail_only_shape_mismatch",
            "low_energy"
        )
        private const val MAX_SESSION_NEGATIVES = 12
        private const val AUTO_NEGATIVE_MAX_RATIO = 1.30f
        private const val AUTO_NEGATIVE_DEDUPE_DISTANCE = 1.2f
        private const val TEMPLATE_FILE_NAME = "kaeni_wake_templates.bin"
        private const val CUSTOM_TEMPLATE_FILE_NAME = "kaeni_wake_custom_templates.bin"
        private const val NEGATIVE_TEMPLATE_FILE_NAME = "kaeni_wake_negative_templates.bin"
        // Short custom phrases get a tighter threshold (false-wake guard).
        private const val SHORT_PHRASE_MAX_CHARS = 6
        // Was 0.88; video sentences ending in كاف/«كو» still
        // crossed it, so the short phrase gate tightened.
        private const val SHORT_PHRASE_STRICTNESS = 0.76f
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 320 // 20 ms
        private const val PRE_ROLL_CHUNKS = 12 // 240 ms before speech onset
        // 480 ms of quiet ends a segment: a small pause inside
        // «يا… كائني» must not split the call into two halves
        // that each match nothing.
        private const val END_SILENCE_CHUNKS = 24
        private const val MIN_SPEECH_SAMPLES = SAMPLE_RATE * 45 / 100 // 0.45 s
        private const val MAX_SEGMENT_SAMPLES = SAMPLE_RATE * 27 / 10 // 2.7 s
        private const val MIN_FEATURE_FRAMES = 22
        private const val MAX_FEATURE_FRAMES = 400
        private const val ENROLL_TIMEOUT_MS = 8_000L
        private const val MAX_BAD_READS = 20 // ~0.5 s of dead reads
        private const val INITIAL_NOISE_FLOOR = 0.004f
        private const val DEFAULT_SENSITIVITY = 0.45f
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

    data class Decoded(
        val threshold: Float,
        val templates: List<Array<FloatArray>>,
        /** False when the tail was truncated/corrupt: usable, but a
         *  complete backup holding at least as many samples wins. */
        val complete: Boolean = true
    )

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
                val rawCount = input.readInt()
                val count = rawCount.coerceIn(0, maxTemplates)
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
                Decoded(
                    threshold = threshold,
                    templates = loaded,
                    complete = rawCount in 0..maxTemplates &&
                        loaded.size == count &&
                        threshold.isFinite()
                )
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
    // Was 0.85: too many genuine calls landed in the silent
    // borderline band and needed a second call he did not know
    // was required. 0.90 still keeps a confirm band above it.
    const val STRONG_FRACTION = 0.84f

    /**
     * Effective distance gate. The previous factor
     * (0.78 + sensitivity*0.22, i.e. 0.90x the calibrated
     * threshold at the default 55% slider) was tuned against
     * false wakes and overshot into missed calls; 0.84 + 0.22*s
     * (0.96x at default) recovers them while the two-template
     * agreement, negative veto and confirm band still guard
     * against self-waking. The slider still loosens/tightens.
     */
    fun thresholdFor(
        calibrated: Float,
        sensitivity: Float,
        strictness: Float = 1f
    ): Float = calibrated *
        (0.78f + sensitivity.coerceIn(0f, 1f) * 0.20f) * strictness

    // Short phrases («يا كو») wake immediately only on a clearly
    // strong match; anything merely inside the gate needs a second
    // call. Video speech ending in كاف/«كو» lives in that band.
    const val SHORT_STRONG_FRACTION = 0.78f

    /**
     * Segment/template frame-count window. Short phrases get a
     * tight window: a lone final word is too short, a video
     * sentence too long, and neither is the full phrase.
     */
    fun durationRatioAllowed(ratio: Float, shortPhrase: Boolean): Boolean =
        if (shortPhrase) ratio in 0.74f..1.32f else ratio in 0.62f..1.55f

    /**
     * Actual loud-speech span vs the template's speech span
     * (template frames include ~0.66 s of pre-roll/silence
     * padding). This is the sharper tail-word test: «كو» alone
     * speaks for ~0.3 s where «يا كو» speaks for ~0.7 s, however
     * much silence padding surrounds both segments.
     */
    fun speechDurationAllowed(
        candidateSpeechMs: Long,
        templateFrames: Int,
        shortPhrase: Boolean
    ): Boolean {
        if (candidateSpeechMs <= 0L) return true // unknown: don't guess
        val templateSpeechMs =
            ((templateFrames - PADDING_FRAMES) * 10L).coerceAtLeast(250L)
        val ratio = candidateSpeechMs.toFloat() / templateSpeechMs.toFloat()
        return if (shortPhrase) {
            ratio in 0.66f..1.45f
        } else {
            ratio in 0.55f..1.65f
        }
    }

    private const val PADDING_FRAMES = 66

    /**
     * Energy floor for EVERY phrase (0.14.6): «مع أقل صوت يشتغل»
     * — the main phrase previously had no floor at all, and MFCC
     * per-utterance normalization makes a faint room sound look
     * like the phrase shape. A real call, even from across the
     * room, is clearly above the room floor in both average and
     * peak energy; a faint TV tail or a light noise is not.
     * Short phrases keep the stricter floor.
     */
    fun energyOk(
        segmentRms: Float,
        peakRms: Float,
        noiseFloor: Float,
        shortPhrase: Boolean
    ): Boolean {
        val avgFloor = if (shortPhrase) {
            max(0.026f, noiseFloor * 2.4f)
        } else {
            max(0.020f, noiseFloor * 2.0f)
        }
        val peakFloor = if (shortPhrase) {
            max(0.045f, noiseFloor * 3.6f)
        } else {
            max(0.036f, noiseFloor * 3.0f)
        }
        // peakRms == 0 means unknown (older callers/tests): judge
        // on the average alone rather than guessing.
        return segmentRms >= avgFloor &&
            (peakRms <= 0f || peakRms >= peakFloor)
    }

    /** Session auto-negatives must be clearly closer to veto. */
    const val SESSION_NEGATIVE_RATIO = 0.80f

    fun decide(
        best: Float,
        hits: Int,
        templateCount: Int,
        threshold: Float,
        bestNegative: Float,
        bestSessionNegative: Float = Float.MAX_VALUE,
        shortPhrase: Boolean = false,
        /** Beginning AND ending resemble the enrolled phrase. */
        shapeOk: Boolean = true,
        energyOk: Boolean = true
    ): Decision {
        if (best == Float.MAX_VALUE || hits == 0 || templateCount == 0) {
            return Decision.NONE
        }
        // Tail-only matches (…كاف / …كو) and faint short-phrase
        // segments are rejected outright, not confirmable: a
        // video repeating the ending must never add up to a wake.
        if (!shapeOk || !energyOk) return Decision.NONE
        val requiredHits = if (templateCount >= 2) 2 else 1
        if (hits < requiredHits) return Decision.NONE
        if (bestNegative <= best * NEGATIVE_REJECT_RATIO) return Decision.NONE
        if (bestSessionNegative <= best * SESSION_NEGATIVE_RATIO) {
            return Decision.NONE
        }
        val strongFraction = if (shortPhrase) {
            SHORT_STRONG_FRACTION
        } else {
            STRONG_FRACTION
        }
        return when {
            best <= threshold * strongFraction -> Decision.WAKE
            best <= threshold -> Decision.CONFIRM_NEEDED
            else -> Decision.NONE
        }
    }
}

/**
 * Full-phrase shape check (unit-testable): the head slice
 * («يا…») and the tail slice (…«كو»/…«كائني») of the candidate
 * must each resemble the enrolled template's corresponding
 * slice. Whole-segment DTW alone can warp a video sentence
 * ending in كاف/«كو» inside the gate; its beginning does not
 * sound like the start of his call, and that is what this
 * catches. Slices skip the silence padding at both ends.
 */
internal object WakeShapePolicy {
    fun headTailOk(
        features: Array<FloatArray>,
        template: Array<FloatArray>,
        threshold: Float,
        shortPhrase: Boolean
    ): Boolean {
        if (features.isEmpty() || template.isEmpty()) return false
        val headFactor = if (shortPhrase) 1.05f else 1.15f
        val tailFactor = if (shortPhrase) 1.00f else 1.10f
        val headDistance = Dtw.distance(
            slice(features, 0.15f, 0.40f),
            slice(template, 0.15f, 0.40f)
        )
        if (headDistance > threshold * headFactor) return false
        val tailDistance = Dtw.distance(
            slice(features, 0.60f, 0.85f),
            slice(template, 0.60f, 0.85f)
        )
        return tailDistance <= threshold * tailFactor
    }

    private fun slice(
        frames: Array<FloatArray>,
        fromFraction: Float,
        toFraction: Float
    ): Array<FloatArray> {
        val from = (frames.size * fromFraction).toInt()
            .coerceIn(0, frames.size - 1)
        val to = (frames.size * toFraction).toInt()
            .coerceIn(from + 1, frames.size)
        return frames.copyOfRange(from, to)
    }
}

/** Pure VAD thresholds (unit-testable). */
internal object WakeVadPolicy {
    private const val MIN_SPEECH_RMS = 0.022f
    // Was 3.2: a call from across the room sat under 3.2x the
    // tracked floor and never even became a segment.
    private const val SPEECH_RATIO = 3.6f
    // Cap the onset threshold: in a loud room noiseFloor*ratio grew
    // past normal speech level and the engine went deaf. The SNR
    // gate below, not an ever-rising threshold, rejects the noise.
    private const val MAX_SPEECH_RMS = 0.08f
    private const val SNR_RATIO = 1.9f

    fun speechThreshold(noiseFloor: Float): Float =
        max(noiseFloor * SPEECH_RATIO, MIN_SPEECH_RMS).coerceAtMost(MAX_SPEECH_RMS)

    fun silenceThreshold(noiseFloor: Float): Float =
        max(noiseFloor * 1.8f, MIN_SPEECH_RMS * 0.75f)

    fun isSpeechSegment(segmentRms: Float, noiseFloor: Float): Boolean =
        segmentRms >= max(MIN_SPEECH_RMS * 0.9f, noiseFloor * SNR_RATIO)

    /**
     * Asymmetric floor tracking: rise slowly, fall faster. The old
     * symmetric 3%/chunk let a few seconds of TV between calls
     * raise the floor (and with it the onset threshold) until a
     * normal-voice call no longer crossed it.
     */
    fun nextNoiseFloor(current: Float, rms: Float): Float {
        val rate = if (rms > current) 0.008f else 0.05f
        return (current * (1f - rate) + rms * rate)
            .coerceIn(0.0005f, 0.08f)
    }
}

/**
 * Repeated-call logic (unit-testable): a strong match wakes at
 * once, a borderline match wakes only when a second matching call
 * lands inside the confirm window, and a short cooldown stops the
 * same utterance double-triggering. The window is generous (9 s)
 * because he does not know a second call was requested — he calls,
 * waits, calls again. A new listening session resets everything,
 * so consecutive wake cycles can never swallow each other.
 */
internal class WakeConfirmTracker(
    private val confirmWindowMs: Long = CONFIRM_WINDOW_MS,
    private val cooldownMs: Long = COOLDOWN_MS
) {
    // MIN_VALUE, not 0: a first borderline call at a small clock
    // value must open the window, not read as already confirmed.
    private var confirmUntilMs = Long.MIN_VALUE / 2
    private var lastWakeMs = Long.MIN_VALUE / 2

    fun resetForNewSession() {
        confirmUntilMs = Long.MIN_VALUE / 2
        lastWakeMs = Long.MIN_VALUE / 2
    }

    /** True when this decision should wake him now. */
    fun onDecision(
        decision: WakeMatchPolicy.Decision,
        nowMs: Long
    ): Boolean {
        val confirmed = when (decision) {
            WakeMatchPolicy.Decision.WAKE -> true
            WakeMatchPolicy.Decision.CONFIRM_NEEDED ->
                nowMs <= confirmUntilMs
            WakeMatchPolicy.Decision.NONE -> false
        }
        if (confirmed) {
            if (nowMs - lastWakeMs <= cooldownMs) return false
            lastWakeMs = nowMs
            confirmUntilMs = Long.MIN_VALUE / 2
            return true
        }
        if (decision == WakeMatchPolicy.Decision.CONFIRM_NEEDED) {
            confirmUntilMs = nowMs + confirmWindowMs
        }
        // NONE (TV, a cough) does not cancel a pending confirm:
        // call, noise, call again must still wake him.
        return false
    }

    companion object {
        const val CONFIRM_WINDOW_MS = 9_000L
        const val COOLDOWN_MS = 1_200L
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
        // The band must at least cover the length difference: with
        // band = max/4 a 1.7x length ratio (allowed by the caller's
        // 0.55..1.7 filter) could never reach the endpoint and DTW
        // returned MAX_VALUE for a genuine call said slower/faster.
        val band = max(8, kotlin.math.abs(a.size - b.size) + max(a.size, b.size) / 4)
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
        for (i in 0 until min(a.size, b.size)) {
            // Deltas (second half) weigh less than the cepstra themselves.
            val weight = if (i < a.size / 2) 1f else 0.45f
            val d = a[i] - b[i]
            sum += weight * d * d
        }
        return sqrt(sum)
    }
}