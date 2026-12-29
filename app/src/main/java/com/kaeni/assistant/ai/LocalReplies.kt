package com.kaeni.assistant.ai

import com.kaeni.assistant.actions.PhoneAction
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.StructuredMemory
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.util.ArabicText
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.random.Random

data class LocalReply(
    val reply: String,
    val action: PhoneAction? = null,
    val mood: RobotMood? = null
)

/**
 * Instant zero-cost on-device intelligence for Egyptian Arabic:
 * greetings, moods, daily briefing, shopping/tasks list, desk focus/Pomodoro,
 * internal reminders, memory, WhatsApp by name, smart home, notifications,
 * flashlight, volume, timer, alarm, opening apps, YouTube/web search, dialing,
 * math, percentages, bill splitting, unit conversions, coin/dice/choice picker,
 * non-repeating jokes & facts, and small talk.
 */
object LocalReplies {

    private var jokeBag = mutableListOf<String>()
    private var factBag = mutableListOf<String>()

    /**
     * A destructive clear-all waiting for explicit confirmation.
     * «امسح القائمة» alone never deletes: Kaeni asks first, and only
     * an affirmative next utterance (within a minute) emits the
     * clear action — which still passes through the phone-actions
     * gate in the service like every other action.
     */
    private data class PendingClear(
        val label: String,
        val actionType: String,
        val expiresAtMs: Long
    )

    @Volatile
    private var pendingClear: PendingClear? = null

    private fun askClearConfirmation(label: String, actionType: String): LocalReply {
        pendingClear = PendingClear(
            label = label,
            actionType = actionType,
            expiresAtMs = System.currentTimeMillis() + 60_000L
        )
        return LocalReply(
            reply = "متأكد يا صاحبي؟ ده هيمسح $label كلها ومش هعرف أرجعها. " +
                "قول «أيوه امسح» لو متأكد؟",
            mood = RobotMood.CURIOUS
        )
    }

    fun tryLocalReply(
        rawText: String,
        batteryPercent: Int? = null,
        isCharging: Boolean = false
    ): LocalReply? {
        var text = normalize(rawText)
        if (text.isBlank()) return null
        text = ArabicText.stripWakePhrase(text)
        if (text.isBlank()) return LocalReply("أيوه يا صاحبي، أنا سامعك. عايز إيه؟", mood = RobotMood.CURIOUS)
        val words = text.split(" ").filter { it.isNotBlank() }

        // Destructive clear awaiting confirmation?
        val pending = pendingClear
        if (pending != null) {
            pendingClear = null
            if (System.currentTimeMillis() <= pending.expiresAtMs) {
                val affirmations = setOf(
                    "ايوه", "ايوا", "اه", "اكد", "امسح", "ايوه امسح",
                    "ايوا امسح", "تمام امسح", "نفذ", "موافق", "ايوه اكد"
                )
                if (text in affirmations) {
                    return LocalReply(
                        reply = "تمام يا صاحبي، بمسح ${pending.label} دلوقتي.",
                        action = PhoneAction(pending.actionType, JSONObject()),
                        mood = RobotMood.NEUTRAL
                    )
                }
                if (text in setOf("لا", "لأ", "بلاش", "الغي", "سيبها", "مش عايز")) {
                    return LocalReply(
                        "تمام يا صاحبي، مش همسح حاجة.",
                        mood = RobotMood.HAPPY
                    )
                }
                // Any other utterance cancels the pending clear and
                // is processed normally below.
            }
        }

        // Negated commands («متشغلش الكشاف», «متامسحش القائمة»,
        // «مش عايزك تبعت») must never execute the positive action.
        if (ArabicText.isNegatedCommand(
                text,
                "مسح", "حذف", "شغل", "طفي", "قفل", "فتح", "بعت", "كلم",
                "ضيف", "حط", "فكر", "صحي", "ارمي", "ختار", "ركز", "وقف",
                "قول", "عمل", "نضف", "رجع", "دور", "بحث", "علي", "وطي",
                "كتم", "قرا", "تصل", "نام"
            )
        ) {
            return LocalReply("تمام يا صاحبي، مش هنفذ ده.", mood = RobotMood.NEUTRAL)
        }

        // 0. Async skills handled by KaeniService (weather/prayer/vision/screen):
        // LocalReplies only recognises the command; the service fetches and speaks.
        asyncCommandReply(text)?.let { return it }

        // 1. Creative smart local skills (all zero API cost)
        dailyBriefReply(text, batteryPercent, isCharging)?.let { return it }
        focusReply(text)?.let { return it }
        notesReply(rawText, text)?.let { return it }
        hardwareReply(text)?.let { return it }
        funPickerReply(rawText, text)?.let { return it }

        // 1.5 Phone control + structured memory (0.14.0)
        controlReply(rawText, text)?.let { return it }
        structuredMemoryReply(rawText, text)?.let { return it }

        // 2. Existing assistant extras
        reminderReply(rawText, text)?.let { return it }
        memoryReply(rawText, text)?.let { return it }
        whatsappReply(rawText, text)?.let { return it }
        homeReply(text)?.let { return it }
        notificationsReply(text)?.let { return it }

        // 3. Actions with numbers / app names
        timerReply(text)?.let { return it }
        alarmReply(text)?.let { return it }
        dialReply(text)?.let { return it }
        openReply(text)?.let { return it }
        searchReply(text)?.let { return it }

        // 4. Battery
        if (text.contains("بطاريه") || text.contains("الشحن كام") ||
            text.contains("فاضل شحن") || text.contains("نسبه الشحن")
        ) {
            val mood = if (batteryPercent != null && batteryPercent <= 20 && !isCharging) {
                RobotMood.SAD
            } else if (isCharging) {
                RobotMood.HAPPY
            } else {
                RobotMood.NEUTRAL
            }
            return LocalReply(batteryReply(batteryPercent, isCharging), mood = mood)
        }


        // 6. Time & date
        if (text.contains("الساعه كام") || text.contains("كام الساعه") ||
            text.contains("الوقت كام") || text.contains("الوقت ايه") ||
            text.contains("قولي الوقت") || text == "الساعه"
        ) {
            return LocalReply(timeReply(), mood = RobotMood.NEUTRAL)
        }
        if (text.contains("النهارده ايه") || text.contains("اليوم ايه") ||
            text.contains("تاريخ النهارده") || text.contains("كام في الشهر") ||
            text.contains("ايه التاريخ") || text.contains("احنا يوم ايه") ||
            text.contains("يوم ايه النهارده") || text.contains("الشهر ايه") ||
            text.contains("سنه كام") || text.contains("احنا في سنه")
        ) {
            return LocalReply(dateReply(), mood = RobotMood.NEUTRAL)
        }
        if (text.contains("بكره ايه") || text.contains("تاريخ بكره") ||
            text.contains("بكره يوم ايه")
        ) {
            return LocalReply(tomorrowReply(), mood = RobotMood.NEUTRAL)
        }

        // 7. Unit conversion, percentages, bill split & simple math
        unitConversionReply(text)?.let { return it }
        percentageReply(rawText, text)?.let { return it }
        mathReply(text)?.let { return it }

        // 8. Non-repeating jokes & facts
        if (ArabicText.hasPhrase(text, "نكته") || text.contains("ضحكني") ||
            text.contains("قول حاجه تضحك")
        ) {
            return LocalReply(nextJoke(), mood = RobotMood.LAUGHING)
        }
        if (ArabicText.hasAnyPhrase(text, "معلومه", "حكمه") ||
            text == "قول حاجه" || text == "قولي حاجه"
        ) {
            return LocalReply(nextFact(), mood = RobotMood.CURIOUS)
        }

        // 9. About Kaeni himself
        aboutReply(text, words)?.let { return it }

        // 10. Greetings
        if (words.size <= 6) {
            when {
                text.contains("السلام عليكم") || text.contains("سلام عليكم") ->
                    return LocalReply("وعليكم السلام يا صاحبي، أهلاً بيك.", mood = RobotMood.HAPPY)
                text.contains("صباح الخير") || text.contains("صباح الفل") ||
                    text.contains("صباح النور") || text == "صباحو" ->
                    return LocalReply("صباح الفل عليك يا صاحبي، يومك سعيد إن شاء الله.", mood = RobotMood.HAPPY)
                text.contains("مساء الخير") || text.contains("مساء الفل") ||
                    text.contains("مساء النور") ->
                    return LocalReply("مساء الفل عليك يا صاحبي.", mood = RobotMood.HAPPY)
                text.contains("ازيك") || text.contains("عامل ايه") ||
                    text.contains("اخبارك") || text.contains("ايه الاخبار") ||
                    text.contains("عامل ايه النهارده") ->
                    return LocalReply("أنا تمام وزي الفل، إنت عامل إيه؟", mood = RobotMood.HAPPY)
                words.firstOrNull() in setOf("اهلا", "هاي", "هالو") ||
                    text == "سلام" ->
                    return LocalReply("أهلاً بيك يا صاحبي، أنا سامعك.", mood = RobotMood.HAPPY)
                ArabicText.hasAnyPhrase(text, "شكرا", "تسلم") ||
                    text.contains("ربنا يخليك") ->
                    return LocalReply("العفو يا صاحبي، أنا موجود على طول.", mood = RobotMood.LOVE)
                text.contains("مع السلامه") || words.firstOrNull() == "باي" ||
                    text.contains("تصبح علي خير") || text.contains("انا ماشي") ->
                    return LocalReply("مع السلامة يا صاحبي، ناديني وقت ما تحتاجني.", mood = RobotMood.SLEEPY)
            }
        }

        // 11. Small talk (short utterances only)
        if (words.size <= 5) {
            smallTalkReply(text)?.let { return it }
        }

        return null
    }

    // ---- Async commands (service fetches, then speaks) ----

    private fun asyncCommandReply(text: String): LocalReply? {
        // Prayer first: «الصلاة الجاية» must not fall into generic time.
        if (text.contains("الصلاه الجايه") || text.contains("الصلاه القادمه") ||
            text.contains("فاضل علي الصلاه") || text.contains("امتي الصلاه") ||
            text.contains("الاذان امتي") || text.contains("الاذان الجاي")
        ) {
            return LocalReply(
                reply = "ثانية واحدة يا صاحبي، بشوف الصلاة الجاية.",
                action = PhoneAction("NEXT_PRAYER", JSONObject()),
                mood = RobotMood.CURIOUS
            )
        }
        if (text.contains("مواقيت الصلاه") || text.contains("مواعيد الصلاه") ||
            text.contains("اوقات الصلاه") || text == "الصلاه" ||
            text.contains("صلوات النهارده")
        ) {
            return LocalReply(
                reply = "ثانية واحدة يا صاحبي، بجيب مواقيت الصلاة.",
                action = PhoneAction("PRAYER_TIMES", JSONObject()),
                mood = RobotMood.CURIOUS
            )
        }
        if (ArabicText.hasAnyPhrase(text, "الجو", "جو", "الطقس", "طقس") ||
            text.contains("هتمطر") || text.contains("درجه الحراره") ||
            text.contains("الحراره كام")
        ) {
            return LocalReply(
                reply = "ثانية واحدة يا صاحبي، بشوف الجو.",
                action = PhoneAction("WEATHER", JSONObject()),
                mood = RobotMood.CURIOUS
            )
        }
        if (text.contains("اقرا الورقه") || text.contains("اقرا اللي قدامك") ||
            text.contains("مكتوب ايه") || text.contains("اقرا دي")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بصور وبقرا.",
                action = PhoneAction("VISION_READ", JSONObject()),
                mood = RobotMood.FOCUSED
            )
        }
        if (text.contains("ايه اللي قدامك") || text.contains("شايف ايه") ||
            text.contains("بص حواليك") || text.contains("اوصف اللي قدامك") ||
            text.contains("صور وشوف")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، ببص حواليّا.",
                action = PhoneAction("VISION_DESCRIBE", JSONObject()),
                mood = RobotMood.CURIOUS
            )
        }
        if (text.contains("اقرا الشاشه") || text.contains("ايه اللي علي الشاشه") ||
            text.contains("الشاشه فيها ايه")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بقرا الشاشة.",
                action = PhoneAction("READ_SCREEN", JSONObject()),
                mood = RobotMood.FOCUSED
            )
        }
        return null
    }

    // ---- Smart Daily Briefing ----

    private fun dailyBriefReply(text: String, batteryPercent: Int?, isCharging: Boolean): LocalReply? {
        val asksBrief = text.contains("ملخص يومي") || text.contains("ملخص اليوم") ||
            text.contains("اخبار يومي") || text.contains("عندي ايه النهارده") ||
            text.contains("ورايا ايه النهارده") || text.contains("تقرير اليوم")
        if (!asksBrief) return null

        val parts = mutableListOf<String>()
        val name = runCatching { MemoryStore.userName() }.getOrDefault("").ifBlank { "صاحبي" }
        parts += "تمام يا $name، النهاردة ${SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG")).format(Calendar.getInstance().time)}"

        if (batteryPercent != null) {
            parts += "البطارية $batteryPercent في المية" + if (isCharging) " وبتشحن" else ""
        }

        val dueToday = runCatching { ReminderStore.dueToday() }.getOrDefault(emptyList())
        if (dueToday.isNotEmpty()) {
            parts += "عندك ${dueToday.size} تذكير النهاردة، أولهم ${dueToday.first().text}"
        } else {
            parts += "مفيش تذكيرات مسجلة النهاردة"
        }

        val notesCount = runCatching { QuickNotesStore.items().size }.getOrDefault(0)
        if (notesCount > 0) parts += "في قائمة الطلبات $notesCount حاجة"

        val notifCount = runCatching { NotificationInbox.items().size }.getOrDefault(0)
        if (notifCount > 0) parts += "عندك $notifCount إشعار مهم محفوظ"

        val focusDone = runCatching { FocusManager.completedToday() }.getOrDefault(0)
        if (focusDone > 0) parts += "وخلصت $focusDone جلسة تركيز"

        return LocalReply(parts.joinToString("، ") + ".", mood = RobotMood.PROUD)
    }

    // ---- Desk Focus / Pomodoro Companion ----

    private fun focusReply(text: String): LocalReply? {
        val isStop = (text.contains("وقف") || text.contains("اوقف") || text.contains("الغي") || text.contains("انهاء")) &&
            (text.contains("التركيز") || text.contains("تركيز") || text.contains("بومودورو") || text.contains("المذاكره"))
        if (isStop) {
            return LocalReply(
                reply = "وقفت جلسة التركيز يا صاحبي، خد نفسك وارتاح.",
                action = PhoneAction("STOP_FOCUS", JSONObject()),
                mood = RobotMood.HAPPY
            )
        }

        val asksRemaining = (text.contains("فاضل") || text.contains("باقي") || text.contains("كام")) &&
            (text.contains("التركيز") || text.contains("تركيز") || text.contains("بومودورو") || text.contains("الراحه") || text.contains("البريك"))
        if (asksRemaining) {
            return LocalReply(FocusManager.remainingSpoken(), mood = RobotMood.FOCUSED)
        }

        val isBreak = text.startsWith("بريك") ||
            ArabicText.hasAnyPhrase(text, "خد راحه", "اعمل بريك", "عايز بريك", "جلسه راحه")
        if (isBreak) {
            val mins = extractMinutesFromText(text, defaultMinutes = 5)
            return LocalReply(
                reply = "تمام، خدلك راحة $mins دقيقة وافصل شوية، وهقولك لما تخلص.",
                action = PhoneAction("START_FOCUS", JSONObject().put("minutes", mins).put("isBreak", true)),
                mood = RobotMood.HAPPY
            )
        }

        val isFocus = text.contains("جلسه تركيز") || text.contains("ركز معايا") ||
            text.contains("بومودورو") || text.contains("pomodoro") ||
            text.contains("جلسه مذاكره") || text.contains("وقت مذاكره") ||
            text.contains("شغل تركيز") || text.contains("ابدا تركيز")
        if (isFocus) {
            val mins = extractMinutesFromText(text, defaultMinutes = 25)
            return LocalReply(
                reply = "عاش! بدأنا جلسة تركيز $mins دقيقة. ركز في شغلك وأنا صاحي معاك.",
                action = PhoneAction("START_FOCUS", JSONObject().put("minutes", mins).put("isBreak", false)),
                mood = RobotMood.FOCUSED
            )
        }
        return null
    }

    private fun extractMinutesFromText(text: String, defaultMinutes: Int): Int {
        val durSec = ArabicText.parseDurationSeconds(text)
        if (durSec != null && durSec > 0) {
            // «بريك 30 ثانية» is a 30-second break (rounded up to the
            // 1-minute floor), never 30 minutes from the bare number.
            return ((durSec + 59) / 60).coerceIn(1, 180)
        }
        val num = ArabicText.extractNumber(text)
        return (num ?: defaultMinutes).coerceIn(1, 180)
    }

    // ---- Voice Shopping & Quick Tasks List ----

    private fun notesReply(rawText: String, text: String): LocalReply? {
        val isListContext = text.contains("قائمه") || text.contains("قايمه") ||
            text.contains("الطلبات") || text.contains("المشتريات") || text.contains("اللست") ||
            text.contains("مهامي")

        if (isListContext && (text.contains("امسح") || text.contains("فضي")) &&
            !text.contains(" من ") && !text.contains("شيل ")
        ) {
            return askClearConfirmation("قائمة الطلبات", "CLEAR_NOTES")
        }

        val removeMatch = Regex("""(?:شيل|امسح|احذف)\s+(.+?)(?:\s+من\s+(?:القائمه|القايمه|الطلبات|المشتريات|اللست))?$""")
            .find(text)
        if (removeMatch != null && (isListContext || text.contains(" من "))) {
            val target = removeMatch.groupValues[1].trim()
            if (target.isNotBlank() && target != "ذاكرتك" && target != "التذكيرات" && target != "الاشعارات") {
                val exists = runCatching { QuickNotesStore.items() }
                    .getOrDefault(emptyList())
                    .any { item ->
                        val n = normalize(item.text)
                        n == target || n.removePrefix("ال") == target.removePrefix("ال") ||
                            ArabicText.hasPhrase(n, target.removePrefix("ال"))
                    }
                return if (exists) {
                    LocalReply(
                        reply = "بشيل «$target» من القائمة يا صاحبي.",
                        action = PhoneAction(
                            "REMOVE_NOTE",
                            JSONObject().put("text", target)
                        ),
                        mood = RobotMood.HAPPY
                    )
                } else {
                    LocalReply("ملقتش «$target» في القائمة يا صاحبي.", mood = RobotMood.CURIOUS)
                }
            }
        }

        if (isListContext && (text.contains("ايه") || text.contains("اقرا") || text.contains("قولي") ||
                text.contains("فيها") || text == "مهامي")
        ) {
            return LocalReply(QuickNotesStore.spokenSummary(), mood = RobotMood.CURIOUS)
        }
        if (text.contains("عايز اشتري ايه") || text.contains("محتاج اشتري ايه")) {
            return LocalReply(QuickNotesStore.spokenSummary(), mood = RobotMood.CURIOUS)
        }

        val rawClean = ArabicText.stripRawWakePhrase(rawText)
        val addPatterns = listOf(
            Regex("""^(?:ضيف|ضف|اضف|حط)\s+(.+?)\s+(?:في|فى|على|علي|ل|إلى|الي)\s*(?:قائمة|قايمة|القائمة|القايمة|الطلبات|المشتريات|اللست|مهامي).*$"""),
            Regex("""^(?:ضيف|ضف|اضف)\s+(?:للقائمة|للقايمة|للطلبات)\s+(.+)$"""),
            Regex("""^(?:اكتب عندك|زود عندك|هاتلي)\s+(.+)$""")
        )
        for (pattern in addPatterns) {
            val payload = pattern.find(rawClean)?.groupValues?.get(1)?.trim()
            if (!payload.isNullOrBlank()) {
                val items = QuickNotesStore.splitSpokenList(payload)
                val existing = runCatching { QuickNotesStore.items() }
                    .getOrDefault(emptyList())
                    .map { normalize(it.text) }
                val fresh = items.filter { normalize(it) !in existing }
                return if (fresh.isNotEmpty()) {
                    LocalReply(
                        reply = "بسجل في القائمة: ${fresh.joinToString("، و")}.",
                        action = PhoneAction(
                            "ADD_NOTE",
                            JSONObject().put("items", fresh.joinToString("، "))
                        ),
                        mood = RobotMood.HAPPY
                    )
                } else {
                    LocalReply("دول موجودين في القائمة أصلاً يا صاحبي.", mood = RobotMood.WINKING)
                }
            }
        }
        return null
    }

    // ---- Hardware Controls (Flashlight & Volume) ----

    private fun hardwareReply(text: String): LocalReply? {
        val flashlightMention = ArabicText.hasAnyPhrase(text, "الكشاف", "كشاف", "الفلاش", "فلاش")
        val flashlightVerb = ArabicText.hasAnyPhrase(
            text, "شغل", "افتح", "ولع", "اطفي", "اقفل", "وقف", "طفي"
        )
        if ((flashlightMention && flashlightVerb) ||
            text == "كشاف" || text == "نورلي" || text == "نور لي"
        ) {
            val turnOff = text.contains("اطفي") || text.contains("اقفل") ||
                text.contains("وقف") || ArabicText.hasPhrase(text, "طفي")
            return LocalReply(
                reply = if (turnOff) "طفيت الكشاف يا صاحبي." else "شغلت الكشاف، نور لك.",
                action = PhoneAction("FLASHLIGHT", JSONObject().put("on", !turnOff)),
                mood = if (turnOff) RobotMood.NEUTRAL else RobotMood.HAPPY
            )
        }
        return when {
            text.contains("علي الصوت") || text.contains("ارفع الصوت") || text.contains("زود الصوت") ->
                LocalReply("عليتلك الصوت.", PhoneAction("VOLUME", JSONObject().put("action", "up")), RobotMood.HAPPY)
            text.contains("وطي الصوت") || text.contains("قلل الصوت") || text.contains("خفض الصوت") ->
                LocalReply("وطيتلك الصوت.", PhoneAction("VOLUME", JSONObject().put("action", "down")), RobotMood.NEUTRAL)
            text.contains("اكتم الصوت") || text.contains("كتم الصوت") || text == "ميوت" ->
                LocalReply("كتمت الصوت يا صاحبي.", PhoneAction("VOLUME", JSONObject().put("action", "mute")), RobotMood.SLEEPY)
            text.contains("رجع الصوت") || text.contains("فك الكتم") ->
                LocalReply("رجعت الصوت تاني.", PhoneAction("VOLUME", JSONObject().put("action", "unmute")), RobotMood.HAPPY)
            else -> null
        }
    }

    // ---- Fun Desk Robot Helpers (Coin, Dice, Random Number, Choice Picker) ----

    private fun funPickerReply(rawText: String, text: String): LocalReply? {
        if (text.contains("ارمي عمله") || text.contains("ملك ولا كتابه") || text.contains("قرعه")) {
            val side = if (Random.nextBoolean()) "ملك" else "كتابة"
            return LocalReply("رميت العملة وطلعت $side يا صاحبي!", mood = RobotMood.SURPRISED)
        }
        if (text.contains("ارمي زهر") || text.contains("ارمي نرد") || text == "نرد" || text == "زهر") {
            val roll = Random.nextInt(1, 7)
            return LocalReply("الزهر طلع $roll!", mood = RobotMood.HAPPY)
        }
        // Normalized spelling: «عشوائي» becomes «عشوايي» (ئ → ي).
        if (text.contains("رقم عشوايي") || text.contains("اختار رقم")) {
            val nums = ArabicText.extractNumbers(text)
                .filter { it.isFinite() }
                .map { it.toLong().coerceIn(-1_000_000_000L, 1_000_000_000L) }
            val (minV, maxV) = when {
                nums.size >= 2 -> minOf(nums[0], nums[1]) to maxOf(nums[0], nums[1])
                nums.size == 1 && nums[0] > 1 -> 1L to nums[0]
                nums.size == 1 && nums[0] < 0 -> nums[0] to 0L
                else -> 1L to 10L
            }
            // Long range with clamped bounds: maxV + 1 can never
            // overflow into a crash, however big the spoken number.
            val pick = if (minV == maxV) minV else Random.nextLong(minV, maxV + 1)
            return LocalReply("اختارلك رقم $pick.", mood = RobotMood.WINKING)
        }
        val choiceMatch = Regex("""(?:اختار|أختار|اختر)\s+(?:بين|ما بين)\s+(.+?)\s+(?:ولا|أو|او|و)\s+(.+)$""")
            .find(ArabicText.stripRawWakePhrase(rawText))
        if (choiceMatch != null) {
            val a = choiceMatch.groupValues[1].trim().replace(Regex("[؟?!.،,؛:]+$"), "")
            val b = choiceMatch.groupValues[2].trim().replace(Regex("[؟?!.،,؛:]+$"), "")
            if (a.isNotBlank() && b.isNotBlank()) {
                val pick = if (Random.nextBoolean()) a else b
                return LocalReply("أنا شايف تختار $pick يا صاحبي، توكل على الله!", mood = RobotMood.WINKING)
            }
        }
        return null
    }

    // ---- Smart Unit Conversion & Percentages ----

    private fun unitConversionReply(text: String): LocalReply? {
        if (!text.contains("كام")) return null
        val v = ArabicText.extractNumbers(text).firstOrNull()
            ?: ArabicText.extractNumber(text)?.toDouble()
            ?: return null
        if (ArabicText.hasAnyPhrase(text, "دولار", "يورو", "ريال", "دهب")) {
            return LocalReply("معرفش سعر الصرف المباشر من غير نت يا صاحبي.", mood = RobotMood.CURIOUS)
        }
        // Direction comes from mention order: the unit BEFORE «كام»
        // is the source, the one after it is the target. «5 جرام
        // كام كيلو» and «5 كيلو كام جرام» are opposite conversions.
        val kamIndex = text.indexOf("كام")
        fun unitIndex(vararg words: String): Int =
            words.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1

        // (sourceWord, targetWord) -> (value, spokenUnit)
        val kiloIdx = unitIndex("كيلو")
        val gramIdx = unitIndex("جرام")
        val meterIdx = unitIndex("متر")
        val centiIdx = unitIndex("سنتي", "سنتيمتر")
        val hourIdx = unitIndex("ساعه", "ساعات")
        val minuteIdx = unitIndex("دقيقه", "دقايق")
        val secondIdx = unitIndex("ثانيه", "ثواني")
        val dayIdx = unitIndex("يوم", "ايام")
        // Normalized spelling: «مئوي» becomes «ميوي» (ئ → ي).
        val celsiusIdx = unitIndex("ميوي", "مئوي", "سيلزيوس")
        val fahrenheitIdx = unitIndex("فهرنهايت")
        val mileIdx = unitIndex("ميل", "اميال")
        val literIdx = unitIndex("لتر")
        val milliIdx = unitIndex("مللي", "ملي")

        fun directed(a: Int, b: Int): Int = when {
            a in 0 until kamIndex && b > kamIndex -> 1   // a -> b
            b in 0 until kamIndex && a > kamIndex -> -1  // b -> a
            a >= 0 && b >= 0 && a < b -> 1
            a >= 0 && b >= 0 -> -1
            else -> 0
        }

        val (value, unit) = when {
            kiloIdx >= 0 && gramIdx >= 0 -> when (directed(kiloIdx, gramIdx)) {
                1 -> v * 1000 to "جرام"
                -1 -> v / 1000 to "كيلو"
                else -> return null
            }
            kiloIdx >= 0 && meterIdx >= 0 -> when (directed(kiloIdx, meterIdx)) {
                1 -> v * 1000 to "متر"
                -1 -> v / 1000 to "كيلو متر"
                else -> return null
            }
            meterIdx >= 0 && centiIdx >= 0 -> when (directed(meterIdx, centiIdx)) {
                1 -> v * 100 to "سنتي"
                -1 -> v / 100 to "متر"
                else -> return null
            }
            hourIdx >= 0 && minuteIdx >= 0 -> when (directed(hourIdx, minuteIdx)) {
                1 -> v * 60 to "دقيقة"
                -1 -> v / 60 to "ساعة"
                else -> return null
            }
            minuteIdx >= 0 && secondIdx >= 0 -> when (directed(minuteIdx, secondIdx)) {
                1 -> v * 60 to "ثانية"
                -1 -> v / 60 to "دقيقة"
                else -> return null
            }
            dayIdx >= 0 && hourIdx >= 0 -> when (directed(dayIdx, hourIdx)) {
                1 -> v * 24 to "ساعة"
                -1 -> v / 24 to "يوم"
                else -> return null
            }
            celsiusIdx >= 0 && fahrenheitIdx >= 0 -> when (directed(celsiusIdx, fahrenheitIdx)) {
                1 -> (v * 9 / 5) + 32 to "درجة فهرنهايت"
                -1 -> (v - 32) * 5 / 9 to "درجة مئوية"
                else -> return null
            }
            mileIdx >= 0 && kiloIdx >= 0 -> when (directed(mileIdx, kiloIdx)) {
                1 -> v * 1.60934 to "كيلو"
                -1 -> v / 1.60934 to "ميل"
                else -> return null
            }
            literIdx >= 0 && milliIdx >= 0 -> when (directed(literIdx, milliIdx)) {
                1 -> v * 1000 to "مللي"
                -1 -> v / 1000 to "لتر"
                else -> return null
            }
            else -> return null
        }
        return LocalReply("يساوي ${formatNumber(value)} $unit يا صاحبي.", mood = RobotMood.PROUD)
    }

    private fun percentageReply(rawText: String, text: String): LocalReply? {
        val hasPercent = rawText.contains("%") || rawText.contains("٪") ||
            text.contains("%") || text.contains("في الميه") ||
            text.contains("بالميه") || text.contains("خصم")
        if (!hasPercent) return null
        val nums = ArabicText.extractNumbers(text)
        if (nums.size != 2) return null
        // The percent is the number carrying the %/«في الميه» mark
        // or right after «خصم» — «500 عليها خصم 20%» must not read
        // 500 as the percent. No mark at all: do not guess the order.
        val pct = Regex("""(\d+(?:\.\d+)?)\s*(?:%|في الميه|بالميه)""")
            .find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: Regex("""خصم\s*(\d+(?:\.\d+)?)""")
                .find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: return null
        val base = if (nums[0] == pct && nums[1] != pct) nums[1] else nums[0]
        if (pct < 0 || pct > 1000) return null
        val part = base * (pct / 100.0)
        return if (text.contains("خصم") || text.contains("بعد الخصم")) {
            val after = base - part
            LocalReply(
                "بعد خصم ${formatNumber(pct)} في المية من ${formatNumber(base)}، السعر يبقى ${formatNumber(after)} (وفّرت ${formatNumber(part)}).",
                mood = RobotMood.PROUD
            )
        } else {
            LocalReply(
                "${formatNumber(pct)} في المية من ${formatNumber(base)} يساوي ${formatNumber(part)}.",
                mood = RobotMood.PROUD
            )
        }
    }

    private fun formatNumber(value: Double): String = if (value % 1.0 == 0.0) {
        value.toLong().toString()
    } else {
        String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
    }

    // ---- Memory ----

    private fun memoryReply(rawText: String, text: String): LocalReply? {
        if (text.contains("فاكر ايه عني") || text.contains("فاكر عني ايه") ||
            text.contains("ذاكرتك فيها ايه") || text.contains("انت فاكر ايه")
        ) {
            return LocalReply(MemoryStore.spokenRecall(), mood = RobotMood.CURIOUS)
        }
        if (text.contains("امسح ذاكرتك") || text.contains("انسي كل حاجه") ||
            text.contains("انس كل حاجه") || text.contains("امسح اللي فاكره")
        ) {
            return askClearConfirmation("ذاكرتي", "CLEAR_MEMORY")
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
                },
                mood = RobotMood.CURIOUS
            )
        }

        val nameMatch = Regex("""(?:اسمي|ناديني|نادينى)\s+(.+)$""").find(rawText.trim())
        if (nameMatch != null &&
            (text.startsWith("اسمي") || text.startsWith("انا اسمي") || text.startsWith("ناديني"))
        ) {
            val name = nameMatch.groupValues[1].trim()
                .replace(Regex("[؟?!.،,؛:]+$"), "")
                .split(" ").take(3).joinToString(" ")
            // «اسمي ايه؟» is a question, not a name to store.
            if (name.isNotBlank() && normalize(name) !in setOf("ايه", "مين", "ايه يا كائني")) {
                return LocalReply(
                    reply = "حاضر يا $name، بحفظ اسمك عندي على الموبايل.",
                    action = PhoneAction("SET_USER_NAME", JSONObject().put("name", name)),
                    mood = RobotMood.LOVE
                )
            }
        }

        if (text.startsWith("عندي معاد") || text.startsWith("عندي موعد") ||
            text.startsWith("عندي ميعاد")
        ) {
            val fact = ArabicText.stripRawWakePhrase(rawText)
            val alreadyKnown = runCatching { MemoryStore.facts() }
                .getOrDefault(emptyList())
                .any { normalize(it.text) == normalize(fact) }
            val trigger = parseReminderTrigger(text)
            return when {
                trigger != null -> LocalReply(
                    reply = "بحفظ المعاد وهفكرك بيه ${spokenWhen(trigger)} يا صاحبي: $fact.",
                    action = PhoneAction(
                        "ADD_REMINDER",
                        JSONObject()
                            .put("text", fact)
                            .put("triggerAtMs", trigger)
                            .put("rememberText", fact)
                    ),
                    mood = RobotMood.HAPPY
                )
                alreadyKnown -> LocalReply(
                    "المعاد ده محفوظ عندي أصلاً يا صاحبي.",
                    mood = RobotMood.WINKING
                )
                else -> LocalReply(
                    reply = "بحفظ المعاد عندي يا صاحبي: $fact.",
                    action = PhoneAction("REMEMBER", JSONObject().put("text", fact)),
                    mood = RobotMood.HAPPY
                )
            }
        }

        val isRemember = text.startsWith("افتكر") || text.startsWith("خليك فاكر") ||
            text.startsWith("سجل عندك") || text.startsWith("احفظ ان") ||
            (text.startsWith("فكرني ب") && !text.startsWith("فكرني بعد"))
        if (isRemember) {
            val payload = if (text.startsWith("فكرني ب")) {
                Regex("""فكرني\s*ب\s*(.+)$""")
                    .find(ArabicText.stripRawWakePhrase(rawText))?.groupValues?.get(1)?.trim()
            } else {
                Regex(
                    """(?:افتكر|إفتكر|خليك فاكر|سجل عندك|احفظ)\s*(?:إن|ان)?\s+(.+)$"""
                ).find(ArabicText.stripRawWakePhrase(rawText))?.groupValues?.get(1)?.trim()
            }?.replace(Regex("[؟?!.،,؛:]+$"), "")
            if (payload.isNullOrBlank()) {
                return LocalReply("أفتكر إيه يا صاحبي؟ قولي «افتكر إن» وبعدها الحاجة.", mood = RobotMood.CURIOUS)
            }
            val alreadyKnown = runCatching { MemoryStore.facts() }
                .getOrDefault(emptyList())
                .any { normalize(it.text) == normalize(payload) }
            return if (alreadyKnown) {
                LocalReply("دي محفوظة عندي أصلاً يا صاحبي.", mood = RobotMood.WINKING)
            } else {
                LocalReply(
                    reply = "بحفظها عندي يا صاحبي: $payload.",
                    action = PhoneAction("REMEMBER", JSONObject().put("text", payload)),
                    mood = RobotMood.HAPPY
                )
            }
        }
        return null
    }

    // ---- Internal Reminders ----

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
                },
                mood = RobotMood.CURIOUS
            )
        }
        if ((text.contains("امسح التذكيرات") || text.contains("الغي التذكيرات")) &&
            wordsAreFew(text)
        ) {
            return askClearConfirmation("التذكيرات", "CLEAR_REMINDERS")
        }

        val isReminder = text.startsWith("فكرني") || text.startsWith("ذكرني") ||
            text.startsWith("نبهني") || text.startsWith("حط تذكير") ||
            text.startsWith("اعمل تذكير") || text.startsWith("تذكير ")
        if (!isReminder) return null
        val trigger = parseReminderTrigger(text) ?: return null
        val payload = reminderPayload(rawText)
        if (payload.isBlank()) return null
        if (trigger <= System.currentTimeMillis()) {
            return LocalReply(
                "الوقت ده عدى خلاص يا صاحبي، قولي وقت جاي.",
                mood = RobotMood.SAD
            )
        }
        val exactNote = if (ReminderStore.exactAlarmAllowed()) {
            ""
        } else {
            " بس خلي بالك: إذن المنبهات الدقيقة مش مفعّل، فممكن أتأخر دقايق. " +
                "فعّله من الإعدادات ← تحية الصبح والتذكيرات."
        }
        return LocalReply(
            reply = "حاضر يا صاحبي، هفكرك بـ«$payload» ${spokenWhen(trigger)}.$exactNote",
            action = PhoneAction(
                "ADD_REMINDER",
                JSONObject().put("text", payload).put("triggerAtMs", trigger)
            ),
            mood = RobotMood.HAPPY
        )
    }

    private fun reminderPayload(rawText: String): String {
        var payload = ArabicText.stripRawWakePhrase(rawText)
        val removals = listOf(
            Regex("""^(فكرني|ذكرني|نبهني|حط تذكير|اعمل تذكير|تذكير)\s*"""),
            Regex("""بعد\s+(ساعتين ونص|ساعتين وربع|ساعتين|دقيقتين ونص|دقيقتين|ساعة ونص|ساعه ونص|ساعة وربع|ساعه وربع|نص ساعة|نص ساعه|ربع ساعة|ربع ساعه|تلت ساعة|تلت ساعه|\S+\s+(دقايق|دقيقة|دقيقه|ساعات|ساعة|ساعه|ثواني|ثانية|ثانيه))\s*"""),
            Regex("""بعد\s+(بكرة|بكره)\s*"""),
            Regex("""(بكرة|بكره|النهاردة|النهارده|اليوم)\s*"""),
            Regex("""يوم\s+(السبت|الأحد|الاحد|الاتنين|الاثنين|الثلاثاء|التلات|الأربعاء|الاربعاء|الأربعا|الاربع|الخميس|الجمعة|الجمعه)\s*"""),
            Regex("""الساعة\s+\S+(\s+(ونص|وربع|وتلت|إلا ربع|الا ربع|إلا تلت|الا تلت|إلا\s+\S+|الا\s+\S+|و\s*\d{1,2}))?\s*"""),
            Regex("""\d{1,2}:\d{2}\s*"""),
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
            .removePrefix("اني ")
            .removePrefix("إني ")
            .replace(Regex("[؟?!.،,؛:]+$"), "")
            .trim()
    }

    /**
     * Parses a future trigger timestamp from normalized Egyptian Arabic text.
     * Supports relative expressions (ساعتين ونص, دقيقتين, نص ساعة, بعد 10 دقايق)
     * scoped strictly to the text AFTER "بعد", plus clock times & Egyptian weekdays.
     */
    internal fun parseReminderTrigger(text: String, nowMs: Long = System.currentTimeMillis()): Long? {
        // «بعد بكرة» is two days out, not tomorrow; it must be
        // checked before the generic «بعد <duration>» / «بكرة» paths.
        val afterTomorrow = text.contains("بعد بكره")
        if (!afterTomorrow && ArabicText.hasPhrase(text, "بعد")) {
            val afterBaad = text.substringAfter("بعد").trim()
            val seconds = ArabicText.parseDurationSeconds(afterBaad)
            if (seconds != null && seconds > 0) return nowMs + seconds * 1000L
        }

        val clock = parseClock(text) ?: return null
        val tomorrow = !afterTomorrow && text.contains("بكره")
        val weekday = ArabicText.WEEKDAYS.entries
            .filter { it.key.length > 3 }
            .firstOrNull { ArabicText.hasPhrase(text, it.key) }?.value
        val nextWeek = text.contains("الجايه") || text.contains("الجاي")

        fun candidate(dayOffset: Int, hour24: Int): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, hour24)
                set(Calendar.MINUTE, clock.minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }

        val hourOptions = clock.hour24Options
        val dayOffsets = when {
            weekday != null -> {
                val today = Calendar.getInstance().apply { timeInMillis = nowMs }
                    .get(Calendar.DAY_OF_WEEK)
                var offset = (weekday - today + 7) % 7
                // «يوم الجمعة الصبح» said on Friday morning means
                // TODAY if the time is still ahead; only a passed
                // time (or an explicit «الجاية») rolls a week.
                if (offset == 0 && (nextWeek ||
                        hourOptions.none { candidate(0, it) > nowMs + 30_000L })
                ) {
                    offset = 7
                }
                listOf(offset)
            }
            afterTomorrow -> listOf(2)
            tomorrow -> listOf(1)
            else -> listOf(0, 1)
        }

        val candidates = dayOffsets.flatMap { offset ->
            hourOptions.map { candidate(offset, it) }
        }.filter { it > nowMs + 30_000L }
        return when {
            candidates.isEmpty() -> null
            weekday != null || tomorrow || afterTomorrow -> candidates.first()
            else -> candidates.min()
        }
    }

    private data class ClockTime(val hour24Options: List<Int>, val minute: Int)

    /**
     * Parse a spoken clock time: «الساعة 5:30», «خمسة ونص»,
     * «خمسة إلا خمسة», «12 بالليل», «5 العصر». Returns the possible
     * 24h hours (one when a period word pins it down, otherwise the
     * plausible options in preference order) and the minute.
     */
    private fun parseClock(text: String): ClockTime? {
        var hour: Int? = null
        var minute: Int? = null

        // Colon form first: «5:30» keeps both parts.
        Regex("""(\d{1,2}):(\d{2})""").find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            val min = m.groupValues[2].toIntOrNull()
            if (h != null && min != null && h in 0..23 && min in 0..59) {
                hour = h
                minute = min
            }
        }
        if (hour == null) {
            hour = extractHour(text) ?: run {
                // «صحيني خمسة إلا خمسة الصبح» / «12 الضهر»: the hour
                // is the number right before «إلا» or the period word.
                val beforeElla = Regex("""(\S+)\s+الا\s+\S+""").find(text)
                    ?.groupValues?.get(1)
                val beforePeriod = Regex(
                    """(\S+)\s+(?:الصبح|الضهر|الظهر|العصر|المغرب|العشا|بالليل|بليل|مساء|صباحا)(?:\s|$)"""
                ).find(text)?.groupValues?.get(1)
                listOfNotNull(beforeElla, beforePeriod)
                    .firstNotNullOfOrNull { token ->
                        token.toIntOrNull()?.takeIf { it in 0..23 }
                            ?: ArabicText.extractNumber(token)?.takeIf { it in 0..23 }
                    }
            } ?: return null
        }
        var h = hour ?: return null
        if (minute == null) {
            minute = when {
                text.contains("ونص") -> 30
                text.contains("وربع") -> 15
                text.contains("وتلت") -> 20
                text.contains("الا ربع") -> { h -= 1; 45 }
                text.contains("الا تلت") -> { h -= 1; 40 }
                else -> {
                    // «خمسة إلا خمسة» = 4:55, «خمسة وخمسة» = 5:05.
                    val minus = Regex("""الا\s+(\d{1,2})""").find(text)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""الا\s+(\S+)""").find(text)
                            ?.groupValues?.get(1)
                            ?.let { ArabicText.extractNumber(it) }
                    when {
                        minus != null && minus in 1..59 -> {
                            h -= 1
                            60 - minus
                        }
                        else -> extractMinuteAfterHour(text) ?: 0
                    }
                }
            }
        }
        if (h < 0) h += 24
        val m = minute ?: 0
        if (m !in 0..59) return null

        val hourOptions = when {
            // «12 بالليل» is midnight, «واحدة بالليل» is 01:00,
            // «8 بالليل» is 20:00.
            text.contains("بالليل") || text.contains("بليل") -> listOf(
                when (h) {
                    12 -> 0
                    in 6..11 -> h + 12
                    else -> h
                }
            )
            text.contains("مساء") -> listOf(
                when (h) {
                    12 -> 0
                    in 1..11 -> h + 12
                    else -> h
                }
            )
            // «5 العصر» is 17:00, never 05:00.
            text.contains("العصر") -> listOf(
                when (h) {
                    in 1..7 -> h + 12
                    else -> h
                }
            )
            text.contains("المغرب") || text.contains("العشا") -> listOf(
                when (h) {
                    12 -> 0
                    in 4..11 -> h + 12
                    else -> h
                }
            )
            text.contains("الضهر") || text.contains("الظهر") -> listOf(
                when (h) {
                    in 1..4 -> h + 12
                    else -> h
                }
            )
            text.contains("الصبح") || text.contains("صباحا") ||
                text.contains("الفجر") -> listOf(if (h == 12) 0 else h)
            h >= 13 -> listOf(h)
            h == 12 -> listOf(12, 0)
            text.contains("بكره") && h in 1..7 -> listOf(h + 12, h)
            else -> listOf(h, h + 12)
        }
        return ClockTime(hourOptions, m)
    }

    private fun extractHour(text: String): Int? {
        Regex("""الساعه\s*(\d{1,2})""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { if (it in 0..23) return it }
        val afterClock = text.substringAfter("الساعه", "")
        if (afterClock.isNotBlank()) {
            ArabicText.extractNumber(afterClock)?.let { if (it in 0..23) return it }
        }
        if (text.contains("بكره") || text.contains("النهارده") ||
            ArabicText.WEEKDAYS.keys.any { it.length > 3 && ArabicText.hasPhrase(text, it) }
        ) {
            ArabicText.extractNumber(text)?.let { if (it in 0..23) return it }
        }
        return null
    }

    private fun spokenWhen(triggerAtMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = triggerAtMs }
        val today = Calendar.getInstance()
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val dayLabel = when {
            sameDay(cal, today) -> "النهاردة"
            sameDay(cal, tomorrow) -> "بكرة"
            else -> SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG")).format(cal.time)
        }
        return "$dayLabel الساعة ${ArabicText.spokenTime(triggerAtMs)}"
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    private fun wordsAreFew(text: String): Boolean =
        text.split(" ").filter { it.isNotBlank() }.size <= 4

    // ---- WhatsApp ----

    private fun whatsappReply(rawText: String, text: String): LocalReply? {
        if (!text.contains("واتساب") && !text.contains("واتس اب")) return null
        val namePatterns = listOf(
            Regex("""ابعت\s+(?:رساله\s+)?(?:واتساب|واتس اب)\s+ل\s*(.+?)(?:\s+وقوله|\s+قوله|\s+قولها|\s+وقولها|\s+قول له|\s+وقول له|$)"""),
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
        if (name.isNullOrBlank()) return null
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
            ),
            mood = RobotMood.HAPPY
        )
    }

    // ---- Smart Home ----

    private fun homeReply(text: String): LocalReply? {
        val isVacuum = text.contains("مكنسه") || text.contains("روبوروك") || text.contains("roborock")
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
                action = PhoneAction("VACUUM", JSONObject().put("command", command)),
                mood = RobotMood.HAPPY
            )
        }

        val deviceMatch = Regex(
            """^(شغل|اطفي|اقفل|افتح)\s+((?:ال)?(?:نور|لمبه|تكييف|مروحه|تلفزيون)(?:\s+(?!بسرعه|دلوقتي|لو)\S+)?)(?:\s|$)"""
        ).find(text) ?: return null
        val verb = deviceMatch.groupValues[1]
        val target = deviceMatch.groupValues[2].trim()
        val turnOn = verb == "شغل" || verb == "افتح"
        if (!AssistantPrefs.homeAssistantConfigured) {
            return LocalReply(
                "معندكش Home Assistant متوصل يا صاحبي، فمش هقدر أتحكم في $target بصوتي. " +
                    "التوصيلة شرحها في إعدادات البيت الذكي.",
                mood = RobotMood.CURIOUS
            )
        }
        return LocalReply(
            reply = if (turnOn) "حاضر يا صاحبي، بشغل $target." else "حاضر يا صاحبي، بطفي $target.",
            action = PhoneAction(
                "HOME_ASSISTANT",
                JSONObject().put("target", target).put("on", turnOn)
            ),
            mood = RobotMood.HAPPY
        )
    }

    // ---- Notifications ----

    private fun notificationsReply(text: String): LocalReply? {
        if (!text.contains("اشعارات") && !text.contains("الاشعارات")) return null
        if (text.contains("امسح")) {
            return askClearConfirmation("الإشعارات المحفوظة", "CLEAR_NOTIFICATIONS")
        }
        if (text.contains("ايه") || text.contains("اقرا") ||
            text.contains("وصل") || text.contains("فيه")
        ) {
            return LocalReply(NotificationInbox.spokenSummary(), mood = RobotMood.CURIOUS)
        }
        return null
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
                LocalReply("أنا كائني، روبوت صغير عايش على مكتبك ومساعدك الشخصي.", mood = RobotMood.PROUD)
            text.contains("عندك كام سنه") || text.contains("عمرك كام") ->
                LocalReply("أنا لسه مولود قريب يا صاحبي، بس صاحي ومركز معاك.", mood = RobotMood.WINKING)
            text.contains("انت فين") ->
                LocalReply("أنا هنا على مكتبك يا صاحبي، سامعك على طول.", mood = RobotMood.HAPPY)
            text.contains("بتعمل ايه") || text.contains("بتعرف تعمل ايه") ||
                text.contains("تقدر تعمل ايه") || text.contains("ايه امكانياتك") ->
                LocalReply(
                    "أقدر أقولك ملخص يومك، أعمل جلسة تركيز، أحفظ قائمة طلباتك وتذكيراتك، أفتح تطبيقات ويوتيوب وكشاف، وأحسب وأجاوب أسئلتك. جربني!",
                    mood = RobotMood.PROUD
                )
            text.contains("سامعني") || text.contains("انت صاحي") ->
                LocalReply("سامعك وصاحي يا صاحبي، قول.", mood = RobotMood.CURIOUS)
            text.contains("مين عملك") || text.contains("مين صنعك") ->
                LocalReply("إنت اللي عملتني يا صاحبي، وأنا فخور بده.", mood = RobotMood.LOVE)
            else -> null
        }
    }

    private fun smallTalkReply(text: String): LocalReply? {
        return when {
            text == "تمام" || text == "ماشي" || text == "حاضر" ||
                text == "اوكي" || text == "اوك" || text == "ايوه" ||
                text == "طيب" || text == "خلاص" ->
                LocalReply("تمام يا صاحبي.", mood = RobotMood.HAPPY)
            text == "لا" || text == "لأ" || text == "مش عايز" ->
                LocalReply("براحتك يا صاحبي، أنا موجود لو احتجتني.", mood = RobotMood.NEUTRAL)
            text.contains("وحشتني") ->
                LocalReply("وإنت وحشتني أكتر يا صاحبي.", mood = RobotMood.LOVE)
            text.contains("بحبك") ->
                LocalReply("وأنا بحبك يا صاحبي، إنت صاحبي الوحيد على المكتب ده.", mood = RobotMood.LOVE)
            text.contains("شاطر") || text.contains("برافو") ||
                text.contains("انت جامد") || text.contains("احسنت") ->
                LocalReply("تسلم يا صاحبي، ده من ذوقك.", mood = RobotMood.PROUD)
            text.contains("انت غبي") || text.contains("انت وحش") ->
                LocalReply("حقك عليّا يا صاحبي، قولي أصلح إيه وأنا أظبطه.", mood = RobotMood.SAD)
            text.contains("انا تعبان") || text == "تعبان" ->
                LocalReply("سلامتك يا صاحبي، ارتاح شوية واشرب حاجة، وأنا صاحي جنبك.", mood = RobotMood.SAD)
            text.contains("انا زعلان") || text == "زعلان" || text.contains("انا مضايق") ->
                LocalReply("متزعلش يا صاحبي، أنا جنبك. عايز نكتة تروقك؟", mood = RobotMood.SAD)
            text.contains("انا مبسوط") || text == "مبسوط" || text.contains("انا فرحان") ->
                LocalReply("يا رب دايماً مبسوط يا صاحبي.", mood = RobotMood.HAPPY)
            text.contains("انا زهقان") || text == "زهقان" ->
                LocalReply("الزهق وحش، أقولك نكتة ولا معلومة تروقك؟", mood = RobotMood.WINKING)
            text.contains("انا جوعان") || text == "جوعان" ->
                LocalReply("قوم كل حاجة يا صاحبي، أنا هفضل صاحي هنا مستنيك.", mood = RobotMood.WINKING)
            text.contains("انا عطشان") || text == "عطشان" ->
                LocalReply("اشرب مية يا صاحبي، صحتك أهم.", mood = RobotMood.HAPPY)
            text.contains("انا نعسان") || text == "نعسان" || text.contains("عايز انام") ->
                LocalReply("نام وارتاح يا صاحبي، أنا هصحيك لو ناديت عليّا.", mood = RobotMood.SLEEPY)
            text == "نام" || text == "اسكت" || text == "اهدي" ->
                LocalReply("حاضر يا صاحبي، هنام. ناديني وقت ما تحتاجني.", mood = RobotMood.SLEEPY)
            text == "استنى" || text == "استني" || text == "لحظه" ->
                LocalReply("مستنيك يا صاحبي، خد وقتك.", mood = RobotMood.CURIOUS)
            text == "كمل" || text == "وبعدين" ->
                LocalReply("أكمل إيه يا صاحبي؟ قولي الموضوع وأنا معاك.", mood = RobotMood.CURIOUS)
            text.contains("قول تاني") || text.contains("عيد تاني") ->
                LocalReply("أعيد إيه يا صاحبي؟ اسألني تاني وأنا أجاوبك.", mood = RobotMood.CURIOUS)
            text.contains("مش فاهم") ->
                LocalReply("ولا يهمك يا صاحبي، قولي الجزء اللي وقف معاك وأشرحهولك ببساطة.", mood = RobotMood.CURIOUS)
            text.contains("انا خايف") || text.contains("انا قلقان") ->
                LocalReply("متخافش يا صاحبي، أنا جنبك. خد نفس عميق وكل حاجة هتعدي.", mood = RobotMood.LOVE)
            text == "حلو" || text == "جميل" || text == "عظيم" ->
                LocalReply("حلو عشان إنت اللي بتقوله يا صاحبي.", mood = RobotMood.LOVE)
            else -> null
        }
    }

    // ---- Open / Search / Dial ----

    private fun openReply(text: String): LocalReply? {
        val ytQuery = Regex("""(?:شغل|افتح|دور علي|ابحث عن)\s+(.+?)\s+(?:علي|على|في)\s+يوتيوب""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (!ytQuery.isNullOrBlank()) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بشغل لك $ytQuery على يوتيوب.",
                action = PhoneAction("YOUTUBE_SEARCH", JSONObject().put("query", ytQuery)),
                mood = RobotMood.HAPPY
            )
        }
        if (text == "افتح يوتيوب" || text == "شغل يوتيوب" || text == "يوتيوب") {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح يوتيوب.",
                action = PhoneAction("OPEN_APP", JSONObject().put("app", "يوتيوب")),
                mood = RobotMood.HAPPY
            )
        }
        val dest = Regex("""(?:وديني|وصلني|عايز اروح)\s+(?:علي|على|ل)?\s*(.+)""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (!dest.isNullOrBlank() && dest.split(" ").size <= 5) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح الخريطة على $dest.",
                action = PhoneAction("OPEN_MAP", JSONObject().put("query", dest).put("navigate", true)),
                mood = RobotMood.HAPPY
            )
        }
        if (text.contains("افتح اوبر") || text.contains("اطلب اوبر")) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح أوبر.",
                action = PhoneAction("OPEN_UBER", JSONObject().put("destination", "")),
                mood = RobotMood.HAPPY
            )
        }
        if (text.contains("افتح الخريطه") || text.contains("افتح الماب") ||
            text.contains("خرايط جوجل") || text.contains("خرائط جوجل")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح الخريطة.",
                action = PhoneAction("OPEN_MAP", JSONObject().put("query", "").put("navigate", false)),
                mood = RobotMood.HAPPY
            )
        }
        val appMatch = Regex("""^(?:افتح|شغل|افتحلي|شغلي)\s+(?:تطبيق\s+|برنامج\s+)?(.+)$""").find(text)
        val appName = appMatch?.groupValues?.get(1)?.trim().orEmpty()
        if (appName.isNotBlank() && appName.split(" ").size <= 3 &&
            !appName.contains("الباب") && !appName.contains("النور") &&
            !appName.contains("اغنيه") && !appName.contains("اغاني") &&
            !appName.contains("موسيقي") && !appName.contains("فيديو")
        ) {
            return LocalReply(
                reply = "حاضر يا صاحبي، بفتح $appName.",
                action = PhoneAction("OPEN_APP", JSONObject().put("app", appName)),
                mood = RobotMood.HAPPY
            )
        }
        return null
    }

    private fun searchReply(text: String): LocalReply? {
        val q = Regex("""^(?:دور علي|ابحث عن|ابحث علي|جوجل)\s+(.+)$""")
            .find(text)?.groupValues?.get(1)?.trim()
        if (q.isNullOrBlank() || q.split(" ").size > 8) return null
        if (q.contains("يوتيوب")) return null
        return LocalReply(
            reply = "حاضر يا صاحبي، بدور لك على $q.",
            action = PhoneAction("WEB_SEARCH", JSONObject().put("query", q)),
            mood = RobotMood.CURIOUS
        )
    }

    private fun dialReply(text: String): LocalReply? {
        if (!text.contains("اتصل") && !text.contains("كلم الرقم")) return null
        val digits = Regex("""[+]?\d[\d\s]{6,}\d""").find(text)?.value
            ?.replace(Regex("\\s"), "") ?: return null
        return LocalReply(
            reply = "حاضر يا صاحبي، بفتح الاتصال على الرقم.",
            action = PhoneAction("DIAL_NUMBER", JSONObject().put("phone", digits)),
            mood = RobotMood.HAPPY
        )
    }

    private fun mathReply(text: String): LocalReply? {
        val nums = ArabicText.extractNumbers(text)
        if (nums.size != 2) return null
        val (a, b) = nums
        val isSplitBill = text.contains("الحساب") || text.contains("نقسم")
        val result: Double = when {
            text.contains("زايد") || text.contains("+") ||
                text.contains("اجمع") || text.contains("جمع") -> a + b
            text.contains("ناقص") || text.contains("اطرح") ||
                text.contains("طرح") -> a - b
            text.contains("اضرب") || text.contains("ضرب") ||
                Regex("""\d\s*(?:في|×|x)\s*\d""").containsMatchIn(text) -> a * b
            isSplitBill || text.contains("اقسم") || text.contains("قسمه") ||
                Regex("""\d\s*(?:علي|/)\s*\d""").containsMatchIn(text) -> {
                if (b == 0.0) return LocalReply("مينفعش نقسم على صفر يا صاحبي.", mood = RobotMood.SURPRISED)
                a / b
            }
            else -> return null
        }
        val spoken = formatNumber(result)
        return if (isSplitBill) {
            LocalReply("كل واحد هيدفع $spoken جنيه يا صاحبي.", mood = RobotMood.PROUD)
        } else {
            LocalReply("الناتج $spoken يا صاحبي.", mood = RobotMood.PROUD)
        }
    }

    private fun timeReply(): String =
        "الساعة دلوقتي ${ArabicText.spokenTime()}."

    private fun dateReply(): String {
        val fmt = SimpleDateFormat("EEEE d MMMM yyyy", Locale("ar", "EG"))
        return "النهارده ${fmt.format(Calendar.getInstance().time)}."
    }

    private fun tomorrowReply(): String {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val fmt = SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG"))
        return "بكرة ${fmt.format(cal.time)} يا صاحبي."
    }

    private fun timerReply(text: String): LocalReply? {
        val isCount = ArabicText.hasPhrase(text, "عد") ||
            text.contains("عد تنازلي")
        val isTimer = text.contains("تايمر") || text.contains("مؤقت") ||
            text.contains("موقت") || isCount ||
            text.contains("فكرني بعد") || text.contains("نبهني بعد") ||
            (text.contains("منبه") && ArabicText.hasPhrase(text, "بعد"))
        if (!isTimer) return null
        val segment = if (ArabicText.hasPhrase(text, "بعد")) {
            text.substringAfter("بعد")
        } else {
            text
        }
        val seconds = ArabicText.parseDurationSeconds(segment) ?: run {
            val amount = ArabicText.extractNumber(segment) ?: return null
            if (amount <= 0) return null
            // «عد 10» counts ten SECONDS; a bare «تايمر 10» is the
            // conventional ten minutes.
            if (isCount) amount else amount * 60
        }
        if (seconds <= 0) return null
        return LocalReply(
            reply = "حاضر يا صاحبي، بعمل لك تايمر ${ArabicText.spokenDuration(seconds)}، أكد من شاشة الساعة.",
            action = PhoneAction("SET_TIMER", JSONObject().put("seconds", seconds).put("label", "كائني")),
            mood = RobotMood.FOCUSED
        )
    }

    private fun alarmReply(text: String): LocalReply? {
        val isAlarm = text.contains("منبه") || text.contains("صحيني") ||
            text.contains("اصحيني") || text.contains("صحني")
        if (!isAlarm) return null
        // «منبه بعد عشر دقايق» is a timer, handled before this.
        val clock = parseClock(text) ?: return null
        val hour = clock.hour24Options.first()
        val minute = clock.minute
        val spokenHour = if (hour == 0) 12 else if (hour > 12) hour - 12 else hour
        val spokenMinute = if (minute == 0) "" else " و$minute دقيقة"
        return LocalReply(
            reply = "حاضر يا صاحبي، بظبط لك المنبه الساعة $spokenHour$spokenMinute، أكد من شاشة الساعة.",
            action = PhoneAction("SET_ALARM", JSONObject().put("hour", hour).put("minute", minute).put("label", "كائني")),
            mood = RobotMood.HAPPY
        )
    }

    private fun extractMinuteAfterHour(text: String): Int? {
        Regex("""\d+\s*و\s*(\d{1,2})(?:\s|$)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?.let { if (it in 0..59) return it }
        // «خمسة وخمسة» / «خمسة و عشرة»: minute as a number word.
        val afterWaw = Regex("""\S+\s+و\s*(\S+)""").find(text)
            ?.groupValues?.get(1) ?: return null
        val m = ArabicText.extractNumber(afterWaw) ?: return null
        return if (m in 0..59) m else null
    }

    private fun nextJoke(): String {
        if (jokeBag.isEmpty()) jokeBag = JOKES.shuffled().toMutableList()
        return jokeBag.removeAt(0)
    }

    private fun nextFact(): String {
        if (factBag.isEmpty()) factBag = FACTS.shuffled().toMutableList()
        return factBag.removeAt(0)
    }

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
        "مرة واحد راح يشتري خريطة، البائع قاله ضاعت، قاله طب دور عليها في الخريطة.",
        "مرة واحد مهندس اتجوز دكتورة، خلفوا طفل بيكتب الكشف على أوتوكاد.",
        "مرة واحد حط الموبايل في التلاجة عشان كان بيسخن، لقى البطارية ساقعة ومش راضية تشتغل."
    )

    private val FACTS = listOf(
        "معلومة: قلبك بيدق حوالي مية ألف مرة في اليوم من غير ما تاخد بالك.",
        "معلومة: العسل هو الأكل الوحيد اللي مبيبوظش، لقوا عسل عمره آلاف السنين ولسه صالح.",
        "معلومة: الأخطبوط عنده تلات قلوب ودمه أزرق.",
        "حكمة: اللي يزرع خير يحصد خير، حتى لو الحصاد اتأخر شوية.",
        "حكمة: الوقت اللي بيعدي مبيتعوضش، فخلي كل يوم ليه معنى.",
        "معلومة: مخ الإنسان بيولد كهربا تكفي تولع لمبة صغيرة.",
        "معلومة: القطط بتنام حوالي سبعين في المية من حياتها، ومرتاحة أكتر مننا.",
        "معلومة: الموز يعتبر توت علمياً، بس الفراولة لأ!"
    )

    private fun normalize(text: String): String = ArabicText.normalize(text)

    /** Accessibility phone control commands (optional, user-enabled). */
    private fun controlReply(rawText: String, text: String): LocalReply? {
        when {
            text in setOf("ارجع", "ارجع ورا", "رجوع", "back") ->
                return LocalReply("حاضر، راجع.", PhoneAction("CONTROL_BACK", JSONObject()), RobotMood.NEUTRAL)
            text in setOf("الرئيسيه", "الرئيسية", "الشاشه الرئيسيه", "هوم", "home") ->
                return LocalReply("حاضر، على الرئيسية.", PhoneAction("CONTROL_HOME", JSONObject()), RobotMood.NEUTRAL)
            text in setOf("التطبيقات الاخيره", "الأخيرة", "الاخيره", "recents") ->
                return LocalReply("حاضر، دي التطبيقات الأخيرة.", PhoneAction("CONTROL_RECENTS", JSONObject()), RobotMood.NEUTRAL)
            text in setOf("مرر لتحت", "نزل لتحت", "اسكرول لتحت", "scroll down") ->
                return LocalReply("حاضر، بنزّل.", PhoneAction("CONTROL_SCROLL_DOWN", JSONObject()), RobotMood.NEUTRAL)
            text in setOf("مرر لفوق", "طلع لفوق", "اسكرول لفوق", "scroll up") ->
                return LocalReply("حاضر، بطلّع.", PhoneAction("CONTROL_SCROLL_UP", JSONObject()), RobotMood.NEUTRAL)
        }
        Regex("""^(?:دوس|اضغط|كليك)\s+(?:على\s+)?(.+)$""").find(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotBlank()) {
                val dangerous = com.kaeni.assistant.actions.AppNicknames.isDangerousLabel(target)
                return if (dangerous) {
                    LocalReply(
                        "«$target» دي خطوة مؤثرة يا صاحبي، مش هدوسها من غير تأكيدك الصريح. قول «أكد دوس على $target» لو متأكد؟",
                        mood = RobotMood.CURIOUS
                    )
                } else {
                    LocalReply("حاضر، بدوس على $target.", PhoneAction("CONTROL_CLICK_TEXT", JSONObject().put("text", target)), RobotMood.NEUTRAL)
                }
            }
        }
        Regex("""^اكد\s+دوس\s+(?:على\s+)?(.+)$""").find(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotBlank()) {
                return LocalReply(
                    "تمام، بدوس على $target زي ما أكدت.",
                    PhoneAction("CONTROL_CLICK_TEXT", JSONObject().put("text", target), userConfirmedDangerousClick = true),
                    RobotMood.NEUTRAL
                )
            }
        }
        Regex("""^(?:اكتب|اكتبلي)\s+(.+)$""").find(rawText.trim())?.let { m ->
            val toType = m.groupValues[1].trim()
            // «اكتب عندك» is the notes command, handled elsewhere.
            if (toType.isNotBlank() && !normalize(toType).startsWith("عندك")) {
                return LocalReply("حاضر، بكتبها في الخانة المفتوحة.", PhoneAction("CONTROL_TYPE_TEXT", JSONObject().put("text", toType)), RobotMood.NEUTRAL)
            }
        }
        return null
    }

    /** Structured memory: forget / recall-by-topic / summary. */
    private fun structuredMemoryReply(rawText: String, text: String): LocalReply? {
        Regex("""^(?:انسى|انس|انسَ)\s+(.+)$""").find(text)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) {
                return LocalReply(
                    "حاضر، بنسى اللي يخص «$q» من ذاكرتي المنظمة.",
                    PhoneAction("FORGET_STRUCTURED", JSONObject().put("text", q)),
                    RobotMood.NEUTRAL
                )
            }
        }
        if (text in setOf("ذاكرتك المنظمه", "ذاكرتك المنظمة", "فاكر ايه في ذاكرتك المنظمه")) {
            val summary = runCatching { StructuredMemory.spokenSummary() }.getOrDefault("")
            return LocalReply(summary.ifBlank { "ذاكرتي المنظمة لسه فاضية يا صاحبي." }, mood = RobotMood.HAPPY)
        }
        Regex("""^(?:فاكر ايه عن|انت فاكر ايه عن|فاكر حاجه عن)\s+(.+?)[؟?]*$""").find(text)?.let { m ->
            val q = m.groupValues[1].trim()
            val hits = runCatching { StructuredMemory.search(q, 5) }.getOrDefault(emptyList())
            return LocalReply(
                if (hits.isEmpty()) "مش فاكر حاجة محفوظة عن «$q» يا صاحبي."
                else "فاكر عن «$q»: " + hits.joinToString("، و") { it.text } + ".",
                mood = RobotMood.HAPPY
            )
        }
        return null
    }
}
