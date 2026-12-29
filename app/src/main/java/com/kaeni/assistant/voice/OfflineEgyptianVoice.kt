package com.kaeni.assistant.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.min

/**
 * Offline Egyptian voice: tiny-voca-neural-egyptian-code-switching
 * (oddadmix, Apache-2.0 weights) running on-device through ONNX Runtime.
 *
 * The 27 MB ONNX model is NOT inside the APK. The user downloads it once
 * from Settings («حمّل الصوت المصري الأوفلاين»); it is stored in the app's
 * private files and verified by size + SHA-256. Before the download, or
 * if anything fails, Kaeni speaks with the device voice only. There is
 * no Microsoft/Edge voice and no cloud TTS in this app anymore.
 *
 * Text -> phonemes on the phone: a bundled lexicon
 * (assets/kaeni_lexicon.tsv, ~1.9k common Egyptian words phonemized with
 * the model's own front end) plus prefix/suffix stripping and a Cairene
 * rule fallback for unknown words. The original front end is
 * arz_frontend + a GPL-3.0 espeak-ng fork (voice "arz") + dizione; that
 * stack cannot ship in the APK, so unknown-word pronunciation here is an
 * approximation and can be less accurate than the reference pipeline.
 * See README for the licence note.
 */
object OfflineEgyptianVoice {

    const val MODEL_URL =
        "https://huggingface.co/oddadmix/tiny-voca-neural-egyptian-code-switching" +
            "/resolve/main/tiny-voca-neural-egyptian-fp32.onnx"
    const val MODEL_BYTES = 27_285_164L
    const val MODEL_SHA256 =
        "f3099dc042bfb9c66d0f61802c23e11c0f601102c618a751deb3dee4e8716a64"
    const val SAMPLE_RATE = 24_000

    private const val DIR_NAME = "tiny-voca"
    private const val MODEL_NAME = "model.onnx"
    private const val LEXICON_ASSET = "kaeni_lexicon.tsv"

    // Symbol inventory of the model (84 symbols, append-only order from
    // the model's front end). Index in this list = token id.
    private val SYMBOLS = listOf(
        "<pad>", "<bos>", "<eos>", "<sp>", "<unk>",
        ",", ".", "?", "!", ";", ":", "…",
        "b", "t", "d", "k", "ɡ", "q", "ʔ", "f", "v", "p", "s", "z",
        "ʃ", "ʒ", "x", "ɣ", "ħ", "ʕ", "h", "m", "n", "l", "r", "w", "j",
        "θ", "ð", "ŋ", "ɹ", "tʃ", "dʒ", "ɾ",
        "a", "aː", "i", "iː", "u", "uː", "e", "eː", "o", "oː", "ɑ", "ɑː",
        "ə", "ɐ", "ɚ", "ᵻ", "ɪ", "ɛ", "æ", "ʌ", "ɔ", "ɔː", "ʊ", "ɜː",
        "eɪ", "aɪ", "ɔɪ", "oʊ", "aʊ", "iə", "ɑːɹ", "ɔːɹ", "oːɹ",
        "ɪɹ", "ɛɹ", "ʊɹ", "aɪɚ", "aɪə", "əl", "n̩"
    )
    private val SYMBOL_TO_ID = SYMBOLS.withIndex().associate { (i, s) -> s to i }
    private val VOWELS = setOf(
        "a", "aː", "i", "iː", "u", "uː", "e", "eː", "o", "oː", "ɑ", "ɑː",
        "ə", "ɐ", "ɚ", "ᵻ", "ɪ", "ɛ", "æ", "ʌ", "ɔ", "ɔː", "ʊ", "ɜː",
        "eɪ", "aɪ", "ɔɪ", "oʊ", "aʊ", "iə"
    )
    private val LONG_VOWELS = setOf("aː", "iː", "uː", "eː", "oː", "ɑː")

    private data class Phone(val symbol: String, val stress: Int = 0)

    @Volatile
    private var lexicon: Map<String, List<Phone>>? = null

    @Volatile
    private var session: OrtSession? = null

    private val lock = Any()

    fun modelFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME), MODEL_NAME)

    fun isDownloaded(context: Context): Boolean {
        val f = modelFile(context)
        return f.isFile && f.length() == MODEL_BYTES
    }

    /**
     * Downloads the model once, reporting 0..1 progress. Verifies size and
     * SHA-256 before keeping it; a bad download is deleted, never used.
     * Blocking: call from a background dispatcher.
     */
    fun download(context: Context, onProgress: (Float) -> Unit): Result<Unit> {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, "$MODEL_NAME.part")
        val target = File(dir, MODEL_NAME)
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Kaeni-Android")
            }
            if (connection.responseCode !in 200..299) {
                return Result.failure(
                    IllegalStateException("التحميل اترفض (${connection.responseCode})")
                )
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        done += read
                        onProgress((done.toFloat() / MODEL_BYTES).coerceIn(0f, 1f))
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (done != MODEL_BYTES || sha != MODEL_SHA256) {
                tmp.delete()
                return Result.failure(
                    IllegalStateException("الملف اللي نزل مش سليم، امسحه وحاول تاني")
                )
            }
            synchronized(lock) {
                closeSessionLocked()
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            tmp.delete()
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    fun deleteModel(context: Context) {
        synchronized(lock) {
            closeSessionLocked()
            modelFile(context).delete()
            File(File(context.filesDir, DIR_NAME), "$MODEL_NAME.part").delete()
        }
    }

    fun close() {
        synchronized(lock) { closeSessionLocked() }
    }

    private fun closeSessionLocked() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
    }

    private fun session(context: Context): OrtSession {
        session?.let { return it }
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val created = env.createSession(modelFile(context).absolutePath, options)
        session = created
        return created
    }

    /** Synthesized WAV audio paired with a lightweight ~25 Hz RMS envelope (0..1) for real lip-sync. */
    data class SynthesizedAudio(
        val wavBytes: ByteArray,
        val rmsEnvelope: FloatArray,
        val envelopeFrameMs: Int = ENVELOPE_FRAME_MS
    )

    const val ENVELOPE_FRAME_MS = 40 // 25 Hz smooth UI envelope

    /** Split reply text into short sentences for streaming sentence-by-sentence playback. */
    fun splitSentences(text: String): List<String> {
        val clean = text
            .replace(Regex("[*_#`~>|\\\\]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()
        return clean.split(Regex("(?<=[.!؟?…])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * Synthesizes a single sentence/chunk and returns both WAV bytes and its
     * real RMS amplitude envelope for silk-wave lip-sync.
     */
    fun synthesizeAudio(
        context: Context,
        text: String,
        female: Boolean,
        speechRate: Float
    ): SynthesizedAudio? {
        if (!isDownloaded(context)) return null
        val chunks = phonemize(context, text)
        if (chunks.isEmpty()) return null
        return try {
            synchronized(lock) {
                val env = OrtEnvironment.getEnvironment()
                val sess = session(context)
                val speed = speechRate.coerceIn(0.7f, 1.4f)
                val waves = ArrayList<FloatArray>()
                for ((tokens, stress) in chunks) {
                    val inputs = HashMap<String, OnnxTensor>()
                    try {
                        inputs["tokens"] = OnnxTensor.createTensor(
                            env, LongBuffer.wrap(tokens),
                            longArrayOf(1, tokens.size.toLong())
                        )
                        inputs["stress"] = OnnxTensor.createTensor(
                            env, LongBuffer.wrap(stress),
                            longArrayOf(1, stress.size.toLong())
                        )
                        inputs["voice"] = OnnxTensor.createTensor(
                            env, LongBuffer.wrap(longArrayOf(if (female) 1L else 0L)),
                            longArrayOf(1)
                        )
                        inputs["speed"] = OnnxTensor.createTensor(
                            env, FloatBuffer.wrap(floatArrayOf(speed)),
                            longArrayOf(1)
                        )
                        sess.run(inputs).use { result ->
                            @Suppress("UNCHECKED_CAST")
                            val audio = result[0].value as Array<FloatArray>
                            val wave = audio.firstOrNull()
                            if (wave != null && wave.isNotEmpty()) waves.add(wave)
                        }
                    } finally {
                        inputs.values.forEach {
                            try {
                                it.close()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                if (waves.isEmpty()) return null
                val normalized = concatNormalized(waves)
                SynthesizedAudio(
                    wavBytes = encodeWav(normalized),
                    rmsEnvelope = computeRmsEnvelope(normalized)
                )
            }
        } catch (_: Exception) {
            synchronized(lock) { closeSessionLocked() }
            null
        }
    }

    /**
     * Synthesizes [text] and returns 16-bit WAV bytes at 24 kHz, or null
     * when the model is missing or anything fails (caller falls back to
     * the device voice). [female] selects arzcs_female, else arzcs_male.
     * Blocking: call from a background dispatcher.
     */
    fun synthesizeWav(
        context: Context,
        text: String,
        female: Boolean,
        speechRate: Float
    ): ByteArray? = synthesizeAudio(context, text, female, speechRate)?.wavBytes

    /** Compute normalized 0..1 RMS envelope at 25 Hz (40 ms frames). */
    internal fun computeRmsEnvelope(samples: FloatArray): FloatArray {
        val frameSamples = SAMPLE_RATE * ENVELOPE_FRAME_MS / 1000
        if (samples.isEmpty() || frameSamples <= 0) return FloatArray(0)
        val count = (samples.size + frameSamples - 1) / frameSamples
        val raw = FloatArray(count)
        var maxRms = 0.001f
        for (i in 0 until count) {
            val start = i * frameSamples
            val end = min(samples.size, start + frameSamples)
            var sumSq = 0.0
            for (j in start until end) {
                val s = samples[j]
                sumSq += (s * s).toDouble()
            }
            val rms = kotlin.math.sqrt(sumSq / (end - start)).toFloat()
            raw[i] = rms
            if (rms > maxRms) maxRms = rms
        }
        return FloatArray(count) { (raw[it] / maxRms).coerceIn(0f, 1f) }
    }

    private fun concatNormalized(waves: List<FloatArray>): FloatArray {
        var total = 0
        var peak = 0f
        for (w in waves) {
            total += w.size
            for (s in w) peak = maxOf(peak, abs(s))
        }
        // The model speaks quietly; lift towards a clear level, capped so
        // a near-silent chunk never turns into hiss.
        val gain = if (peak > 0.02f) min(4f, 0.92f / peak) else 1f
        val out = FloatArray(total)
        var pos = 0
        for (w in waves) {
            for (s in w) out[pos++] = (s * gain).coerceIn(-1f, 1f)
        }
        return out
    }

    private fun encodeWav(samples: FloatArray): ByteArray {
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun int32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun int16(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        ascii("RIFF"); int32(36 + dataSize); ascii("WAVE")
        ascii("fmt "); int32(16); int16(1); int16(1)
        int32(SAMPLE_RATE); int32(SAMPLE_RATE * 2); int16(2); int16(16)
        ascii("data"); int32(dataSize)
        for (s in samples) int16((s * 32767f).toInt().coerceIn(-32768, 32767))
        return out.toByteArray()
    }

    // ---- Text -> phoneme tokens -------------------------------------

    private fun loadLexicon(context: Context): Map<String, List<Phone>> {
        lexicon?.let { return it }
        val map = HashMap<String, List<Phone>>()
        try {
            context.assets.open(LEXICON_ASSET).bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val word = line.substring(0, tab).trim()
                    val phones = parseIpa(line.substring(tab + 1).trim())
                    if (word.isNotEmpty() && phones.isNotEmpty()) map[word] = phones
                }
            }
        } catch (_: Exception) {
            // Rule fallback still works without the lexicon.
        }
        lexicon = map
        return map
    }

    /** IPA string with ˈ/ˌ stress and ː length -> phones (geminate = doubled). */
    private fun parseIpa(ipa: String): List<Phone> {
        val out = ArrayList<Phone>()
        var pendingStress = 0
        var i = 0
        while (i < ipa.length) {
            val ch = ipa[i]
            when {
                ch == 'ˈ' -> { pendingStress = 1; i++ }
                ch == 'ˌ' -> { pendingStress = 2; i++ }
                ch == ' ' -> i++
                else -> {
                    val long = i + 1 < ipa.length && ipa[i + 1] == 'ː'
                    val symbol = ch.toString()
                    if (symbol in VOWELS || symbol == "ɑ") {
                        out.add(Phone(if (long) "${symbol}ː" else symbol, pendingStress))
                        pendingStress = 0
                    } else if (symbol in SYMBOL_TO_ID) {
                        out.add(Phone(symbol))
                        if (long) out.add(Phone(symbol))
                        pendingStress = 0
                    }
                    i += if (long) 2 else 1
                }
            }
        }
        return out
    }

    private data class Chunk(val tokens: LongArray, val stress: LongArray)

    private fun phonemize(context: Context, text: String): List<Chunk> {
        val lex = loadLexicon(context)
        val clean = text
            .replace(Regex("[*_#`~>|\\\\]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()

        // Sentence-ish chunks, each safely below the model's 512 tokens.
        val sentences = clean.split(Regex("(?<=[.!؟?…])\\s+"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = ArrayList<Chunk>()
        for (sentence in sentences) {
            val phones = ArrayList<Phone>()
            val words = sentence.split(' ')
            var firstWord = true
            for (raw in words) {
                val (word, punct) = splitPunct(raw)
                if (word.isNotEmpty()) {
                    val wordPhones = wordPhones(word, lex)
                    if (wordPhones.isNotEmpty()) {
                        if (!firstWord) phones.add(Phone("<sp>"))
                        phones.addAll(wordPhones)
                        firstWord = false
                    }
                }
                if (punct != null && phones.isNotEmpty()) phones.add(Phone(punct))
            }
            if (phones.none { it.symbol in VOWELS }) continue
            // Split very long sentences at word boundaries.
            var start = 0
            while (start < phones.size) {
                var end = min(phones.size, start + 420)
                if (end < phones.size) {
                    var cut = end
                    while (cut > start && phones[cut - 1].symbol != "<sp>") cut--
                    if (cut > start) end = cut
                }
                val slice = phones.subList(start, end)
                    .dropWhile { it.symbol == "<sp>" }
                    .dropLastWhile { it.symbol == "<sp>" }
                if (slice.any { it.symbol in VOWELS }) {
                    val all = listOf(Phone("<bos>")) + slice + Phone(".") + Phone("<eos>")
                    chunks.add(
                        Chunk(
                            LongArray(all.size) {
                                (SYMBOL_TO_ID[all[it].symbol] ?: SYMBOL_TO_ID.getValue("<unk>"))
                                    .toLong()
                            },
                            LongArray(all.size) { all[it].stress.toLong() }
                        )
                    )
                }
                start = end
            }
        }
        return chunks
    }

    private fun splitPunct(raw: String): Pair<String, String?> {
        var word = raw.trim()
        var punct: String? = null
        while (word.isNotEmpty() && word.last() in "،,.؟?!:;؛…") {
            if (punct == null) {
                punct = when (word.last()) {
                    '،', ',' -> ","
                    '؟', '?' -> "?"
                    '!' -> "!"
                    '؛', ';' -> ";"
                    ':' -> ":"
                    '…' -> "…"
                    else -> "."
                }
            }
            word = word.dropLast(1)
        }
        word = word.trim('\"', '\'', '«', '»', '(', ')', '[', ']', '{', '}')
        return word to punct
    }

    private fun wordPhones(word: String, lex: Map<String, List<Phone>>): List<Phone> {
        val w = word.trim()
        if (w.isEmpty()) return emptyList()
        if (w.all { it.isDigit() || it == '.' || it == ',' }) {
            return numberPhones(w, lex)
        }
        if (w.any { it in 'a'..'z' || it in 'A'..'Z' }) {
            return englishPhones(w.lowercase())
        }
        val bare = stripDiacritics(w)
        lex[bare]?.let { return it }
        lex[w]?.let { return it }

        // Prefix stripping: و/ف/ب/ل/ك + ال, then ال alone.
        val prefixes = listOf(
            "وال" to listOf("w", "i"), "فال" to listOf("f", "a"),
            "بال" to listOf("b", "i"), "لال" to listOf("l", "i"),
            "كال" to listOf("k", "a")
        )
        for ((prefix, phones) in prefixes) {
            if (bare.startsWith(prefix) && bare.length > prefix.length + 1) {
                val stem = bare.removePrefix(prefix)
                lex[stem]?.let {
                    return phones.map { p -> Phone(p) } + articlePhones(stem, it) + it
                }
            }
        }
        if (bare.startsWith("ال") && bare.length > 3) {
            val stem = bare.removePrefix("ال")
            lex[stem]?.let { return articlePhones(stem, it) + it }
        }
        for ((prefix, phones) in listOf(
            "و" to listOf("w", "i"), "ف" to listOf("f", "a"),
            "ب" to listOf("b", "i"), "ل" to listOf("l", "i")
        )) {
            if (bare.startsWith(prefix) && bare.length > 2) {
                val stem = bare.removePrefix(prefix)
                lex[stem]?.let { return phones.map { p -> Phone(p) } + it }
                if (stem.startsWith("ال") && stem.length > 3) {
                    val inner = stem.removePrefix("ال")
                    lex[inner]?.let {
                        return phones.map { p -> Phone(p) } + articlePhones(inner, it) + it
                    }
                }
            }
        }
        // Future هـ prefix: هفتحلك = ها + افتح + لك (stem may need its ا).
        if (bare.startsWith("ه") && bare.length > 3) {
            for (candidate in listOf(bare.drop(1), "ا" + bare.drop(1))) {
                val stemPhones = lex[candidate] ?: continue
                val trimmed = if (stemPhones.size > 2 &&
                    stemPhones[0].symbol == "ʔ" && stemPhones[1].symbol in VOWELS
                ) {
                    stemPhones.drop(2)
                } else {
                    stemPhones
                }
                return listOf(Phone("h"), Phone("a")) + trimmed
            }
        }
        // Suffix stripping against the lexicon.
        val suffixes = listOf(
            "لها" to listOf("l", "a", "h", "a"), "لهم" to listOf("l", "u", "h", "u", "m"),
            "لنا" to listOf("l", "i", "n", "a"), "لكم" to listOf("l", "u", "k", "u", "m"),
            "ها" to listOf("h", "a"), "هم" to listOf("h", "u", "m"),
            "هن" to listOf("h", "u", "n"), "كم" to listOf("k", "u", "m"),
            "نا" to listOf("n", "a"), "ني" to listOf("n", "i"),
            "له" to listOf("l", "u"), "لك" to listOf("l", "a", "k"),
            "تها" to listOf("t", "a", "h", "a"), "ته" to listOf("t", "u"),
            "كي" to listOf("k", "i"), "ك" to listOf("a", "k"),
            "ي" to listOf("i"), "ه" to listOf("u")
        )
        for ((suffix, phones) in suffixes) {
            if (bare.endsWith(suffix) && bare.length > suffix.length + 1) {
                val stem = bare.dropLast(suffix.length)
                lex[stem]?.let { return it + phones.map { p -> Phone(p) } }
            }
        }
        return rulePhones(w)
    }

    /** Egyptian article il- before a stem, with sun-letter assimilation. */
    private fun articlePhones(stem: String, stemPhones: List<Phone>): List<Phone> {
        val sun = setOf('ت', 'ث', 'د', 'ذ', 'ر', 'ز', 'س', 'ش', 'ص', 'ض', 'ط', 'ظ', 'ل', 'ن')
        val first = stem.firstOrNull()
        return if (first != null && first in sun && stemPhones.isNotEmpty()) {
            listOf(Phone("i"), Phone(stemPhones.first().symbol))
        } else {
            listOf(Phone("i"), Phone("l"))
        }
    }

    private fun stripDiacritics(w: String): String =
        w.filterNot { it in 'ً'..'ٟ' || it == 'ٰ' || it == 'ـ' }

    private fun numberPhones(w: String, lex: Map<String, List<Phone>>): List<Phone> {
        val value = w.replace(",", "").toDoubleOrNull() ?: return emptyList()
        val whole = value.toLong()
        val words = ArrayList<String>()
        if (whole == 0L) words.add("صفر")
        var rest = whole
        if (rest >= 1000) {
            val thousands = rest / 1000
            words.add(
                when (thousands) {
                    1L -> "ألف"; 2L -> "ألفين"
                    else -> "${smallNumberWord(thousands.toInt())} آلاف"
                }
            )
            rest %= 1000
        }
        if (rest >= 100) {
            words.add(
                when (rest / 100) {
                    1L -> "مية"; 2L -> "ميتين"
                    else -> "${smallNumberWord((rest / 100).toInt())}مية"
                }
            )
            rest %= 100
        }
        if (rest > 0) words.add(smallNumberWord(rest.toInt()))
        val frac = ((value - whole) * 100).toInt()
        if (frac > 0) {
            words.add("و")
            words.add(smallNumberWord(frac))
        }
        return words.flatMap { word ->
            word.split(' ').flatMap { part ->
                lex[stripDiacritics(part)] ?: rulePhones(part)
            }
        }
    }

    private fun smallNumberWord(n: Int): String {
        val ones = listOf(
            "", "واحد", "اتنين", "تلاتة", "أربعة", "خمسة", "ستة", "سبعة",
            "تمانية", "تسعة", "عشرة", "حداشر", "اتناشر", "تلاتاشر",
            "أربعتاشر", "خمستاشر", "ستاشر", "سبعتاشر", "تمنتاشر", "تسعتاشر"
        )
        val tens = listOf(
            "", "", "عشرين", "تلاتين", "أربعين", "خمسين", "ستين",
            "سبعين", "تمانين", "تسعين"
        )
        return when {
            n < 20 -> ones[n]
            n % 10 == 0 -> tens[n / 10]
            else -> "${ones[n % 10]} و${tens[n / 10]}"
        }
    }

    private val ENGLISH_WORDS: Map<String, String> = mapOf(
        "meeting" to "mˈiːtɪŋ", "team" to "tˈiːm", "zoom" to "zˈuːm",
        "whatsapp" to "wˈɑːtsæp", "facebook" to "fˈeɪsbʊk",
        "youtube" to "jˈuːtjuːb", "google" to "ɡˈuːɡəl", "phone" to "fˈoʊn",
        "app" to "ˈæp", "ok" to "oʊkˈeɪ", "okay" to "oʊkˈeɪ",
        "thanks" to "θˈæŋks", "thank" to "θˈæŋk", "hello" to "həlˈoʊ",
        "hi" to "hˈaɪ", "bye" to "bˈaɪ", "internet" to "ˈɪntɚnɛt",
        "online" to "ɑːnlˈaɪn", "email" to "ˈiːmeɪl", "mail" to "mˈeɪl",
        "message" to "mˈɛsɪdʒ", "video" to "vˈɪdioʊ", "photo" to "fˈoʊtoʊ",
        "camera" to "kˈæmɚə", "computer" to "kəmpjˈuːtɚ",
        "laptop" to "lˈæptɑːp", "mobile" to "mˈoʊbəl", "update" to "ʌpdˈeɪt",
        "download" to "dˈaʊnloʊd", "link" to "lˈɪŋk", "post" to "pˈoʊst",
        "page" to "pˈeɪdʒ", "group" to "ɡrˈuːp", "story" to "stˈɔːɹi",
        "reel" to "rˈiːl", "live" to "lˈaɪv", "share" to "ʃˈɛɹ",
        "like" to "lˈaɪk", "comment" to "kˈɑːmɛnt", "follow" to "fˈɑːloʊ",
        "channel" to "tʃˈænəl", "content" to "kˈɑːntɛnt",
        "marketing" to "mˈɑːɹkɪtɪŋ", "design" to "dɪzˈaɪn",
        "ai" to "eɪˈaɪ", "chat" to "tʃˈæt", "gpt" to "dʒiːpiːtˈiː",
        "gemini" to "dʒˈɛmɪnaɪ", "groq" to "ɡrˈɑːk", "kaeni" to "kˈaʔni",
        "eslam" to "ʔislˈaːm", "salma" to "sˈalma", "muse" to "mjˈuːz",
        "order" to "ˈɔːɹdɚ", "tracking" to "trˈækɪŋ", "number" to "nˈʌmbɚ",
        "slides" to "slˈaɪdz", "validation" to "vælə dˈeɪʃən".replace(" ", ""),
        "model" to "mˈɑːdəl", "gpu" to "dʒiːpiːjˈuː"
    )

    private fun englishPhones(word: String): List<Phone> {
        ENGLISH_WORDS[word]?.let { return parseEnglishIpa(it) }
        // Rough grapheme fallback so an unknown English word is still said.
        val out = ArrayList<Phone>()
        var i = 0
        val w = word.filter { it in 'a'..'z' }
        while (i < w.length) {
            val two = if (i + 1 < w.length) w.substring(i, i + 2) else ""
            val mapped = when (two) {
                "ch" -> "tʃ"; "sh" -> "ʃ"; "th" -> "θ"; "ph" -> "f"
                "ck" -> "k"; "ng" -> "ŋ"; "ee", "ea" -> "iː"
                "oo" -> "uː"; "ou", "ow" -> "aʊ"; "oi", "oy" -> "ɔɪ"
                "ai", "ay" -> "eɪ"; "oa" -> "oʊ"; else -> null
            }
            if (mapped != null) {
                out.add(Phone(mapped)); i += 2; continue
            }
            val ch = w[i]
            if (ch == 'e' && i == w.lastIndex && out.any { it.symbol in VOWELS }) {
                i++; continue
            }
            val symbol = when (ch) {
                'a' -> "æ"; 'e' -> "ɛ"; 'i' -> "ɪ"; 'o' -> "ɑː"; 'u' -> "ʌ"
                'y' -> if (i == 0) "j" else "i"
                'c' -> if (i + 1 < w.length && w[i + 1] in "eiy") "s" else "k"
                'g' -> "ɡ"; 'j' -> "dʒ"; 'q' -> "k"; 'x' -> "k"
                'r' -> "ɹ"
                else -> ch.toString()
            }
            if (symbol in SYMBOL_TO_ID) out.add(Phone(symbol))
            if (ch == 'x') out.add(Phone("s"))
            i++
        }
        return addStress(out)
    }

    private fun parseEnglishIpa(ipa: String): List<Phone> {
        val out = ArrayList<Phone>()
        var pending = 0
        var i = 0
        val multi = listOf(
            "tʃ", "dʒ", "aɪ", "aʊ", "eɪ", "oʊ", "ɔɪ", "iə"
        )
        while (i < ipa.length) {
            val ch = ipa[i]
            if (ch == 'ˈ') { pending = 1; i++; continue }
            if (ch == 'ˌ') { pending = 2; i++; continue }
            val two = if (i + 1 < ipa.length) ipa.substring(i, i + 2) else ""
            val long = i + 1 < ipa.length && ipa[i + 1] == 'ː'
            when {
                two in multi -> {
                    out.add(Phone(two, pending)); pending = 0; i += 2
                }
                long && "${ch}ː" in SYMBOL_TO_ID -> {
                    out.add(Phone("${ch}ː", pending)); pending = 0; i += 2
                }
                ch.toString() in SYMBOL_TO_ID -> {
                    out.add(Phone(ch.toString(), pending)); pending = 0; i++
                }
                else -> i++
            }
        }
        return out
    }

    /**
     * Cairene rule fallback for words outside the lexicon: consonant
     * mapping, long vowels from ا/و/ي, shadda gemination, sun-letter
     * article, epenthetic short vowels to break clusters, and a simple
     * stress rule. Approximation by design; the lexicon covers the
     * common words with the model's own front-end pronunciation.
     */
    private fun rulePhones(word: String): List<Phone> {
        val w = word.replace("ـ", "")
        if (w.isEmpty()) return emptyList()
        // Article ال + stem.
        if (w.startsWith("ال") && w.length > 3) {
            val stem = w.removePrefix("ال")
            val stemPhones = rulePhones(stem)
            if (stemPhones.isNotEmpty()) {
                return articlePhones(stem, stemPhones) + stemPhones
            }
        }
        val consonants = mapOf(
            'ب' to "b", 'ت' to "t", 'ث' to "s", 'ج' to "ɡ", 'ح' to "ħ",
            'خ' to "x", 'د' to "d", 'ذ' to "z", 'ر' to "r", 'ز' to "z",
            'س' to "s", 'ش' to "ʃ", 'ص' to "s", 'ض' to "d", 'ط' to "t",
            'ظ' to "z", 'ع' to "ʕ", 'غ' to "ɣ", 'ف' to "f", 'ق' to "ʔ",
            'ك' to "k", 'ل' to "l", 'م' to "m", 'ن' to "n", 'ه' to "h",
            'پ' to "p", 'ڤ' to "v", 'گ' to "ɡ"
        )
        val out = ArrayList<Phone>()
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            when {
                ch == 'ّ' -> { // shadda: geminate previous consonant
                    out.lastOrNull()?.let { if (it.symbol !in VOWELS) out.add(it) }
                }
                ch == 'َ' -> out.add(Phone("a"))
                ch == 'ُ' -> out.add(Phone("u"))
                ch == 'ِ' -> out.add(Phone("i"))
                ch == 'ً' -> { out.add(Phone("a")); out.add(Phone("n")) }
                ch == 'ٌ' -> { out.add(Phone("u")); out.add(Phone("n")) }
                ch == 'ٍ' -> { out.add(Phone("i")); out.add(Phone("n")) }
                ch == 'ْ' || ch == 'ٰ' -> Unit
                ch == 'آ' -> { out.add(Phone("ʔ")); out.add(Phone("aː")) }
                ch == 'أ' -> { out.add(Phone("ʔ")); out.add(Phone("a")) }
                ch == 'إ' -> { out.add(Phone("ʔ")); out.add(Phone("i")) }
                ch == 'ؤ' || ch == 'ئ' || ch == 'ء' -> out.add(Phone("ʔ"))
                ch == 'ا' -> {
                    when {
                        out.isEmpty() -> { out.add(Phone("ʔ")); out.add(Phone("i")) }
                        out.last().symbol in VOWELS -> Unit
                        i == w.lastIndex -> out.add(Phone("a"))
                        else -> out.add(Phone("aː"))
                    }
                }
                ch == 'ى' -> out.add(Phone("a"))
                ch == 'ة' -> out.add(Phone("a"))
                ch == 'و' -> {
                    when {
                        out.isEmpty() -> out.add(Phone("w"))
                        out.last().symbol in VOWELS -> out.add(Phone("w"))
                        i == w.lastIndex -> out.add(Phone("u"))
                        else -> out.add(Phone("uː"))
                    }
                }
                ch == 'ي' -> {
                    when {
                        out.isEmpty() -> out.add(Phone("j"))
                        out.last().symbol in VOWELS -> out.add(Phone("j"))
                        i == w.lastIndex -> out.add(Phone("i"))
                        else -> out.add(Phone("iː"))
                    }
                }
                consonants.containsKey(ch) -> out.add(Phone(consonants.getValue(ch)))
                else -> Unit
            }
            i++
        }
        if (out.isEmpty()) return emptyList()
        return addStress(epenthesize(out))
    }

    /** Insert short vowels so no cluster of 3+ consonants remains. */
    private fun epenthesize(phones: List<Phone>): List<Phone> {
        val out = ArrayList<Phone>()
        var cluster = 0
        for ((index, phone) in phones.withIndex()) {
            if (phone.symbol in VOWELS) {
                out.add(phone)
                cluster = 0
            } else {
                cluster++
                val nextIsVowel = index + 1 < phones.size &&
                    phones[index + 1].symbol in VOWELS
                if (cluster >= 3 || (cluster == 2 && out.size == 1 && !nextIsVowel)) {
                    // Break after the first consonant of the cluster.
                    val last = out.removeAt(out.lastIndex)
                    out.add(Phone("i"))
                    out.add(last)
                    cluster = 2
                }
                out.add(phone)
            }
        }
        if (out.none { it.symbol in VOWELS } && out.size > 1) {
            out.add(1, Phone("a"))
        }
        return out
    }

    private fun addStress(phones: List<Phone>): List<Phone> {
        if (phones.any { it.stress == 1 }) return phones
        val nuclei = phones.indices.filter { phones[it].symbol in VOWELS }
        if (nuclei.isEmpty()) return phones
        fun heavy(index: Int): Boolean {
            if (phones[index].symbol in LONG_VOWELS) return true
            var consonantsAfter = 0
            var j = index + 1
            while (j < phones.size && phones[j].symbol !in VOWELS) {
                consonantsAfter++; j++
            }
            return consonantsAfter >= 2 || (consonantsAfter == 1 && j >= phones.size)
        }
        val target = when {
            nuclei.size == 1 -> nuclei[0]
            heavy(nuclei[nuclei.size - 2]) -> nuclei[nuclei.size - 2]
            nuclei.size >= 3 -> nuclei[nuclei.size - 3]
            else -> nuclei[0]
        }
        return phones.mapIndexed { index, phone ->
            if (index == target) phone.copy(stress = 1) else phone
        }
    }
}
