package com.kaeni.assistant.util

import java.util.Calendar
import java.util.Locale

/**
 * Single source of truth for Arabic / Egyptian dialect text normalization
 * and number/time parsing used across Kaeni.
 *
 * Replaces 6 slightly divergent copy-pasted normalize() helpers so every
 * matcher (LocalReplies, MemoryStore, HabitStore, ContactsHelper,
 * PhoneActionExecutor, OfflineBrain, KaeniService) behaves consistently.
 */
object ArabicText {

    /**
     * Converts Arabic-Indic (٠-٩) and Persian (۰-۹) digits to Western (0-9).
     */
    fun toWesternDigits(text: String): String = buildString(text.length) {
        for (c in text) {
            append(
                when (c) {
                    in '٠'..'٩' -> '0' + (c - '٠')
                    in '۰'..'۹' -> '0' + (c - '۰')
                    else -> c
                }
            )
        }
    }

    /**
     * Full normalization for matching Egyptian Arabic commands and questions:
     * - Western digits (Arabic decimal ٫ becomes '.', thousands ٬ dropped,
     *   ٪ becomes '%')
     * - Strip tashkeel (diacritics) and tatweel
     * - Unify alef forms (أ إ آ ٱ → ا), alif maqsura (ى → ي), ta marbuta
     *   (ة → ه), hamza carriers (ئ → ي, ؤ → و). NOTE: this means matchers
     *   must use the NORMALIZED spelling («عشوائي» → «عشوايي»,
     *   «مئوي» → «ميوي»).
     * - Strip punctuation, but keep a '.' between digits (5.5 stays 5.5)
     *   and a ':' between digits (5:30 stays 5:30) so decimals and
     *   clock times are not silently destroyed.
     * - Collapse whitespace & lowercase (ROOT locale: app names with
     *   'I' must not depend on the device locale).
     */
    fun normalize(raw: String, keepMathSymbols: Boolean = false): String {
        val western = toWesternDigits(raw)
            .replace('٫', '.')
            .replace("٬", "")
            .replace('٪', '%')
        val unified = western
            .replace(Regex("[\\u064B-\\u0652\\u0640\\u0670]"), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('ئ', 'ي')
            .replace('ؤ', 'و')
        // Protect decimal points and clock colons between digits.
        val protectedText = unified
            .replace(Regex("""(?<=\d)\.(?=\d)"""), "\u0001")
            .replace(Regex("""(?<=\d):(?=\d)"""), "\u0002")
        val depunct = if (keepMathSymbols) {
            protectedText.replace(Regex("[؟?!،,؛:]"), " ")
        } else {
            protectedText.replace(Regex("[؟?!.،,؛:]"), " ")
        }
        return depunct
            .replace('\u0001', '.')
            .replace('\u0002', ':')
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)
            .trim()
    }

    /** Lightweight key normalization for app/contact matching: punctuation
     *  becomes spaces so word boundaries are meaningful («علي» must not
     *  match inside «علياء» just because punctuation glued words). */
    fun normalizeName(raw: String): String = toWesternDigits(raw)
        .replace(Regex("[\\u064B-\\u0652\\u0640\\u0670]"), "")
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ٱ', 'ا')
        .replace('ى', 'ي')
        .replace('ة', 'ه')
        .replace('ئ', 'ي')
        .replace('ؤ', 'و')
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .replace(Regex("\\s+"), " ")
        .lowercase(Locale.ROOT)
        .trim()

    /** True when [phrase] occurs in normalized [text] on word boundaries,
     *  so «الجو» does not fire inside «الجواز» and «هاي» not in «هايل». */
    fun hasPhrase(text: String, phrase: String): Boolean {
        if (phrase.isBlank()) return false
        return Regex("""(?:^|\s)${Regex.escape(phrase)}(?:\s|$)""")
            .containsMatchIn(text)
    }

    fun hasAnyPhrase(text: String, vararg phrases: String): Boolean =
        phrases.any { hasPhrase(text, it) }

    /**
     * Egyptian negation of a command verb: circumfix «متشغلش / متمسحش /
     * متامسحش», «ما تشغلش», «مش عايزك تشغل», «لا/بلاش/اوعي تشغل».
     * [stems] are verb roots as they appear inside the negated form
     * (e.g. «شغل», «مسح», «فتح»). Only a verb near the start of the
     * utterance counts, so ordinary narration later in a sentence
     * («أنا مش عارف اشغل الكشاف») is not treated as a negated order.
     */
    fun isNegatedCommand(text: String, vararg stems: String): Boolean {
        val tokens = text.split(" ").filter { it.isNotBlank() }
        val negators = setOf("مش", "لا", "بلاش", "اوعي", "ممنوع", "ما")
        val fillers = setOf("عايز", "عايزك", "عاوز", "عاوزك", "يا", "كائني")

        // Anchored verb form: optional person prefix (ت/ا/ي/ن) then
        // the stem at the START of what remains. «تشغل/اشغل/شغل» match
        // stem «شغل»; «اشتغل» (I work) does not.
        fun isVerbForm(token: String): Boolean {
            var t = token
            if (t.startsWith("مت")) t = t.removePrefix("مت")
            else if (t.startsWith("ما") && t.length > 3) t = t.removePrefix("ما")
            val forms = listOf(t) + listOf("ت", "ا", "ي", "ن")
                .filter { t.startsWith(it) }
                .map { t.removePrefix(it) }
            return forms.any { form -> stems.any { form.startsWith(it) } }
        }

        for ((i, token) in tokens.withIndex()) {
            if (i > 4) break
            if (!isVerbForm(token)) continue
            // Circumfix: متـ…ش / ما…ش glued into one token.
            if ((token.startsWith("مت") || token.startsWith("ما")) &&
                token.endsWith("ش") && token.length >= 5
            ) {
                return true
            }
            // «ما تشغلش»: negator right before a verb ending in ش.
            if (i > 0 && tokens[i - 1] == "ما" && token.endsWith("ش")) return true
            // Negator within the previous 3 tokens, only fillers between
            // («مش عايزك تشغل», «بلاش يا كائني تمسح»).
            for (j in maxOf(0, i - 3) until i) {
                if (tokens[j] in negators &&
                    (j + 1 until i).all { tokens[it] in fillers }
                ) {
                    return true
                }
            }
        }
        return false
    }

    /** Removes a leading wake phrase from normalized text. */
    fun stripWakePhrase(normalizedText: String, extraWakePhrases: List<String> = emptyList()): String {
        // Normalize here too: callers (and tests) may pass raw spelling
        // («اصحى يا كائني») while prefixes are compared normalized.
        var t = normalize(normalizedText)
        val prefixes = (listOf(
            "اصحي يا كائني", "اصحى يا كائني", "يا كائني", "كائني", "اصحي", "اصحى",
            "يا كو", "ياكايني"
        ) + extraWakePhrases)
            .map { normalize(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .sortedByDescending { it.length }

        for (p in prefixes) {
            if (t == p) return ""
            if (t.startsWith("$p ")) {
                t = t.removePrefix("$p ").trim()
                break
            }
        }
        return t
    }

    /** Removes a leading wake phrase from raw text while preserving original spelling. */
    fun stripRawWakePhrase(rawText: String, extraWakePhrases: List<String> = emptyList()): String {
        var t = rawText.trim()
        val prefixes = (listOf(
            "اصحي يا كائني", "اصحى يا كائني", "يا كائني", "كائني", "اصحي", "اصحى", "يا كو"
        ) + extraWakePhrases)
            .filter { it.isNotBlank() }
            .distinct()
            .sortedByDescending { it.length }

        for (p in prefixes) {
            if (t == p) return ""
            if (t.startsWith("$p ")) {
                t = t.removePrefix("$p ").trim()
                break
            }
        }
        return t
    }

    /** Egyptian Arabic weekday names (normalized spelling) -> Calendar constant. */
    val WEEKDAYS: Map<String, Int> = mapOf(
        "الاحد" to Calendar.SUNDAY,
        "حد" to Calendar.SUNDAY,
        "الاتنين" to Calendar.MONDAY,
        "الاثنين" to Calendar.MONDAY,
        "التلات" to Calendar.TUESDAY,
        "الثلاثاء" to Calendar.TUESDAY,
        "الاربعاء" to Calendar.WEDNESDAY,
        // Common misspelling with ئ, normalized:
        "الاربعياء" to Calendar.WEDNESDAY,
        "الاربعا" to Calendar.WEDNESDAY,
        "الاربع" to Calendar.WEDNESDAY,
        "الخميس" to Calendar.THURSDAY,
        "الجمعه" to Calendar.FRIDAY,
        "السبت" to Calendar.SATURDAY
    )

    /** Egyptian Arabic number words. Compound «واحد وعشرين» (21) is
     *  composed in [extractNumber], not listed exhaustively here. */
    val NUMBER_WORDS: List<Pair<String, Int>> = listOf(
        "تسعتاشر" to 19, "تمنتاشر" to 18, "سبعتاشر" to 17, "ستاشر" to 16,
        "خمستاشر" to 15, "خمسه عشر" to 15, "اربعتاشر" to 14, "تلتاشر" to 13, "تلاتاشر" to 13,
        "اتناشر" to 12, "اثناشر" to 12, "اثنا عشر" to 12, "حداشر" to 11,
        "ساعتين" to 2, "دقيقتين" to 2, "ثانيتين" to 2, "يومين" to 2,
        "تسعين" to 90, "تمانين" to 80, "سبعين" to 70, "ستين" to 60,
        "خمسين" to 50, "اربعين" to 40, "تلاتين" to 30, "عشرين" to 20,
        "عشره" to 10, "عشر" to 10, "تسعه" to 9, "تسع" to 9,
        "تمانيه" to 8, "تمن" to 8, "سبعه" to 7, "سبع" to 7,
        "سته" to 6, "ست" to 6, "خمسه" to 5, "خمس" to 5,
        "اربعه" to 4, "اربع" to 4, "تلاته" to 3, "تلات" to 3,
        "اتنين" to 2, "اثنين" to 2,
        "واحده" to 1, "واحد" to 1, "ميه" to 100, "مايه" to 100, "الف" to 1000,
        "صفر" to 0
    )

    private val ONES: Map<String, Int> = mapOf(
        "واحد" to 1, "واحده" to 1, "اتنين" to 2, "اثنين" to 2,
        "تلاته" to 3, "تلات" to 3, "اربعه" to 4, "اربع" to 4,
        "خمسه" to 5, "خمس" to 5, "سته" to 6, "ست" to 6,
        "سبعه" to 7, "سبع" to 7, "تمانيه" to 8, "تمن" to 8,
        "تسعه" to 9, "تسع" to 9
    )

    private val TENS: Map<String, Int> = mapOf(
        "عشرين" to 20, "تلاتين" to 30, "اربعين" to 40, "خمسين" to 50,
        "ستين" to 60, "سبعين" to 70, "تمانين" to 80, "تسعين" to 90
    )

    /**
     * Extract the FIRST number (digits or Egyptian number word) in
     * normalized text, by position — not by list order, so
     * «تلات ساعات وخمس دقايق» yields 3. Compounds compose:
     * «واحد وعشرين» = 21, «خمسه واربعين» = 45. Word boundaries are
     * respected («ست» does not match inside «استني»); a leading «ال»
     * is allowed («الساعه الواحده» = 1).
     */
    fun extractNumber(normalizedText: String): Int? {
        // (startIndex, -matchLength, value); earliest wins, longest on tie.
        var best: Triple<Int, Int, Int>? = null
        fun consider(start: Int, length: Int, value: Int) {
            val cur = best
            if (cur == null || start < cur.first ||
                (start == cur.first && length > cur.second)
            ) {
                best = Triple(start, length, value)
            }
        }

        Regex("""\d+(?:\.\d+)?""").findAll(normalizedText).forEach { m ->
            m.value.toDoubleOrNull()?.let { d ->
                if (d <= Int.MAX_VALUE) consider(m.range.first, m.value.length, d.toInt())
            }
        }
        for ((word, value) in NUMBER_WORDS) {
            val regex = Regex("""(?:^|\s)(?:ال)?(${Regex.escape(word)})(?:\s|$)""")
            regex.findAll(normalizedText).forEach { m ->
                val g = m.groups[1] ?: return@forEach
                consider(g.range.first, g.value.length, value)
            }
        }
        // Compound ones + و + tens: «واحد وعشرين», «خمسه و اربعين».
        val onesAlt = ONES.keys.sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }
        val tensAlt = TENS.keys.joinToString("|") { Regex.escape(it) }
        val compound = Regex(
            """(?:^|\s)(?:ال)?($onesAlt)\s+و\s*($tensAlt)(?:\s|$)"""
        )
        compound.findAll(normalizedText).forEach { m ->
            val one = ONES[m.groupValues[1]] ?: return@forEach
            val ten = TENS[m.groupValues[2]] ?: return@forEach
            val g = m.groups[1] ?: return@forEach
            consider(g.range.first, m.value.trim().length, one + ten)
        }
        return best?.third
    }

    /** Extract all numeric values (digits only) in order. */
    fun extractNumbers(normalizedText: String): List<Double> =
        Regex("""\d+(?:\.\d+)?""").findAll(normalizedText)
            .mapNotNull { it.value.toDoubleOrNull() }
            .toList()

    /** Format a duration in seconds into natural Egyptian Arabic speech. */
    fun spokenDuration(seconds: Int): String {
        if (seconds <= 0) return "أقل من ثانية"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val parts = mutableListOf<String>()
        if (h > 0) parts += when (h) {
            1 -> "ساعة"
            2 -> "ساعتين"
            in 3..10 -> "$h ساعات"
            else -> "$h ساعة"
        }
        if (m > 0) parts += when (m) {
            1 -> "دقيقة"
            2 -> "دقيقتين"
            in 3..10 -> "$m دقايق"
            else -> "$m دقيقة"
        }
        if (s > 0 && h == 0) parts += when (s) {
            1 -> "ثانية"
            2 -> "ثانيتين"
            in 3..10 -> "$s ثواني"
            else -> "$s ثانية"
        }
        return parts.joinToString(" و")
    }

    private val UNIT_SECONDS: Map<String, Long> = mapOf(
        "ثانيه" to 1L, "ثواني" to 1L,
        "دقيقه" to 60L, "دقايق" to 60L,
        "ساعه" to 3600L, "ساعات" to 3600L,
        "يوم" to 86_400L, "ايام" to 86_400L,
        "اسبوع" to 604_800L, "اسابيع" to 604_800L
    )

    private val DUAL_UNITS: Map<String, Long> = mapOf(
        "ثانيتين" to 2L, "دقيقتين" to 120L, "ساعتين" to 7200L,
        "يومين" to 172_800L, "اسبوعين" to 1_209_600L
    )

    private val FRACTIONS: Map<String, Double> = mapOf(
        "نص" to 0.5, "ربع" to 0.25, "تلت" to 1.0 / 3.0
    )

    /**
     * Extract a duration in seconds from an Egyptian relative-time
     * phrase. Parses ONE contiguous duration chain starting at the
     * first amount+unit: «عشر دقايق اشحن الساعه» = 600 (the trailing
     * «الساعه» is the watch being charged, not another hour),
     * «ساعه وخمس دقايق» = 3900, «ساعه الا خمسه» = 3300,
     * «نص دقيقه» = 30, «واحد وعشرين دقيقه» = 1260, «دقيقه ونص» = 90.
     * «الساعه» (definite) never counts as an hour unit.
     */
    fun parseDurationSeconds(normalizedSegment: String): Int? {
        val tokens = normalizedSegment.trim().split(" ")
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null

        // Amount (as Double) starting at token [i], and tokens consumed.
        fun amountAt(i: Int): Pair<Double, Int>? {
            if (i >= tokens.size) return null
            val rawTok = tokens[i]
            val stripped = rawTok.removePrefix("ال")
            val tok = if (stripped != rawTok &&
                (ONES.containsKey(stripped) || FRACTIONS.containsKey(stripped) ||
                    NUMBER_WORDS.any { it.first == stripped })
            ) stripped else rawTok
            tok.toDoubleOrNull()?.let { return it to 1 }
            FRACTIONS[tok]?.let { return it to 1 }
            // Compound ones + و + tens.
            val one = ONES[tok]
            if (one != null && i + 1 < tokens.size) {
                val next = tokens[i + 1]
                val ten = when {
                    next.startsWith("و") -> TENS[next.removePrefix("و")]
                    next == "و" && i + 2 < tokens.size -> TENS[tokens[i + 2]]
                    else -> null
                }
                if (ten != null) {
                    return (one + ten).toDouble() to if (next == "و") 3 else 2
                }
            }
            NUMBER_WORDS.firstOrNull { it.first == tok }?.let {
                return it.second.toDouble() to 1
            }
            return null
        }

        fun unitAt(i: Int): Long? =
            if (i < tokens.size) UNIT_SECONDS[tokens[i]] else null

        // One amount+unit (or dual, or bare unit = 1) at [i]:
        // returns (seconds, unitSeconds, nextIndex) or null.
        fun termAt(i: Int): Triple<Double, Long, Int>? {
            if (i >= tokens.size) return null
            DUAL_UNITS[tokens[i]]?.let { secs ->
                return Triple(secs.toDouble(), secs / 2, i + 1)
            }
            val amount = amountAt(i)
            if (amount != null) {
                val unit = unitAt(i + amount.second) ?: return null
                return Triple(amount.first * unit, unit, i + amount.second + 1)
            }
            val unit = unitAt(i) ?: return null
            return Triple(unit.toDouble(), unit, i + 1)
        }

        // Find where the duration chain starts.
        var start = -1
        for (i in tokens.indices) {
            if (termAt(i) != null) {
                start = i
                break
            }
        }
        if (start < 0) return null

        var total = 0.0
        var pos = start
        var lastUnit = 0L
        var first = true
        while (true) {
            val term = termAt(pos) ?: break
            if (!first && term.third == pos) break
            total += term.first
            lastUnit = term.second
            pos = term.third
            first = false

            // Continuations: «ونص / وربع / وتلت» fraction of last unit,
            // «الا خمسه (دقايق) / الا ربع» subtraction, «وخمس دقايق» more.
            var progressed = true
            while (progressed && pos < tokens.size) {
                progressed = false
                val tok = tokens[pos]
                val gluedFraction = if (tok.startsWith("و")) {
                    FRACTIONS[tok.removePrefix("و")]
                } else {
                    null
                }
                when {
                    gluedFraction != null -> {
                        total += gluedFraction * lastUnit
                        pos++
                        progressed = true
                    }
                    tok == "الا" -> {
                        // «ساعه الا ربع» fraction of the hour;
                        // «ساعه الا خمسه» five of the next-smaller unit;
                        // «ساعه الا خمس دقايق» explicit unit.
                        val frac = if (pos + 1 < tokens.size) {
                            FRACTIONS[tokens[pos + 1]]
                        } else {
                            null
                        }
                        val explicit = termAt(pos + 1)
                        when {
                            explicit != null && tokens.getOrNull(pos + 1) !in FRACTIONS -> {
                                total -= explicit.first
                                pos = explicit.third
                                progressed = true
                            }
                            frac != null -> {
                                total -= frac * lastUnit
                                pos += 2
                                progressed = true
                            }
                            else -> {
                                val amount = amountAt(pos + 1)
                                if (amount != null) {
                                    val smaller = when (lastUnit) {
                                        3600L -> 60L
                                        60L -> 1L
                                        86_400L -> 3600L
                                        else -> lastUnit
                                    }
                                    total -= amount.first * smaller
                                    pos += 1 + amount.second
                                    progressed = true
                                }
                            }
                        }
                    }
                    tok == "و" && termAt(pos + 1) != null -> {
                        // Handled by the outer loop after consuming «و».
                        pos++
                        progressed = false
                    }
                    tok.startsWith("و") && tok.length > 1 &&
                        termAt(pos) == null -> {
                        // «وخمس دقايق»: amount glued to the conjunction.
                        val amountTok = tok.removePrefix("و")
                        val amount = amountTok.toDoubleOrNull()
                            ?: ONES[amountTok]?.toDouble()
                            ?: NUMBER_WORDS.firstOrNull { it.first == amountTok }
                                ?.second?.toDouble()
                        val unit = unitAt(pos + 1)
                        if (amount != null && unit != null) {
                            total += amount * unit
                            lastUnit = unit
                            pos += 2
                            progressed = true
                        }
                    }
                }
            }
            if (pos >= tokens.size || termAt(pos) == null) break
            // A following bare term only continues the chain if it was
            // joined by «و» (consumed above); otherwise it is payload.
            if (tokens.getOrNull(pos - 1) != "و") break
        }

        val rounded = Math.round(total)
        if (rounded <= 0 || rounded > 366L * 86_400L) return null
        return rounded.toInt()
    }

    /** Current Egyptian-friendly clock string (e.g. "الساعة 3 وربع العصر"). */
    fun spokenTime(timeMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance().apply { timeInMillis = timeMs }
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val period = when {
            hour24 < 5 -> "بالليل"
            hour24 < 12 -> "الصبح"
            hour24 < 17 -> "الضهر"
            hour24 < 20 -> "العصر"
            else -> "بالليل"
        }
        val hour12 = when {
            hour24 == 0 -> 12
            hour24 > 12 -> hour24 - 12
            else -> hour24
        }
        val spokenHour = if (minute == 45) {
            if (hour12 == 12) 1 else hour12 + 1
        } else {
            hour12
        }
        val minuteLabel = when (minute) {
            0 -> " بالظبط"
            15 -> " وربع"
            30 -> " ونص"
            45 -> " إلا ربع"
            else -> " و$minute دقيقة"
        }
        return "$spokenHour$minuteLabel $period"
    }

    /** Compact context timestamp for AI prompts (keeps token count tiny). */
    fun promptTimeStamp(timeMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance().apply { timeInMillis = timeMs }
        val days = arrayOf("الأحد", "الاتنين", "التلات", "الأربع", "الخميس", "الجمعة", "السبت")
        val dayName = days[(cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val month = cal.get(Calendar.MONTH) + 1
        val year = cal.get(Calendar.YEAR)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE).toString().padStart(2, '0')
        return "$dayName $day/$month/$year $hour:$minute"
    }
}
