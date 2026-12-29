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
     * - Western digits
     * - Strip tashkeel (diacritics) and tatweel
     * - Unify alef forms (أ إ آ → ا), alif maqsura (ى → ي), ta marbuta (ة → ه), hamza carriers (ئ → ي, ؤ → و)
     * - Strip punctuation (keeping + and / and . inside numbers when keepMathSymbols is true)
     * - Collapse whitespace & lowercase
     */
    fun normalize(raw: String, keepMathSymbols: Boolean = false): String {
        val western = toWesternDigits(raw)
        val unified = western
            .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('ئ', 'ي')
            .replace('ؤ', 'و')
        val depunct = if (keepMathSymbols) {
            unified.replace(Regex("[؟?!،,؛:]"), " ")
        } else {
            unified.replace(Regex("[؟?!.،,؛:]"), " ")
        }
        return depunct
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.getDefault())
            .trim()
    }

    /** Lightweight key normalization without punctuation stripping for app/contact matching. */
    fun normalizeName(raw: String): String = toWesternDigits(raw)
        .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ى', 'ي')
        .replace('ة', 'ه')
        .replace('ئ', 'ي')
        .replace('ؤ', 'و')
        .lowercase(Locale.getDefault())
        .trim()

    /** Removes a leading wake phrase from normalized text. */
    fun stripWakePhrase(normalizedText: String, extraWakePhrases: List<String> = emptyList()): String {
        var t = normalizedText.trim()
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

    /** Egyptian Arabic weekday names -> Calendar day-of-week constant. */
    val WEEKDAYS: Map<String, Int> = mapOf(
        "الاحد" to Calendar.SUNDAY,
        "حد" to Calendar.SUNDAY,
        "الاتنين" to Calendar.MONDAY,
        "الاثنين" to Calendar.MONDAY,
        "التلات" to Calendar.TUESDAY,
        "الثلاثاء" to Calendar.TUESDAY,
        "الاربعاء" to Calendar.WEDNESDAY,
        "الاربعا" to Calendar.WEDNESDAY,
        "الاربع" to Calendar.WEDNESDAY,
        "الخميس" to Calendar.THURSDAY,
        "الجمعه" to Calendar.FRIDAY,
        "السبت" to Calendar.SATURDAY
    )

    /** Egyptian Arabic number words ordered longest-first to avoid partial matches. */
    val NUMBER_WORDS: List<Pair<String, Int>> = listOf(
        "خمسه واربعين" to 45, "خمسه وتلاتين" to 35, "خمسه وعشرين" to 25,
        "خمسه وخمسين" to 55, "اربعه وعشرين" to 24,
        "تسعتاشر" to 19, "تمنتاشر" to 18, "سبعتاشر" to 17, "ستاشر" to 16,
        "خمستاشر" to 15, "خمسه عشر" to 15, "اربعتاشر" to 14, "تلتاشر" to 13, "تلاتاشر" to 13,
        "اتناشر" to 12, "اثناشر" to 12, "حداشر" to 11,
        "نص ساعه" to 30, "ربع ساعه" to 15, "تلت ساعه" to 20,
        "ساعتين" to 2, "دقيقتين" to 2, "ثانيتين" to 2, "يومين" to 2,
        "تسعين" to 90, "تمانين" to 80, "سبعين" to 70, "ستين" to 60,
        "خمسين" to 50, "اربعين" to 40, "تلاتين" to 30, "عشرين" to 20,
        "عشره" to 10, "عشر" to 10, "تسعه" to 9, "تسع" to 9,
        "تمانيه" to 8, "تمن" to 8, "سبعه" to 7, "سبع" to 7,
        "سته" to 6, "ست" to 6, "خمسه" to 5, "خمس" to 5,
        "اربعه" to 4, "اربع" to 4, "تلاته" to 3, "تلات" to 3,
        "اتنين" to 2, "اثنين" to 2,
        "واحده" to 1, "واحد" to 1, "ميه" to 100, "مايه" to 100, "الف" to 1000
    )

    /** Extract first integer or Egyptian number word from normalized text. */
    fun extractNumber(normalizedText: String): Int? {
        Regex("""\d+""").find(normalizedText)?.value?.toIntOrNull()?.let { return it }
        for ((word, value) in NUMBER_WORDS) {
            if (word.contains(" ")) {
                if (normalizedText.contains(word)) return value
            } else {
                // Word-boundary check prevents "ست" matching "استنى" or "واحد" matching "الواحد"
                if (Regex("""(?:^|\s)${Regex.escape(word)}(?:\s|$)""").containsMatchIn(normalizedText)) {
                    return value
                }
            }
        }
        return null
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

    /** Extract duration in seconds from an Egyptian relative-time phrase (e.g. "ساعتين ونص", "عشر دقايق"). */
    fun parseDurationSeconds(normalizedSegment: String): Int? {
        val seg = normalizedSegment.trim()
        if (seg.isBlank()) return null

        // Special whole expressions first
        if (seg.contains("ساعتين ونص")) return 150 * 60
        if (seg.contains("ساعتين وربع")) return 135 * 60
        if (seg.contains("ساعه ونص")) return 90 * 60
        if (seg.contains("ساعه وربع")) return 75 * 60
        if (seg.contains("ساعه الا ربع")) return 45 * 60
        if (seg.contains("ساعه الا تلت")) return 40 * 60
        if (seg.contains("نص ساعه")) return 30 * 60
        if (seg.contains("ربع ساعه")) return 15 * 60
        if (seg.contains("تلت ساعه")) return 20 * 60
        if (seg.contains("ساعتين")) return 2 * 3600
        if (seg.contains("دقيقتين ونص")) return 150
        if (seg.contains("دقيقتين")) return 120
        if (seg.contains("ثانيتين")) return 2

        // The unit is the FIRST unit mentioned: in «عشر دقايق اشحن
        // الساعه» the minutes come first and «الساعه» later is the
        // clock/watch being charged, not an hour unit. «الساعه» with
        // the definite article never counts as an hour unit either.
        fun firstIndexOf(vararg words: String): Int =
            words.map { seg.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1
        val hourIndex = listOf(
            firstIndexOf("ساعات", "ساعتين"),
            Regex("""(?<!ال)ساعه""").find(seg)?.range?.first ?: -1
        ).filter { it >= 0 }.minOrNull() ?: -1
        val minuteIndex = firstIndexOf("دقيقه", "دقايق", "دقيقتين")
        val secondIndex = firstIndexOf("ثانيه", "ثواني", "ثانيتين")
        val unitIndex = listOf(hourIndex, minuteIndex, secondIndex)
            .filter { it >= 0 }.minOrNull() ?: return null
        val hasHours = unitIndex == hourIndex
        val hasMinutes = unitIndex == minuteIndex

        val amount = extractNumber(seg) ?: 1
        if (amount <= 0) return null

        val base = when {
            hasHours -> amount * 3600
            hasMinutes -> amount * 60
            else -> amount
        }
        val extra = when {
            hasHours && seg.contains("ونص") -> 30 * 60
            hasHours && seg.contains("وربع") -> 15 * 60
            hasMinutes && seg.contains("ونص") -> 30
            else -> 0
        }
        return base + extra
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
