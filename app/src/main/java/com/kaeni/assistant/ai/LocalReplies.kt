package com.kaeni.assistant.ai

import com.kaeni.assistant.actions.PhoneAction
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.ReminderStore
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class LocalReply(
    val reply: String,
    val action: PhoneAction? = null
)

/**
 * Instant on-device answers for everyday talk: greetings, time, date,
 * battery, jokes, timer, alarm, opening apps, YouTube/web search,
 * dialing, simple math, questions about Kaeni himself, and small talk.
 * These never touch any API, so they cost zero quota and work with no
 * internet and no key. Only real questions that need thinking return
 * null and go to the AI brain.
 */
object LocalReplies {

    fun tryLocalReply(
        rawText: String,
        batteryPercent: Int? = null,
        isCharging: Boolean = false
    ): LocalReply? {
        var text = normalize(rawText)
        if (text.isBlank()) return null
        // Strip the wake phrase so «يا كائني الساعة كام» matches like
        // «الساعة كام» instead of falling through to the paid brain.
        text = stripWakePhrase(text)
        if (text.isBlank()) return LocalReply("أيوه يا صاحبي، أنا سامعك. عايز إيه؟")
        val words = text.split(" ").filter { it.isNotBlank() }

        // Assistant extras first, all on-device: memory, WhatsApp to a
        // named contact, the Roborock vacuum / smart home, and the
        // notification inbox. None of these burn any API quota.
        // Internal reminders before memory/timer: «فكرني بكرة
        // الساعة خمسة بمعاد الدكتور» is a Kaeni reminder, while
        // «فكرني بمعاد الدكتور» (no time) stays a memory fact and
        // «فكرني بعد عشر دقايق» (no text) stays a phone timer.
        reminderReply(rawText, text)?.let { return it }
        memoryReply(rawText, text)?.let { return it }
        whatsappReply(rawText, text)?.let { return it }
        homeReply(text)?.let { return it }
        notificationsReply(text)?.let { return it }

        // Actions with numbers / app names first.
        timerReply(text)?.let { return it }
        alarmReply(text)?.let { return it }
        dialReply(text)?.let { return it }
        openReply(text)?.let { return it }
        searchReply(text)?.let { return it }

        // Battery
        if (text.contains("بطاريه") || text.contains("الشحن كام") ||
            text.contains("فاضل شحن") || text.contains("نسبه الشحن")
        ) {
            return LocalReply(batteryReply(batteryPercent, isCharging))
        }

        // Weather: honest answer, no network burned guessing.
        if (text.contains("الجو") || text.contains("الطقس") ||
            text.contains("هتمطر") || text.contains("درجه الحراره") ||
            text.contains("الجو حر") || text.contains("الجو برد")
        ) {
            return LocalReply("معرفش الجو من غير نت يا صاحبي، أنا شغال على الجهاز بس. افتح تطبيق الطقس وهتعرف على طول.")
        }

        // Time
        if (text.contains("الساعه كام") || text.contains("كام الساعه") ||
            text.contains("الوقت كام") || text.contains("الوقت ايه") ||
            text.contains("قولي الوقت") ||
            (words.size <= 4 && text.contains("الساعه"))
        ) {
            return LocalReply(timeReply())
        }

        // Date / day
        if (text.contains("النهارده ايه") || text.contains("اليوم ايه") ||
            text.contains("تاريخ النهارده") || text.contains("كام في الشهر") ||
            text.contains("ايه التاريخ") || text.contains("احنا يوم ايه") ||
            text.contains("يوم ايه النهارده") || text.contains("الشهر ايه") ||
            text.contains("سنه كام") || text.contains("احنا في سنه")
        ) {
            return LocalReply(dateReply())
        }
        if (text.contains("بكره ايه") || text.contains("تاريخ بكره") ||
            text.contains("بكره يوم ايه")
        ) {
            return LocalReply(tomorrowReply())
        }

        // Simple math
        mathReply(text)?.let { return it }

        // Joke / fact / "say something"
        if (text.contains("نكته") || text.contains("ضحكني") ||
            text.contains("قول حاجه تضحك")
        ) {
            return LocalReply(JOKES.random())
        }
        if (text.contains("معلومه") || text.contains("حكمه") ||
            text == "قول حاجه" || text == "قولي حاجه"
        ) {
            return LocalReply(FACTS.random())
        }

        // About Kaeni himself
        aboutReply(text, words)?.let { return it }

        // Greetings (a bit wider than before, still short utterances)
        if (words.size <= 6) {
            when {
                text.contains("السلام عليكم") || text.contains("سلام عليكم") ->
                    return LocalReply("وعليكم السلام يا صاحبي، أهلاً بيك.")
                text.contains("صباح الخير") || text.contains("صباح الفل") ||
                    text.contains("صباح النور") || text == "صباحو" ->
                    return LocalReply("صباح الفل عليك يا صاحبي، يومك سعيد إن شاء الله.")
                text.contains("مساء الخير") || text.contains("مساء الفل") ||
                    text.contains("مساء النور") ->
                    return LocalReply("مساء الفل عليك يا صاحبي.")
                text.contains("ازيك") || text.contains("عامل ايه") ||
                    text.contains("اخبارك") || text.contains("ايه الاخبار") ||
                    text.contains("عامل ايه النهارده") ->
                    return LocalReply("أنا تمام وزي الفل، إنت عامل إيه؟")
                text.startsWith("اهلا") || text.startsWith("هاي") ||
                    text.startsWith("هالو") || text == "سلام" ->
                    return LocalReply("أهلاً بيك يا صاحبي، أنا سامعك.")
                text.contains("شكرا") || text.contains("تسلم") ||
                    text.contains("ربنا يخليك") ->
                    return LocalReply("العفو يا صاحبي، أنا موجود على طول.")
                text.contains("مع السلامه") || text.startsWith("باي") ||
                    text.contains("تصبح علي خير") || text.contains("انا ماشي") ->
                    return LocalReply("مع السلامة يا صاحبي، ناديني وقت ما تحتاجني.")
            }
        }

        // Small talk: short utterances only, so real questions still
        // reach the brain.
        if (words.size <= 5) {
            smallTalkReply(text)?.let { return it }
        }

        return null
    }

    /**
     * On-device memory commands: «افتكر إن...»، «فكرني بكذا»,
     * «اسمي كذا» / «ناديني كذا»، «عندي معاد...»، «انت فاكر إيه عني»،
     * «مواعيدي إيه»، «امسح ذاكرتك». Payloads are taken from the raw
     * utterance so names and facts keep their real spelling.
     */
    private fun memoryReply(rawText: String, text: String): LocalReply? {
        // Recall / clear first, they contain the remember triggers.
        if (text.contains("فاكر ايه عني") || text.contains("فاكر عني ايه") ||
            text.contains("ذاكرتك فيها ايه") || text.contains("انت فاكر ايه")
        ) {
            return LocalReply(MemoryStore.spokenRecall())
        }
        if (text.contains("امسح ذاكرتك") || text.contains("انسي كل حاجه") ||
            text.contains("انس كل حاجه") || text.contains("امسح اللي فاكره")
        ) {
            MemoryStore.clearAll()
            return LocalReply("مسحت ذاكرتي كلها يا صاحبي، نبدأ من جديد.")
        }
        if (text.contains("مواعيدي ايه") || text.contains("عندي مواعيد ايه") ||
            text.contains("مواعيدي") && wordsAreFew(text)
        ) {
            val appointments = MemoryStore.facts().filter {
                val t = normalize(it.text)
                t.contains("معاد") || t.contains("موعد") || t.contains("ميعاد")
            }
            return LocalReply(
                if (appointments.isEmpty()) {
                    "مش محفوظ عندي مواعيد يا صاحبي. قولي «عندي معاد» وبعده التفاصيل وأحفظه."
                } else {
                    "مواعيدك المحفوظة: " + appointments.takeLast(4)
                        .joinToString("، و") { it.text.trimEnd('.') } + "."
                }
            )
        }

        // Name: «اسمي إسلام» / «ناديني عمو إسلام»
        val nameMatch = Regex("""(?:اسمي|ناديني|نادينى)\s+(.+)$""")
            .find(rawText.trim())
        if (nameMatch != null &&
            (text.startsWith("اسمي") || text.startsWith("انا اسمي") || text.startsWith("ناديني"))
        ) {
            val name = nameMatch.groupValues[1].trim()
                .replace(Regex("[؟?!.،,؛:]+$"), "")
                .split(" ").take(3).joinToString(" ")
            if (name.isNotBlank()) {
                MemoryStore.setUserName(name)
                return LocalReply("حاضر يا $name، حفظت اسمك عندي على الموبايل.")
            }
        }

        // Appointment stated as a fact: «عندي معاد بكرة الساعة خمسة»
        if (text.startsWith("عندي معاد") || text.startsWith("عندي موعد") ||
            text.startsWith("عندي ميعاد")
        ) {
            val fact = stripRawWakePhrase(rawText)
            val stored = MemoryStore.remember(fact)
            // If the appointment carries a parseable future time,
            // also arm Kaeni's internal reminder for it. The phone
            // alarm remains the wake-up alarm; this is Kaeni
            // speaking the reminder at its time.
            val trigger = parseReminderTrigger(text)
            val reminder = trigger?.let { ReminderStore.add(fact, it) }
            return when {
                reminder != null -> LocalReply(
                    "حفظت المعاد وهفكرك بيه ${spokenWhen(reminder.triggerAtMs)} يا صاحبي: $fact."
                )
                stored -> LocalReply("حفظت المعاد عندي يا صاحبي: $fact.")
                else -> LocalReply("المعاد ده محفوظ عندي أصلاً يا صاحبي.")
            }
        }

        // Remember: «افتكر إن...» / «خليك فاكر إن...» / «فكرني بكذا»
        // («فكرني بعد ١٠ دقايق» is a timer, handled later.)
        val isRemember = text.startsWith("افتكر") || text.startsWith("خليك فاكر") ||
            text.startsWith("سجل عندك") || text.startsWith("احفظ ان") ||
            (text.startsWith("فكرني ب") && !text.startsWith("فكرني بعد"))
        if (isRemember) {
            val payload = if (text.startsWith("فكرني ب")) {
                // «فكرني بمعاد الدكتور» → «معاد الدكتور»
                Regex("""فكرني\s*ب\s*(.+)$""")
                    .find(stripRawWakePhrase(rawText))?.groupValues?.get(1)?.trim()
            } else {
                Regex(
                    """(?:افتكر|إفتكر|خليك فاكر|سجل عندك|احفظ)\s*(?:إن|ان)?\s+(.+)$"""
                ).find(stripRawWakePhrase(rawText))?.groupValues?.get(1)?.trim()
            }?.replace(Regex("[؟?!.،,؛:]+$"), "")
            if (payload.isNullOrBlank()) {
                return LocalReply("أفتكر إيه يا صاحبي؟ قولي «افتكر إن» وبعدها الحاجة.")
            }
            return if (MemoryStore.remember(payload)) {
                LocalReply("حفظتها عندي يا صاحبي: $payload.")
            } else {
                LocalReply("دي محفوظة عندي أصلاً يا صاحبي.")
            }
        }
        return null
    }

    /**
     * Kaeni's internal reminders: «فكرني بعد ساعة أشرب مية»،
     * «فكرني بكرة الساعة خمسة بمعاد الدكتور»، «تذكيراتي إيه»،
     * «امسح التذكيرات». Only Kaeni speaking at the reminder's time;
     * the wake-up alarm stays the phone alarm («صحيني الساعة…»).
     */
    private fun reminderReply(rawText: String, text: String): LocalReply? {
        if (text.contains("تذكيراتي") || text.contains("التذكيرات ايه") ||
            text.contains("عندي تذكيرات")
        ) {
            val upcoming = ReminderStore.reminders()
                .filter { it.triggerAtMs > System.currentTimeMillis() }
            return LocalReply(
                if (upcoming.isEmpty()) {
                    "مفيش تذكيرات جاية عندي يا صاحبي. قولي «فكرني» وبعدها الوقت والحاجة."
                } else {
                    "تذكيراتك الجاية: " + upcoming.take(4).joinToString("، و") {
                        "${it.text} ${spokenWhen(it.triggerAtMs)}"
                    } + "."
                }
            )
        }
        if ((text.contains("امسح التذكيرات") || text.contains("الغي التذكيرات") ||
                text.contains("إلغي التذكيرات")) && wordsAreFew(text)
        ) {
            ReminderStore.clearAll()
            return LocalReply("مسحت تذكيراتي الداخلية كلها يا صاحبي.")
        }

        val isReminder = text.startsWith("فكرني") || text.startsWith("ذكرني") ||
            text.startsWith("نبهني") || text.startsWith("حط تذكير") ||
            text.startsWith("اعمل تذكير") || text.startsWith("تذكير ")
        if (!isReminder) return null
        // «فكرني بمعاد الدكتور» with no time is a memory fact, and
        // «فكرني بعد عشر دقايق» with no text is a phone timer:
        // both are handled by their existing paths.
        val trigger = parseReminderTrigger(text) ?: return null
        val payload = reminderPayload(rawText)
        if (payload.isBlank()) return null
        val reminder = ReminderStore.add(payload, trigger)
            ?: return LocalReply(
                "معرفتش أظبط التذكير ده يا صاحبي، قولي الوقت والحاجة بوضوح."
            )
        val exactNote = if (ReminderStore.exactAlarmAllowed()) {
            ""
        } else {
            " بس خلي بالك: إذن المنبهات الدقيقة مش مفعّل، فممكن أتأخر دقايق. " +
                "فعّله من الإعدادات ← تحية الصبح والتذكيرات."
        }
        return LocalReply(
            "حاضر يا صاحبي، هفكرك بـ«${reminder.text}» ${spokenWhen(reminder.triggerAtMs)}.$exactNote"
        )
    }

    /** Reminder text with trigger/time phrases stripped, spelling kept. */
    private fun reminderPayload(rawText: String): String {
        var payload = stripRawWakePhrase(rawText)
        val removals = listOf(
            Regex("""^(فكرني|ذكرني|نبهني|حط تذكير|اعمل تذكير|تذكير)\s*"""),
            Regex("""بعد\s+(نص ساعة|ربع ساعة|\S+\s+(دقايق|دقيقة|دقيقه|ساعات|ساعة|ساعه|ثواني|ثانية|ثانيه))\s*"""),
            Regex("""(بكرة|بكره|النهاردة|النهارده|اليوم)\s*"""),
            Regex("""يوم\s+(السبت|الأحد|الاحد|الاتنين|الاثنين|الثلاثاء|التلات|الأربعاء|الاربعاء|الخميس|الجمعة|الجمعه)\s*"""),
            Regex("""الساعة\s+\S+(\s+(ونص|وربع|إلا ربع|الا ربع|و\s*\d{1,2}))?\s*"""),
            Regex("""(بالليل|بليل|الصبح|الضهر|الظهر|العصر|المغرب|العشا|مساءً|مساء|صباحاً|صباحا)\s*""")
        )
        for (regex in removals) {
            payload = regex.replace(payload, " ")
        }
        return payload
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(Regex("^ب(?=معاد|موعد|ميعاد)"), "")
            .removePrefix("إن ")
            .removePrefix("ان ")
            .replace(Regex("[؟?!.،,؛:]+$"), "")
            .trim()
    }

    /**
     * Parse a future trigger from normalized text: «بعد ساعة»,
     * «بعد عشر دقايق», «بكرة الساعة خمسة», «النهاردة الساعة تسعة
     * بالليل», «يوم الخميس الساعة اتنين». Null when no usable
     * future time is present.
     */
    private fun parseReminderTrigger(text: String): Long? {
        val now = System.currentTimeMillis()

        // Relative: «فكرني بعد …»
        if (text.contains("بعد")) {
            val seconds = when {
                text.contains("نص ساعه") -> 30 * 60
                text.contains("ربع ساعه") -> 15 * 60
                else -> {
                    // «بعد ساعة» / «بعد دقيقة» with no number means one.
                    val amount = extractNumber(text.substringAfter("بعد")) ?: 1
                    when {
                        text.contains("ثانيه") || text.contains("ثواني") -> amount
                        text.contains("دقيقه") || text.contains("دقايق") -> amount * 60
                        text.contains("ساعه") || text.contains("ساعات") -> amount * 3600
                        else -> null
                    }
                }
            }
            if (seconds != null && seconds > 0) return now + seconds * 1000L
        }

        // Clock time, optionally tomorrow / a named weekday.
        val hour = extractHour(text) ?: return null
        var minute = when {
            text.contains("ونص") -> 30
            text.contains("وربع") -> 15
            text.contains("الا ربع") -> 45
            else -> extractMinuteAfterHour(text) ?: 0
        }
        var adjustedHour = hour
        if (text.contains("الا ربع")) adjustedHour -= 1
        if (adjustedHour < 0) adjustedHour += 24
        val evening = text.contains("بالليل") || text.contains("بليل") ||
            text.contains("مساء") || text.contains("المغرب") ||
            text.contains("العشا") || text.contains("العصر")
        val morning = text.contains("الصبح") || text.contains("صباحا") ||
            text.contains("الفجر")
        val tomorrow = text.contains("بكره")
        val weekday = WEEKDAYS.entries.firstOrNull { text.contains("يوم ${it.key}") }?.value

        fun candidate(dayOffset: Int, hour24: Int): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, hour24)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }

        val hourOptions = when {
            evening && adjustedHour in 1..11 -> listOf(adjustedHour + 12)
            morning -> listOf(adjustedHour % 12)
            adjustedHour >= 13 -> listOf(adjustedHour)
            adjustedHour == 12 -> listOf(12)
            // No period said: try both readings, nearest future wins
            // (for tomorrow, small hours read as afternoon first).
            tomorrow && adjustedHour in 1..7 ->
                listOf(adjustedHour + 12, adjustedHour)
            else -> listOf(adjustedHour, adjustedHour + 12)
        }

        val dayOffsets = when {
            weekday != null -> {
                val today = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
                var offset = (weekday - today + 7) % 7
                if (offset == 0) offset = 7
                listOf(offset)
            }
            tomorrow -> listOf(1)
            else -> listOf(0, 1)
        }

        val candidates = dayOffsets.flatMap { offset ->
            hourOptions.map { candidate(offset, it) }
        }.filter { it > now + 30_000L }
        return when {
            candidates.isEmpty() -> null
            weekday != null || tomorrow -> candidates.first()
            else -> candidates.min()
        }
    }

    private fun extractHour(text: String): Int? {
        Regex("""الساعه\s*(\d{1,2})""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { if (it in 0..23) return it }
        val afterClock = text.substringAfter("الساعه", "")
        if (afterClock.isNotBlank()) {
            extractNumber(afterClock)?.let { if (it in 0..23) return it }
        }
        // «بكرة خمسة» / «النهاردة تسعة» without the word الساعة.
        if (text.contains("بكره") || text.contains("النهارده")) {
            extractNumber(text)?.let { if (it in 0..23) return it }
        }
        return null
    }

    /** «بكرة الساعة خمسة العصر» style spoken trigger. */
    private fun spokenWhen(triggerAtMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = triggerAtMs }
        val today = Calendar.getInstance()
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val dayLabel = when {
            sameDay(cal, today) -> "النهاردة"
            sameDay(cal, tomorrow) -> "بكرة"
            else -> SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG"))
                .format(cal.time)
        }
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
        val minuteLabel = when (minute) {
            0 -> ""
            15 -> " وربع"
            30 -> " ونص"
            45 -> " إلا ربع"
            else -> " و$minute دقيقة"
        }
        val spokenHour = if (minute == 45) {
            if (hour12 == 12) 1 else hour12 + 1
        } else {
            hour12
        }
        return "$dayLabel الساعة $spokenHour$minuteLabel $period"
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    private val WEEKDAYS = mapOf(
        "الاحد" to Calendar.SUNDAY,
        "الاتنين" to Calendar.MONDAY,
        "الاثنين" to Calendar.MONDAY,
        "التلات" to Calendar.TUESDAY,
        "الثلاثاء" to Calendar.TUESDAY,
        "الاربعاء" to Calendar.WEDNESDAY,
        "الخميس" to Calendar.THURSDAY,
        "الجمعه" to Calendar.FRIDAY,
        "السبت" to Calendar.SATURDAY
    )

    private fun wordsAreFew(text: String): Boolean =
        text.split(" ").filter { it.isNotBlank() }.size <= 4

    /**
     * «ابعت واتساب لفلان وقوله كذا» — opens the WhatsApp chat with
     * the text ready; the user presses send himself. Android does
     * not allow silent sending without an accessibility service, and
     * Kaeni does not pretend otherwise.
     */
    private fun whatsappReply(rawText: String, text: String): LocalReply? {
        if (!text.contains("واتساب") && !text.contains("واتس اب")) return null
        val namePatterns = listOf(
            Regex("""ابعت\s+(?:واتساب|واتس اب)\s+ل\s*(.+?)(?:\s+وقوله|\s+قوله|\s+قولها|\s+وقولها|\s+قول له|\s+وقول له|$)"""),
            Regex("""ابعت\s+ل\s*(.+?)\s+(?:علي|على)\s+(?:واتساب|واتس اب)"""),
            Regex("""كلم\s+(.+?)\s+(?:واتساب|واتس اب)""")
        )
        var name: String? = null
        for (pattern in namePatterns) {
            val found = pattern.find(text)?.groupValues?.get(1)?.trim()
            if (!found.isNullOrBlank()) {
                name = found.split(" ").take(3).joinToString(" ")
                break
            }
        }
        if (name.isNullOrBlank()) return null // plain «افتح واتساب» etc.
        val message = Regex("""(?:وقوله|قوله|قولها|وقولها|قول له|وقول له|قولو)\s+(.+)$""")
            .find(rawText.trim())?.groupValues?.get(1)?.trim()
            ?.replace(Regex("[؟?!.،,؛:]+$"), "")
            .orEmpty()
        val reply = if (message.isBlank()) {
            "بفتح واتساب على $name يا صاحبي، اكتب ودوس إرسال بنفسك."
        } else {
            "بفتح واتساب على $name والنص جاهز يا صاحبي، دوس إرسال بنفسك."
        }
        return LocalReply(
            reply = reply,
            action = PhoneAction(
                "WHATSAPP_TO_NAME",
                JSONObject().put("name", name).put("text", message)
            )
        )
    }

    /**
     * Roborock vacuum + smart home. Full voice control needs Home
     * Assistant connected (the user does not have it yet — only the
     * Roborock app), so without it «شغل المكنسة» honestly opens the
     * Roborock app for one tap, and lights/AC say so plainly.
     */
    private fun homeReply(text: String): LocalReply? {
        val isVacuum = text.contains("مكنسه") || text.contains("روبوروك") ||
            text.contains("roborock")
        if (isVacuum) {
            val command = when {
                text.contains("وقف") || text.contains("اوقف") ||
                    text.contains("اقفل") || text.contains("اطفي") -> "stop"
                text.contains("رجع") || text.contains("ارجع") ||
                    text.contains("مكانها") || text.contains("القاعده") ||
                    text.contains("الشاحن") -> "dock"
                text.contains("شغل") || text.contains("ابدا") ||
                    text.contains("نضف") || text.contains("تنضيف") -> "start"
                else -> return null
            }
            val reply = if (AssistantPrefs.homeAssistantConfigured) {
                when (command) {
                    "start" -> "حاضر يا صاحبي، بشغل المكنسة."
                    "stop" -> "حاضر يا صاحبي، بوقف المكنسة."
                    else -> "حاضر يا صاحبي، برجع المكنسة مكانها."
                }
            } else {
                "بفتح لك تطبيق المكنسة يا صاحبي، دوس بدء التنظيف من هناك. " +
                    "التحكم الكامل بصوتك محتاج Home Assistant، وشرحه في الإعدادات."
            }
            return LocalReply(
                reply = reply,
                action = PhoneAction("VACUUM", JSONObject().put("command", command))
            )
        }

        val deviceMatch = Regex(
            """^(شغل|اطفي|اقفل|افتح)\s+(النور|التكييف|المروحه|التلفزيون|اللمبه)(?:\s|$)"""
        ).find(text) ?: return null
        val verb = deviceMatch.groupValues[1]
        val target = deviceMatch.groupValues[2]
        val turnOn = verb == "شغل" || verb == "افتح"
        if (!AssistantPrefs.homeAssistantConfigured) {
            return LocalReply(
                "معندكش Home Assistant متوصل يا صاحبي، فمش هقدر أتحكم في $target بصوتي. " +
                    "التوصيلة شرحها في إعدادات البيت الذكي."
            )
        }
        return LocalReply(
            reply = if (turnOn) "حاضر يا صاحبي، بشغل $target." else "حاضر يا صاحبي، بطفي $target.",
            action = PhoneAction(
                "HOME_ASSISTANT",
                JSONObject().put("target", target).put("on", turnOn)
            )
        )
    }

    /** «فيه إشعارات إيه» / «اقرا الإشعارات» / «امسح الإشعارات» */
    private fun notificationsReply(text: String): LocalReply? {
        if (!text.contains("اشعارات") && !text.contains("الاشعارات")) return null
        if (text.contains("امسح")) {
            NotificationInbox.clear()
            return LocalReply("مسحت الإشعارات المحفوظة يا صاحبي.")
        }
        if (text.contains("ايه") || text.contains("اقرا") ||
            text.contains("وصل") || text.contains("فيه")
        ) {
            return LocalReply(NotificationInbox.spokenSummary())
        }
        return null
    }

    /** Raw utterance minus a leading wake phrase, spelling untouched. */
    private fun stripRawWakePhrase(rawText: String): String {
        var t = rawText.trim()
        val prefixes = listOf(
            "اصحي يا كائني", "اصحى يا كائني", "يا كائني", "كائني", "اصحي", "اصحى"
        )
        for (p in prefixes) {
            if (t == p) return ""
            if (t.startsWith("$p ")) {
                t = t.removePrefix("$p ").trim()
                break
            }
        }
        return t
    }

    private fun stripWakePhrase(text: String): String {
        var t = text
        val prefixes = listOf(
            "اصحي يا كائني", "اصحى يا كائني", "يا كائني", "كائني", "اصحي", "اصحى"
        )
        for (p in prefixes) {
            val np = normalize(p)
            if (t == np) return ""
            if (t.startsWith("$np ")) {
                t = t.removePrefix("$np ").trim()
                break
            }
        }
        return t
    }

    private fun batteryReply(percent: Int?, isCharging: Boolean): String {
        if (percent == null || percent !in 0..100) {
            return "مش عارف أقرا البطارية دلوقتي يا صاحبي."
        }
        val charging = if (isCharging) " وبيشحن دلوقتي" else ""
        val mood = when {
            percent <= 15 -> "، قرب يخلص، حطه على الشاحن"
            percent <= 35 -> "، خلي بالك منه"
            else -> ""
        }
        return "البطارية $percent في المية$charging$mood."
    }

    private fun aboutReply(text: String, words: List<String>): LocalReply? {
        if (words.size > 7) return null
        return when {
            text.contains("اسمك ايه") || text.contains("انت مين") ||
                text.contains("انت ايه") ->
                LocalReply("أنا كائني، روبوت صغير عايش على مكتبك ومساعدك الشخصي.")
            text.contains("عندك كام سنه") || text.contains("عمرك كام") ->
                LocalReply("أنا لسه مولود قريب يا صاحبي، بس صاحي ومركز معاك.")
            text.contains("انت فين") ->
                LocalReply("أنا هنا على مكتبك يا صاحبي، سامعك على طول.")
            text.contains("بتعمل ايه") || text.contains("بتعرف تعمل ايه") ||
                text.contains("تقدر تعمل ايه") || text.contains("ايه امكانياتك") ->
                LocalReply("أقدر أقولك الساعة والتاريخ والبطارية، أعمل تايمر ومنبه، أفتح تطبيقات ويوتيوب، وأجاوب على أسئلتك. جربني.")
            text.contains("سامعني") || text.contains("انت صاحي") ->
                LocalReply("سامعك وصاحي يا صاحبي، قول.")
            text.contains("مين عملك") || text.contains("مين صنعك") ->
                LocalReply("إنت اللي عملتني يا صاحبي، وأنا فخور بده.")
            else -> null
        }
    }

    private fun smallTalkReply(text: String): LocalReply? {
        return when {
            text == "تمام" || text == "ماشي" || text == "حاضر" ||
                text == "اوكي" || text == "اوك" || text == "ايوه" ||
                text == "طيب" || text == "خلاص" ->
                LocalReply("تمام يا صاحبي.")
            text == "لا" || text == "لأ" || text == "مش عايز" ->
                LocalReply("براحتك يا صاحبي، أنا موجود لو احتجتني.")
            text.contains("وحشتني") ->
                LocalReply("وإنت وحشتني أكتر يا صاحبي.")
            text.contains("بحبك") ->
                LocalReply("وأنا بحبك يا صاحبي، إنت صاحبي الوحيد على المكتب ده.")
            text.contains("شاطر") || text.contains("برافو") ||
                text.contains("انت جامد") || text.contains("احسنت") ->
                LocalReply("تسلم يا صاحبي، ده من ذوقك.")
            text.contains("انت غبي") || text.contains("انت وحش") ->
                LocalReply("حقك عليّا يا صاحبي، قولي أصلح إيه وأنا أظبطه.")
            text.contains("انا تعبان") || text == "تعبان" ->
                LocalReply("سلامتك يا صاحبي، ارتاح شوية واشرب حاجة، وأنا صاحي جنبك.")
            text.contains("انا زعلان") || text == "زعلان" ||
                text.contains("انا مضايق") ->
                LocalReply("متزعلش يا صاحبي، أنا جنبك. عايز نكتة تروقك؟")
            text.contains("انا مبسوط") || text == "مبسوط" ||
                text.contains("انا فرحان") ->
                LocalReply("يا رب دايماً مبسوط يا صاحبي.")
            text.contains("انا زهقان") || text == "زهقان" ->
                LocalReply("الزهق وحش، أقولك نكتة ولا معلومة تروقك؟")
            text.contains("انا جوعان") || text == "جوعان" ->
                LocalReply("قوم كل حاجة يا صاحبي، أنا هفضل صاحي هنا مستنيك.")
            text.contains("انا عطشان") || text == "عطشان" ->
                LocalReply("اشرب مية يا صاحبي، صحتك أهم.")
            text.contains("انا نعسان") || text == "نعسان" ||
                text.contains("عايز انام") ->
                LocalReply("نام وارتاح يا صاحبي، أنا هصحيك لو ناديت عليّا.")
            text == "نام" || text == "اسكت" || text == "اهدي" ->
                LocalReply("حاضر يا صاحبي، هنام. ناديني وقت ما تحتاجني.")
            text == "استنى" || text == "استني" || text == "لحظه" ->
                LocalReply("مستنيك يا صاحبي، خد وقتك.")
            text == "كمل" || text == "وبعدين" ->
                LocalReply("أكمل إيه يا صاحبي؟ قولي الموضوع وأنا معاك.")
            text.contains("قول تاني") || text.contains("عيد تاني") ->
                LocalReply("أعيد إيه يا صاحبي؟ اسألني تاني وأنا أجاوبك.")
            text.contains("مش فاهم") ->
                LocalReply("ولا يهمك يا صاحبي، قولي الجزء اللي وقف معاك وأشرحهولك ببساطة.")
            text.contains("انا خايف") || text.contains("انا قلقان") ->
                LocalReply("متخافش يا صاحبي، أنا جنبك. خد نفس عميق وكل حاجة هتعدي.")
            text == "حلو" || text == "جميل" || text == "عظيم" ->
                LocalReply("حلو عشان إنت اللي بتقوله يا صاحبي.")
            else -> null
        }
    }

    /** «افتح واتساب» / «شغل يوتيوب» / «افتح أوبر» / «وديني على الهرم» */
    private fun openReply(text: String): LocalReply? {
        // YouTube with a query: «شغل أم كلثوم على يوتيوب»
        val ytQuery = Regex("""(?:شغل|افتح|دور علي|ابحث عن)\s+(.+?)\s+(?:علي|على|في)\s+يوتيوب""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (!ytQuery.isNullOrBlank()) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بشغل لك $ytQuery على يوتيوب.",
                action = PhoneAction(
                    "YOUTUBE_SEARCH",
                    JSONObject().put("query", ytQuery)
                )
            )
        }
        if (text == "افتح يوتيوب" || text == "شغل يوتيوب" || text == "يوتيوب") {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح يوتيوب.",
                action = PhoneAction("OPEN_APP", JSONObject().put("app", "يوتيوب"))
            )
        }
        // Uber / maps destination
        val dest = Regex("""(?:وديني|وصلني|عايز اروح)\s+(?:علي|على|ل)?\s*(.+)""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (!dest.isNullOrBlank() && dest.split(" ").size <= 5) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح الخريطة على $dest.",
                action = PhoneAction(
                    "OPEN_MAP",
                    JSONObject().put("query", dest).put("navigate", true)
                )
            )
        }
        if (text.contains("افتح اوبر") || text.contains("اطلب اوبر")) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح أوبر.",
                action = PhoneAction("OPEN_UBER", JSONObject().put("destination", ""))
            )
        }
        if (text.contains("افتح الخريطه") || text.contains("افتح الماب") ||
            text.contains("خرايط جوجل") || text.contains("خرائط جوجل")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح الخريطة.",
                action = PhoneAction(
                    "OPEN_MAP",
                    JSONObject().put("query", "").put("navigate", false)
                )
            )
        }
        // Generic app open: «افتح X» / «شغل X» with a short app name.
        val appMatch = Regex("""^(?:افتح|شغل|افتحلي|شغلي)\s+(?:تطبيق\s+|برنامج\s+)?(.+)$""")
            .find(text)
        val appName = appMatch?.groupValues?.get(1)?.trim().orEmpty()
        if (appName.isNotBlank() && appName.split(" ").size <= 3 &&
            !appName.contains("الباب") && !appName.contains("النور") &&
            !appName.contains("اغنيه") && !appName.contains("اغاني") &&
            !appName.contains("موسيقي") && !appName.contains("فيديو")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح $appName.",
                action = PhoneAction("OPEN_APP", JSONObject().put("app", appName))
            )
        }
        return null
    }

    /** «دور على X» / «ابحث عن X» → web search, no brain needed. */
    private fun searchReply(text: String): LocalReply? {
        val q = Regex("""^(?:دور علي|دور على|ابحث عن|ابحث علي|جوجل)\s+(.+)$""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (q.isNullOrBlank() || q.split(" ").size > 8) return null
        if (q.contains("يوتيوب")) return null // handled in openReply
        return LocalReply(
            reply = "حاضر يا صاحبي، بدور لك على $q.",
            action = PhoneAction("WEB_SEARCH", JSONObject().put("query", q))
        )
    }

    /** «اتصل بـ 0100...» → dialer, no brain needed. */
    private fun dialReply(text: String): LocalReply? {
        if (!text.contains("اتصل") && !text.contains("كلم الرقم")) return null
        val digits = Regex("""[+]?\d[\d\s]{6,}\d""").find(text)?.value
            ?.replace(Regex("\\s"), "") ?: return null
        return LocalReply(
            reply = "حاضر يا صاحبي، بفتح الاتصال على الرقم.",
            action = PhoneAction("DIAL_NUMBER", JSONObject().put("phone", digits))
        )
    }

    /** «كام 5 زائد 3» / «اضرب 4 في 5» / «10 على 2» */
    private fun mathReply(text: String): LocalReply? {
        val nums = Regex("""\d+(?:\.\d+)?""").findAll(text)
            .mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (nums.size != 2) return null
        val (a, b) = nums
        val result: Double = when {
            text.contains("زايد") || text.contains("+") ||
                text.contains("اجمع") || text.contains("جمع") -> a + b
            text.contains("ناقص") || text.contains("اطرح") ||
                text.contains("طرح") -> a - b
            text.contains("اضرب") || text.contains("ضرب") ||
                text.contains(" في ") || text.contains("×") ||
                text.contains("x") -> a * b
            text.contains("اقسم") || text.contains("قسمه") ||
                text.contains("علي") || text.contains("/") -> {
                if (b == 0.0) return LocalReply("مينفعش نقسم على صفر يا صاحبي.")
                a / b
            }
            else -> return null
        }
        val spoken = if (result % 1.0 == 0.0) {
            result.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", result).trimEnd('0').trimEnd('.')
        }
        return LocalReply("الناتج $spoken يا صاحبي.")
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

    private fun tomorrowReply(): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, 1)
        val fmt = SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG"))
        return "بكرة ${fmt.format(cal.time)} يا صاحبي."
    }

    /** «اعمل تايمر 10 دقايق» / «مؤقت 30 ثانية» / «فكرني بعد 10 دقايق» */
    private fun timerReply(text: String): LocalReply? {
        val isTimer = text.contains("تايمر") || text.contains("مؤقت") ||
            text.contains("موقت") || text.contains("عد ") ||
            text.contains("فكرني بعد") || text.contains("نبهني بعد")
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
        "مرة واحد فتح التلاجة لقى النور شغال، قاله إنت صاحي من إمتى؟",
        "مرة واحد سأل صاحبه إنت ليه لابس ساعة في كل إيد؟ قاله واحدة للتوقيت وواحدة للاحتياط.",
        "مرة واحد راح يشتري خريطة، البائع قاله ضاعت، قاله طب دور عليها في الخريطة."
    )

    private val FACTS = listOf(
        "معلومة: قلبك بيدق حوالي مية ألف مرة في اليوم من غير ما تاخد بالك.",
        "معلومة: العسل هو الأكل الوحيد اللي مبيبوظش، لقوا عسل عمره آلاف السنين ولسه صالح.",
        "معلومة: الأخطبوط عنده تلات قلوب ودمه أزرق.",
        "حكمة: اللي يزرع خير يحصد خير، حتى لو الحصاد اتأخر شوية.",
        "حكمة: الوقت اللي بيعدي مبيتعوضش، فخلي كل يوم ليه معنى.",
        "معلومة: مخ الإنسان بيولد كهربا تكفي تولع لمبة صغيرة."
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
