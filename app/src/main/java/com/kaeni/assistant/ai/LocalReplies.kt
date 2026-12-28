package com.kaeni.assistant.ai

import com.kaeni.assistant.actions.PhoneAction
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class LocalReply(
    val reply: String,
    val action: PhoneAction? = null
)

/**
 * Instant on-device answers for the everyday stuff (time, date, greeting,
 * joke, timer, alarm, thanks, goodbye). These never touch any API, so they
 * cost zero quota and work even with no internet and no key at all.
 * Anything not clearly matched returns null and goes to the AI brain.
 */
object LocalReplies {

    fun tryLocalReply(rawText: String): LocalReply? {
        val text = normalize(rawText)
        if (text.isBlank()) return null
        val words = text.split(" ").filter { it.isNotBlank() }

        // Timer / alarm first: they contain numbers and action words.
        timerReply(text)?.let { return it }
        alarmReply(text)?.let { return it }

        // Time
        if (text.contains("الساعه كام") || text.contains("كام الساعه") ||
            text == "الوقت" || text.contains("الوقت كام") ||
            (words.size <= 3 && text.contains("الساعه"))
        ) {
            return LocalReply(timeReply())
        }

        // Date / day
        if (text.contains("النهارده ايه") || text.contains("اليوم ايه") ||
            text.contains("تاريخ النهارده") || text.contains("كام في الشهر") ||
            text.contains("ايه التاريخ") || text.contains("احنا يوم ايه")
        ) {
            return LocalReply(dateReply())
        }

        // Joke
        if (text.contains("نكته") || text.contains("ضحكني") || text.contains("قول حاجه تضحك")) {
            return LocalReply(JOKES.random())
        }

        // Greeting (short utterances only, so real questions still reach the brain)
        if (words.size <= 4) {
            when {
                text.startsWith("السلام عليكم") || text.startsWith("سلام عليكم") ->
                    return LocalReply("وعليكم السلام يا صاحبي، أهلاً بيك.")
                text.startsWith("صباح الخير") || text.startsWith("صباح الفل") ||
                    text.startsWith("صباح النور") ->
                    return LocalReply("صباح الفل عليك يا صاحبي، يومك سعيد إن شاء الله.")
                text.startsWith("مساء الخير") || text.startsWith("مساء الفل") ||
                    text.startsWith("مساء النور") ->
                    return LocalReply("مساء الفل عليك يا صاحبي.")
                text.startsWith("ازيك") || text.startsWith("عامل ايه") ||
                    text.startsWith("اخبارك ايه") || text.startsWith("ايه الاخبار") ->
                    return LocalReply("أنا تمام وزي الفل، إنت عامل إيه؟")
                text.startsWith("اهلا") || text.startsWith("هاي") || text.startsWith("يا كائني") ->
                    return LocalReply("أهلاً بيك يا صاحبي، أنا سامعك.")
                text.contains("شكرا") || text.contains("تسلم") ->
                    return LocalReply("العفو يا صاحبي، أنا موجود على طول.")
                text.startsWith("مع السلامه") || text.startsWith("باي") ||
                    text.contains("تصبح علي خير") ->
                    return LocalReply("مع السلامة يا صاحبي، ناديني وقت ما تحتاجني.")
            }
        }

        return null
    }

    private fun timeReply(): String {
        val cal = Calendar.getInstance()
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
        return if (minute == 0) {
            "الساعة دلوقتي $hour12 بالظبط $period."
        } else {
            "الساعة دلوقتي $hour12 و$minute دقيقة $period."
        }
    }

    private fun dateReply(): String {
        val fmt = SimpleDateFormat("EEEE d MMMM yyyy", Locale("ar", "EG"))
        return "النهارده ${fmt.format(Calendar.getInstance().time)}."
    }

    /** «اعمل تايمر 10 دقايق» / «مؤقت 30 ثانية» / «عد خمس دقايق» */
    private fun timerReply(text: String): LocalReply? {
        val isTimer = text.contains("تايمر") || text.contains("مؤقت") ||
            text.contains("موقت") || text.contains("عد ")
        if (!isTimer) return null
        val amount = extractNumber(text) ?: return null
        val seconds = when {
            text.contains("نص ساعه") -> 30 * 60
            text.contains("ربع ساعه") -> 15 * 60
            text.contains("ثانيه") || text.contains("ثواني") -> amount
            text.contains("ساعه") && !text.contains("دقيقه") && !text.contains("دقايق") -> amount * 3600
            else -> amount * 60 // minutes by default
        }
        if (seconds <= 0) return null
        val spoken = when {
            seconds % 3600 == 0 -> "${seconds / 3600} ساعة"
            seconds % 60 == 0 -> "${seconds / 60} دقيقة"
            else -> "$seconds ثانية"
        }
        return LocalReply(
            reply = "حاضر يا صاحبي، عملت لك تايمر $spoken.",
            action = PhoneAction(
                "SET_TIMER",
                JSONObject().put("seconds", seconds).put("label", "كائني")
            )
        )
    }

    /** «صحيني الساعة 7» / «اعمل منبه الساعة 7 ونص» / «منبه 9 بالليل» */
    private fun alarmReply(text: String): LocalReply? {
        val isAlarm = text.contains("منبه") || text.contains("صحيني") ||
            text.contains("اصحيني") || text.contains("صحني")
        if (!isAlarm) return null
        var hour = extractNumber(text) ?: return null
        if (hour !in 0..23) return null
        val minute = when {
            text.contains("ونص") -> 30
            text.contains("وربع") -> 15
            text.contains("الا ربع") -> { hour -= 1; 45 }
            else -> extractMinuteAfterHour(text) ?: 0
        }
        if (hour < 0) hour += 24
        val evening = text.contains("بالليل") || text.contains("مساء") ||
            text.contains("بليل") || text.contains("المغرب") || text.contains("العشا")
        if (evening && hour in 1..11) hour += 12
        val spokenHour = if (hour == 0) 12 else if (hour > 12) hour - 12 else hour
        val spokenMinute = if (minute == 0) "" else " و$minute دقيقة"
        return LocalReply(
            reply = "حاضر يا صاحبي، ظبطت لك المنبه الساعة $spokenHour$spokenMinute.",
            action = PhoneAction(
                "SET_ALARM",
                JSONObject().put("hour", hour).put("minute", minute).put("label", "كائني")
            )
        )
    }

    private fun extractMinuteAfterHour(text: String): Int? {
        // "الساعه 7 و 25" style
        val match = Regex("""\d+\s*و\s*(\d{1,2})""").find(text) ?: return null
        val m = match.groupValues[1].toIntOrNull() ?: return null
        return if (m in 0..59) m else null
    }

    private fun extractNumber(text: String): Int? {
        Regex("""\d+""").find(text)?.value?.toIntOrNull()?.let { return it }
        for ((word, value) in NUMBER_WORDS) {
            if (text.contains(word)) return value
        }
        return null
    }

    private val NUMBER_WORDS = listOf(
        "خمسه واربعين" to 45, "خمسه وتلاتين" to 35, "خمسه وعشرين" to 25,
        "خمسه عشر" to 15, "خمستاشر" to 15, "اربعتاشر" to 14, "تلتاشر" to 13,
        "اتناشر" to 12, "حداشر" to 11, "عشره" to 10, "تسعه" to 9,
        "تمانيه" to 8, "سبعه" to 7, "سته" to 6, "خمسه" to 5,
        "اربعه" to 4, "تلاته" to 3, "اتنين" to 2, "واحد" to 1,
        "نص ساعه" to 30, "ربع ساعه" to 15, "عشرين" to 20,
        "تلاتين" to 30, "اربعين" to 40, "خمسين" to 50, "ستين" to 60
    )

    private val JOKES = listOf(
        "مرة واحد اشترى نضارة شمس، قعد يستنى الشمس تلبسها.",
        "مرة واحد راح للدكتور قاله كل ما أشرب شاي عيني توجعني، قاله شيل المعلقة من الكوباية.",
        "مرة واحد بخيل وقع منه جنيه، فضل يدور عليه لحد ما صرف خمسة جنيه مواصلات.",
        "مرة واحد نام بدري، صحي لقى نفسه لسه نايم.",
        "مرة واحد اشترى ساعة ضد المية، حطها في الحوض عشان يتأكد، غرقت الساعة وفضل هو صاحي.",
        "مرة واحد قال لصاحبه أنا بقيت غني، قاله إزاي؟ قاله بقيت أعد فلوسي وأنا نايم.",
        "مرة واحد ركب تاكسي، السواق قاله رايح فين؟ قاله أنا اللي بسألك إنت اللي سايق.",
        "مرة واحد فتح التلاجة لقى النور شغال، قاله إنت صاحي من إمتى؟"
    )

    private fun normalize(text: String): String {
        val westernDigits = buildString {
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
        return westernDigits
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
    }
}
