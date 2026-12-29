package com.kaeni.assistant.ai

import com.kaeni.assistant.util.ArabicText

/**
 * Kaeni 0.14.0 «عقل وذاكرة» — pure, on-device, zero-cost brain logic.
 *
 * Everything in this file is deterministic keyword logic over
 * [ArabicText.normalize]d Egyptian Arabic: no network, no model, no
 * Android types, so it is fully unit-testable on the JVM. Callers
 * (service / brain client / StructuredMemory) wire these pieces in;
 * nothing here speaks, sends, or persists anything by itself.
 *
 * NOTE on spelling: every keyword below is written in NORMALIZED form
 * (ة→ه, ى→ي, أ/إ/آ→ا, ئ→ي, ؤ→و), because matching always runs on
 * normalized text. «كلمة السر» is therefore matched as «كلمه السر».
 */

/** What kind of thing a remembered fact is. Labels are for speech/UI. */
enum class MemoryCategory(val labelAr: String, val pluralAr: String) {
    PERSON("شخص", "أشخاص"),
    PREFERENCE("تفضيل", "تفضيلات"),
    ROUTINE("عادة", "عادات"),
    TASK("مهمة", "مهام"),
    DECISION("قرار", "قرارات"),
    APPOINTMENT("موعد", "مواعيد"),
    FACT("معلومة", "معلومات")
}

object BrainCore {

    // ------------------------------------------------------------------
    // Classification
    // ------------------------------------------------------------------

    /**
     * Keyword sets per category, normalized spelling. Multi-word
     * phrases weigh double (they are far less ambiguous than a lone
     * word). A single word also matches longer tokens it prefixes
     * («موعد» matches «موعدي») when it is at least 4 chars, so short
     * stems cannot fire inside unrelated words.
     */
    private val CATEGORY_KEYWORDS: Map<MemoryCategory, List<String>> = mapOf(
        MemoryCategory.APPOINTMENT to listOf(
            "موعد", "معاد", "ميعاد", "اجتماع", "مقابله", "حجز", "حجزت",
            "عيد ميلاد", "فرحها", "فرحه", "فرحي", "فرحنا", "خطوبه",
            "عند الدكتور", "رايح للدكتور", "كشف", "تحاليل", "عمليه",
            "يوم السبت", "يوم الحد", "يوم الاحد", "يوم الاتنين",
            "يوم التلات", "يوم الاربع", "يوم الخميس", "يوم الجمعه",
            "بكره", "الاسبوع الجاي", "الشهر الجاي"
        ),
        MemoryCategory.DECISION to listOf(
            "قررت", "قراري", "اخترت", "وافقت", "رفضت", "اتفقنا",
            "حسمت", "نويت", "هبطل", "هبدا", "خلاص هعمل", "قررنا"
        ),
        MemoryCategory.TASK to listOf(
            "لازم", "محتاج", "فكرني", "مهمه", "اشتري", "اجيب",
            "اخلص", "ابعت", "اكلم", "ورايا", "مشوار", "ناقصني",
            "طلبات البيت", "عليا ديون", "عليا فلوس"
        ),
        MemoryCategory.ROUTINE to listOf(
            "كل يوم", "كل اسبوع", "كل صبح", "كل ليله", "كل جمعه",
            "دايما", "عادتي", "متعود", "بصحي", "بنام بدري",
            "بروح الشغل", "برجع من الشغل", "بتمرن", "روتيني", "الجيم"
        ),
        MemoryCategory.PREFERENCE to listOf(
            "بحب", "بيحب", "بتحب", "مبحبش", "مش بحب", "بفضل", "افضل",
            "يعجبني", "مبيعجبنيش", "مزاجي", "قهوتي", "من غير سكر",
            "بسكر زياده", "المفضل", "المفضله", "مش طايق", "بعشق"
        ),
        MemoryCategory.PERSON to listOf(
            "اخويا", "اختي", "امي", "ابويا", "مراتي", "خطيبتي", "خطيبي",
            "جوزي", "صاحبي", "صاحبتي", "صديقي", "صديقتي", "ابني",
            "بنتي", "اولادي", "جاري", "جارتي", "مديري", "زميلي",
            "اسمه", "اسمها", "ساكن", "ساكنه", "بيشتغل", "بتشتغل",
            "عيلتي", "اهلي", "حماتي", "خالي", "عمي", "عمتي", "خالتي",
            "جدي", "جدتي", "ابن عمي", "بنت عمي"
        )
    )

    /** Tie-break order when two categories score the same. */
    private val CATEGORY_PRIORITY: List<MemoryCategory> = listOf(
        MemoryCategory.APPOINTMENT,
        MemoryCategory.DECISION,
        MemoryCategory.TASK,
        MemoryCategory.ROUTINE,
        MemoryCategory.PREFERENCE,
        MemoryCategory.PERSON,
        MemoryCategory.FACT
    )

    private fun keywordScore(normalized: String, tokens: List<String>, keywords: List<String>): Int {
        // Compare on «ال»-stripped cores so «الاجتماع» hits «اجتماع»
        // and «الجيم» still hits «الجيم».
        val cores = tokens.map { coreToken(it) }
        var score = 0
        for (keyword in keywords) {
            val hit = if (keyword.contains(' ')) {
                ArabicText.hasPhrase(normalized, keyword)
            } else {
                val keywordCore = coreToken(keyword)
                cores.any { token ->
                    token == keywordCore ||
                        (keywordCore.length >= 4 && token.startsWith(keywordCore))
                }
            }
            if (hit) score += if (keyword.contains(' ')) 2 else 1
        }
        return score
    }

    /**
     * Classify a fact the user asked Kaeni to remember into a
     * [MemoryCategory] by Egyptian keyword scoring. Falls back to
     * [MemoryCategory.FACT] when nothing matches.
     *
     * «عندي موعد مع الدكتور بكره» → APPOINTMENT,
     * «أنا بحب القهوة من غير سكر» → PREFERENCE,
     * «أخويا اسمه أحمد» → PERSON.
     */
    fun classifyMemory(text: String): MemoryCategory {
        val normalized = ArabicText.normalize(text)
        if (normalized.isBlank()) return MemoryCategory.FACT
        val tokens = normalized.split(' ').filter { it.isNotBlank() }

        var best = MemoryCategory.FACT
        var bestScore = 0
        // Iterate in priority order and only replace on a STRICTLY
        // higher score, so ties keep the higher-priority category.
        for (category in CATEGORY_PRIORITY) {
            val keywords = CATEGORY_KEYWORDS[category] ?: continue
            var score = keywordScore(normalized, tokens, keywords)
            if (category == MemoryCategory.APPOINTMENT) {
                // «الساعه 5» / «12/5» are strong appointment signals.
                if (Regex("""الساعه \d""").containsMatchIn(normalized)) score += 2
                if (Regex("""\d{1,2}/\d{1,2}""").containsMatchIn(normalized)) score += 2
            }
            if (score > bestScore) {
                bestScore = score
                best = category
            }
        }
        return best
    }

    // ------------------------------------------------------------------
    // Sensitive-data gate
    // ------------------------------------------------------------------

    /**
     * Phrases that must NEVER be stored in memory: passwords, card /
     * bank details, verification codes. Normalized spelling.
     */
    private val SENSITIVE_PHRASES: List<String> = listOf(
        "كلمه سر", "كلمه السر", "كلمه مرور", "كلمه المرور",
        "باسورد", "password", "passcode",
        "رقم بطاقه", "بطاقه ايتمان", "بطاقه بنكيه", "فيزا", "visa",
        "ماستركارد", "mastercard",
        "حساب بنكي", "الحساب البنكي", "حسابي البنكي", "رقم الحساب",
        "رقم حسابي", "رقم البطاقه", "ايبان", "iban",
        "cvv", "cvc",
        "رمز تحقق", "رمز التحقق", "كود تحقق", "كود التحقق", "otp",
        "الرقم السري", "الرمز السري", "بن كود", "pin code"
    )

    /**
     * True when [text] looks like a credential / payment secret and
     * must be refused by memory. Covers the named phrases above, a
     * bare 13+ digit run (card number, spaces/dashes allowed), and
     * an IBAN-shaped token. A normal 11-digit Egyptian mobile number
     * is NOT flagged.
     */
    fun isSensitiveToRemember(text: String): Boolean {
        val normalized = ArabicText.normalize(text)
        if (normalized.isBlank()) return false
        // Multi-word phrases match on boundaries; single words match
        // on «ال»-stripped cores so «الباسورد» / «الفيزا» are caught.
        val cores = normalized.split(' ')
            .filter { it.isNotBlank() }
            .map { coreToken(it) }
        val phraseHit = SENSITIVE_PHRASES.any { phrase ->
            if (phrase.contains(' ')) {
                ArabicText.hasPhrase(normalized, phrase)
            } else {
                cores.any { it == coreToken(phrase) }
            }
        }
        if (phraseHit) return true
        // Card-like digit run: 13+ digits, optionally grouped.
        if (Regex("""\d(?:[ -]?\d){12,}""").containsMatchIn(normalized)) return true
        // IBAN: 2 letters + 2 digits + 11..30 alphanumerics.
        val compact = normalized.replace(" ", "")
        if (Regex("""[a-z]{2}\d{2}[a-z0-9]{11,30}""").containsMatchIn(compact)) return true
        return false
    }

    // ------------------------------------------------------------------
    // Retrieval
    // ------------------------------------------------------------------

    /** Question/function words that carry no retrieval signal. */
    private val STOPWORDS: Set<String> = setOf(
        "في", "من", "الي", "علي", "انا", "انت", "هو", "هي", "احنا",
        "ده", "دي", "دول", "ايه", "امتي", "فين", "مين", "ليه", "ازاي",
        "كام", "عايز", "عاوز", "افتكر", "فاكر", "فاكره", "اللي", "ما",
        "مش", "لا", "و", "يا", "هل", "عندي", "عندك", "بتاعي", "بتاعتي",
        "كان", "كانت", "عن", "مع", "لو", "بس", "كده", "قولي", "عرفني"
    )

    /** Token core for matching: strip a leading «ال» («الاجتماع»→«اجتماع»). */
    private fun coreToken(token: String): String =
        if (token.length > 4 && token.startsWith("ال")) token.removePrefix("ال") else token

    private fun contentTokens(normalized: String): List<String> =
        normalized.split(' ')
            .filter { it.isNotBlank() }
            .map { coreToken(it) }
            .filter { it !in STOPWORDS }

    /**
     * Relevance of one remembered [fact] to a [query]: +2 per distinct
     * query word matched exactly (after normalization and «ال»
     * stripping), +1 per prefix match («قهوه» ~ «قهوتي»), +3 when the
     * whole normalized query appears inside the fact. 0 = unrelated.
     */
    fun scoreMemory(query: String, fact: String): Int {
        val normalizedQuery = ArabicText.normalize(query)
        val normalizedFact = ArabicText.normalize(fact)
        if (normalizedQuery.isBlank() || normalizedFact.isBlank()) return 0

        val queryTokens = contentTokens(normalizedQuery).distinct()
        if (queryTokens.isEmpty()) return 0
        val factTokens = contentTokens(normalizedFact)

        var score = 0
        for (queryToken in queryTokens) {
            when {
                factTokens.any { it == queryToken } -> score += 2
                queryToken.length >= 3 && factTokens.any { factToken ->
                    factToken.length >= 3 &&
                        (factToken.startsWith(queryToken) || queryToken.startsWith(factToken))
                } -> score += 1
            }
        }
        if (normalizedQuery.length >= 4 && normalizedFact.contains(normalizedQuery)) {
            score += 3
        }
        return score
    }

    /**
     * The [limit] facts most relevant to [query], best first; ties go
     * to the LATER fact in [facts] (callers keep facts chronological,
     * so later = more recent). Unrelated facts (score 0) are dropped.
     */
    fun relevantMemories(query: String, facts: List<String>, limit: Int = 5): List<String> {
        if (limit <= 0 || facts.isEmpty()) return emptyList()
        return facts.withIndex()
            .map { (index, fact) -> Triple(fact, scoreMemory(query, fact), index) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }
                .thenByDescending { it.third })
            .take(limit)
            .map { it.first }
    }
}

/**
 * Quality gate for brain replies before speaking / saving them into
 * conversation context. An apology with nothing useful after it
 * («آسف، مش عارف») must not be spoken as if it were an answer, and
 * must not pollute the context the next turn is built from.
 */
object ReplyQuality {

    enum class Verdict { EMPTY, APOLOGY_ONLY, TOO_LONG_FOR_VOICE, OK }

    /** Default ceiling for a reply that will be read aloud as-is. */
    const val DEFAULT_MAX_VOICE_CHARS = 350

    /** Normalized apology openers. */
    private val APOLOGY_OPENERS: List<String> = listOf(
        "انا اسف", "اسف جدا", "اسف", "معلش", "عذرا", "اعتذر",
        "سامحني", "حقك عليا", "للاسف"
    )

    /** Whole-reply refusals that carry no information either. */
    private val REFUSAL_OPENERS: List<String> = listOf(
        "معرفش", "مش عارف", "مش قادر", "مش فاهم", "مش متاكد"
    )

    /** Tokens that add no content after an apology/refusal opener. */
    private val FILLER_TOKENS: Set<String> = setOf(
        "يا", "صاحبي", "جدا", "اوي", "قوي", "والله", "بجد", "مش",
        "قادر", "عارف", "معرفش", "اساعدك", "اساعد", "حاول", "تاني",
        "بعدين", "دلوقتي", "حاليا", "للاسف", "فاهم", "متاكد", "خالص"
    )

    private fun startsWithPhrase(normalized: String, phrase: String): Boolean =
        normalized == phrase || normalized.startsWith("$phrase ")

    /**
     * Assess [reply]. Priority: EMPTY (blank / punctuation only) >
     * APOLOGY_ONLY (starts with آسف/معلش/عذراً… or is a bare refusal,
     * with at most 3 content words after the opener) >
     * TOO_LONG_FOR_VOICE (over [maxVoiceChars]) > OK.
     *
     * «آسف، الاجتماع اتأجل لبكره الساعة خمسة» is OK: the apology is
     * followed by real content.
     */
    fun assess(reply: String, maxVoiceChars: Int = DEFAULT_MAX_VOICE_CHARS): Verdict {
        val trimmed = reply.trim()
        if (trimmed.isBlank()) return Verdict.EMPTY
        val normalized = ArabicText.normalize(trimmed)
        if (normalized.isBlank()) return Verdict.EMPTY

        val opener = (APOLOGY_OPENERS + REFUSAL_OPENERS)
            .firstOrNull { startsWithPhrase(normalized, it) }
        if (opener != null) {
            val remainder = normalized.removePrefix(opener).trim()
            val contentTokens = remainder.split(' ')
                .filter { it.isNotBlank() && it !in FILLER_TOKENS }
            if (contentTokens.size <= 3) return Verdict.APOLOGY_ONLY
        }

        if (trimmed.length > maxVoiceChars) return Verdict.TOO_LONG_FOR_VOICE
        return Verdict.OK
    }

    /**
     * Whether [reply] is worth keeping in conversation context.
     * EMPTY and APOLOGY_ONLY never are; a TOO_LONG_FOR_VOICE reply
     * still carries content, so it is kept (callers shorten it for
     * speech with [ConversationFlow.shortenForVoice]).
     */
    fun shouldSaveToContext(reply: String): Boolean = when (assess(reply)) {
        Verdict.EMPTY, Verdict.APOLOGY_ONLY -> false
        Verdict.TOO_LONG_FOR_VOICE, Verdict.OK -> true
    }
}

/**
 * Splits a multi-step spoken order into ordered steps and flags the
 * consequential ones (send / delete / pay / buy / transfer / call)
 * that need the user's explicit confirmation before executing.
 * Pure logic: it plans and asks, it never executes.
 */
object TaskPlanner {

    enum class StepKind { SEND, DELETE, PAY, BUY, TRANSFER, CALL, GENERAL }

    data class PlanStep(
        val text: String,
        val needsConfirmation: Boolean,
        val kind: StepKind
    )

    /** Hard cap so a rambling utterance cannot become an endless plan. */
    const val MAX_STEPS = 8

    /**
     * Imperative verb patterns per consequential kind, matched
     * against normalized tokens. Suffixes are pronoun endings
     * («ابعتلي»، «امسحها»); past-tense narration («اشتريت») and
     * look-alikes («حوالي»، «حولين») deliberately do NOT match.
     */
    private val KIND_PATTERNS: List<Pair<StepKind, Regex>> = listOf(
        StepKind.SEND to Regex("""^(?:ابعت|ابعث|هبعت)(?:لي|لها|له|لهم|ها|ه|هم|ي)?$"""),
        StepKind.DELETE to Regex("""^(?:امسح|احذف|همسح|هحذف)(?:لي|لها|له|لهم|ها|ه|هم|ي)?$"""),
        StepKind.PAY to Regex("""^(?:ادفع|هدفع)(?:لي|لها|له|لهم|ها|ه|هم|ي)?$"""),
        StepKind.BUY to Regex("""^(?:اشتري|هشتري)(?:لي|لها|له|لهم|ها|ه|هم)?$"""),
        StepKind.TRANSFER to Regex("""^(?:حول|هحول)(?:لي|لها|له|لهم|ها|ه|هم|ي)?$"""),
        StepKind.CALL to Regex("""^(?:اتصل|هتصل)(?:ي|وا)?$""")
    )

    /** Step separators: connectors and punctuation, on the RAW text
     *  so step text keeps the user's original spelling. */
    private val SEPARATOR = Regex(
        """^\s*(?:وبعدين|بعدين|ثم|وبعد كده|بعد كده|وكمان)\s+""" +
            """|\s*(?:،|,|؛|;|\.|\?|؟|!|\n)\s*(?:(?:وبعدين|بعدين|ثم|وبعد كده|بعد كده|وكمان)\s+)?""" +
            """|\s+(?:وبعدين|بعدين|ثم|وبعد كده|بعد كده|وكمان)\s+"""
    )

    private fun kindOf(stepText: String): StepKind {
        val tokens = ArabicText.normalize(stepText)
            .split(' ')
            .filter { it.isNotBlank() }
        for (token in tokens) {
            // «وابعت» after a comma: also try without the glued «و».
            val candidates = listOf(token, token.removePrefix("و"))
            for ((kind, pattern) in KIND_PATTERNS) {
                if (candidates.any { pattern.matches(it) }) return kind
            }
        }
        return StepKind.GENERAL
    }

    /**
     * Split [utterance] into ordered steps on «وبعدين / بعدين / ثم /
     * وبعد كده / وكمان» and punctuation. A single plain order yields
     * a one-step plan; blank input yields an empty plan.
     */
    fun plan(utterance: String): List<PlanStep> {
        if (utterance.isBlank()) return emptyList()
        return utterance.split(SEPARATOR)
            .map { it.trim().trim('،', ',', '؛', ';', '.', '؟', '?', '!') }
            .filter { it.isNotBlank() }
            .take(MAX_STEPS)
            .map { stepText ->
                val kind = kindOf(stepText)
                PlanStep(
                    text = stepText,
                    needsConfirmation = kind != StepKind.GENERAL,
                    kind = kind
                )
            }
    }

    /**
     * Egyptian confirmation question naming only the consequential
     * steps, or "" when nothing in [steps] needs confirmation
     * (callers execute directly in that case).
     */
    fun confirmationPrompt(steps: List<PlanStep>): String {
        val risky = steps.filter { it.needsConfirmation }
        if (risky.isEmpty()) return ""
        val listing = risky.joinToString("، و") { it.text.trimEnd('.', '،') }
        return "محتاج تأكيدك قبل ما أنفذ: $listing. أنفذ؟ قول أيوه أو بلاش."
    }

    private val CONFIRM_PHRASES: List<String> = listOf(
        "تمام نفذ", "يلا نفذ", "ماشي نفذ", "نفذ", "ايوه", "ايوا",
        "اوكي", "ok", "yes", "موافق", "اكيد", "اعمل كده", "خلاص اعمل"
    )

    private val REJECT_PHRASES: List<String> = listOf(
        "بلاش", "متنفذش", "متعملش", "مش موافق", "مش دلوقتي",
        "وقف", "استني", "الغي"
    )

    private fun startsWithPhrase(normalized: String, phrase: String): Boolean =
        normalized == phrase || normalized.startsWith("$phrase ")

    /**
     * True when [text] rejects / postpones the pending plan
     * («لأ»، «بلاش»، «استنى»، «مش دلوقتي»…). Checked on tokens so
     * «لازم تنفذ» is not mistaken for «لأ».
     */
    fun isRejectionReply(text: String): Boolean {
        val normalized = ArabicText.normalize(text)
        if (normalized.isBlank()) return false
        val firstToken = normalized.substringBefore(' ')
        if (firstToken == "لا" || firstToken == "لاه") return true
        // Anywhere in the reply: «أيوه بس استنى» is a postponement.
        if (REJECT_PHRASES.any { ArabicText.hasPhrase(normalized, it) }) return true
        // Negated consequential verb anywhere: «لا متبعتش»، «متمسحش».
        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        return tokens.any { token ->
            (token.startsWith("مت") || token.startsWith("ما")) &&
                token.endsWith("ش") && token.length >= 6
        }
    }

    /**
     * True when [text] confirms the pending plan («أيوه»، «تمام
     * نفذ»، «يلا»…). A rejection anywhere wins: «أيوه بس استنى»
     * is NOT a confirmation.
     */
    fun isConfirmationReply(text: String): Boolean {
        val normalized = ArabicText.normalize(text)
        if (normalized.isBlank()) return false
        if (isRejectionReply(text)) return false
        if (normalized == "تمام" || normalized == "ماشي" || normalized == "اه") return true
        if (startsWithPhrase(normalized, "يلا")) return true
        return CONFIRM_PHRASES.any { startsWithPhrase(normalized, it) }
    }
}

/**
 * Pure conversation turn-taking: follow-up window after Kaeni
 * finishes speaking, and barge-in interruption while it speaks.
 * The service owns timers/microphone; this only decides states.
 */
object ConversationFlow {

    enum class TurnState {
        /** Asleep; only a wake word (or tap) opens the ears. */
        IDLE,

        /** Awake and waiting for the user to speak. */
        LISTENING,

        /** Kaeni is speaking (reply generation folded into this). */
        SPEAKING,

        /** Just finished speaking; follow-up accepted without wake. */
        FOLLOW_UP
    }

    enum class TurnEvent {
        WAKE,
        TAP_INTERRUPT,
        SPEECH_DONE,
        SILENCE_TIMEOUT,
        USER_SPOKE
    }

    /**
     * Next state for ([state], [event]). Highlights: speaking can be
     * interrupted by tap, wake word, or the user talking over Kaeni
     * (all → LISTENING); after SPEECH_DONE the follow-up window
     * opens, and silence there (or while listening) goes back to
     * IDLE; speech heard while IDLE is ignored (no wake, no turn).
     */
    fun next(state: TurnState, event: TurnEvent): TurnState = when (state) {
        TurnState.IDLE -> when (event) {
            TurnEvent.WAKE, TurnEvent.TAP_INTERRUPT -> TurnState.LISTENING
            TurnEvent.SPEECH_DONE, TurnEvent.SILENCE_TIMEOUT,
            TurnEvent.USER_SPOKE -> TurnState.IDLE
        }
        TurnState.LISTENING -> when (event) {
            TurnEvent.USER_SPOKE -> TurnState.SPEAKING
            TurnEvent.WAKE -> TurnState.LISTENING
            TurnEvent.TAP_INTERRUPT, TurnEvent.SILENCE_TIMEOUT -> TurnState.IDLE
            TurnEvent.SPEECH_DONE -> TurnState.LISTENING
        }
        TurnState.SPEAKING -> when (event) {
            TurnEvent.SPEECH_DONE -> TurnState.FOLLOW_UP
            TurnEvent.TAP_INTERRUPT, TurnEvent.WAKE,
            TurnEvent.USER_SPOKE -> TurnState.LISTENING
            TurnEvent.SILENCE_TIMEOUT -> TurnState.SPEAKING
        }
        TurnState.FOLLOW_UP -> when (event) {
            TurnEvent.USER_SPOKE -> TurnState.SPEAKING
            TurnEvent.WAKE, TurnEvent.TAP_INTERRUPT -> TurnState.LISTENING
            TurnEvent.SILENCE_TIMEOUT -> TurnState.IDLE
            TurnEvent.SPEECH_DONE -> TurnState.FOLLOW_UP
        }
    }

    /** True when user speech is accepted without a wake word. */
    fun acceptsSpeechWithoutWake(state: TurnState): Boolean =
        state != TurnState.IDLE

    /**
     * Shorten [text] for reading aloud: light markdown cleanup, then
     * cut at the last sentence boundary within [maxChars]; if the
     * first sentence alone is longer, cut at a word boundary and
     * mark the cut with «…». Result never exceeds [maxChars].
     */
    fun shortenForVoice(text: String, maxChars: Int = 220): String {
        val cleaned = text
            .replace("**", "")
            .replace("`", "")
            .replace(Regex("""(?m)^#+\s*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.length <= maxChars) return cleaned
        if (maxChars <= 1) return cleaned.take(maxChars)

        val window = cleaned.take(maxChars)
        // Last sentence end inside the window (keep the punctuation).
        val sentenceEnd = window.lastIndexOfAny(charArrayOf('.', '؟', '!', '…'))
        if (sentenceEnd >= maxChars / 3) {
            return window.substring(0, sentenceEnd + 1).trim()
        }
        val wordEnd = window.lastIndexOf(' ')
        val cut = if (wordEnd > 0) window.substring(0, wordEnd) else window
        return cut.trimEnd('،', ',', '؛', ';', ' ') + "…"
    }
}
