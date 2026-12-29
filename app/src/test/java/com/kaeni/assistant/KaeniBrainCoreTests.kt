package com.kaeni.assistant

import com.kaeni.assistant.ai.BrainCore
import com.kaeni.assistant.ai.ConversationFlow
import com.kaeni.assistant.ai.MemoryCategory
import com.kaeni.assistant.ai.ReplyQuality
import com.kaeni.assistant.ai.TaskPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kaeni 0.14.0 «عقل وذاكرة» — pure-logic tests for BrainCore
 * (classification, sensitivity gate, retrieval, reply quality,
 * task planning + confirmation gate, conversation flow, voice
 * shortening). StructuredMemory needs an Android Context, so it is
 * exercised on-device, not here.
 */
class KaeniBrainCoreTests {

    // ---------------- Classification ----------------

    @Test
    fun classifyAppointment() {
        assertEquals(
            MemoryCategory.APPOINTMENT,
            BrainCore.classifyMemory("عندي موعد مع الدكتور بكره الساعة خمسة")
        )
        assertEquals(
            MemoryCategory.APPOINTMENT,
            BrainCore.classifyMemory("الاجتماع يوم الخميس الساعة 10")
        )
    }

    @Test
    fun classifyPreference() {
        assertEquals(
            MemoryCategory.PREFERENCE,
            BrainCore.classifyMemory("أنا بحب القهوة من غير سكر")
        )
    }

    @Test
    fun classifyPerson() {
        assertEquals(
            MemoryCategory.PERSON,
            BrainCore.classifyMemory("أخويا اسمه أحمد وبيشتغل مهندس")
        )
    }

    @Test
    fun classifyRoutine() {
        assertEquals(
            MemoryCategory.ROUTINE,
            BrainCore.classifyMemory("كل يوم بصحى بدري وأروح الجيم")
        )
    }

    @Test
    fun classifyTask() {
        assertEquals(
            MemoryCategory.TASK,
            BrainCore.classifyMemory("لازم أشتري لبن وطلبات البيت")
        )
    }

    @Test
    fun classifyDecision() {
        assertEquals(
            MemoryCategory.DECISION,
            BrainCore.classifyMemory("قررت أبطل سكر وأبدأ رياضة")
        )
    }

    @Test
    fun classifyFallsBackToFact() {
        assertEquals(
            MemoryCategory.FACT,
            BrainCore.classifyMemory("العربية لونها أحمر")
        )
        assertEquals(MemoryCategory.FACT, BrainCore.classifyMemory(""))
    }

    // ---------------- Sensitive gate ----------------

    @Test
    fun sensitiveSecretsAreRefused() {
        assertTrue(BrainCore.isSensitiveToRemember("كلمة السر بتاعة الإيميل هي كذا"))
        assertTrue(BrainCore.isSensitiveToRemember("الباسورد بتاعي 1234"))
        assertTrue(BrainCore.isSensitiveToRemember("رقم الفيزا بتاعتي عندك"))
        assertTrue(BrainCore.isSensitiveToRemember("حسابي البنكي في بنك مصر"))
        assertTrue(BrainCore.isSensitiveToRemember("رمز التحقق وصلني 445566"))
        assertTrue(BrainCore.isSensitiveToRemember("الـ CVV بتاع الكارت 123"))
        assertTrue(BrainCore.isSensitiveToRemember("رقم الكارت 4111 1111 1111 1111"))
    }

    @Test
    fun ordinaryFactsAreNotSensitive() {
        assertFalse(BrainCore.isSensitiveToRemember("أخويا اسمه أحمد"))
        assertFalse(BrainCore.isSensitiveToRemember("أنا بحب القهوة من غير سكر"))
        // 11-digit Egyptian mobile is not a card number.
        assertFalse(BrainCore.isSensitiveToRemember("رقم تليفون أحمد 01001234567"))
        assertFalse(BrainCore.isSensitiveToRemember(""))
    }

    // ---------------- Retrieval ----------------

    private val facts = listOf(
        "أخويا اسمه أحمد وبيشتغل مهندس",
        "أنا بحب القهوة من غير سكر",
        "عندي موعد مع الدكتور بكره",
        "القهوة بتاعتي من غير سكر خالص"
    )

    @Test
    fun retrievalRanksMostRelevantFirst() {
        val relevant = BrainCore.relevantMemories("أنا بحب القهوة إزاي؟", facts)
        assertEquals(2, relevant.size)
        assertEquals("أنا بحب القهوة من غير سكر", relevant[0])
        assertEquals("القهوة بتاعتي من غير سكر خالص", relevant[1])
    }

    @Test
    fun retrievalRespectsLimitAndDropsUnrelated() {
        assertEquals(1, BrainCore.relevantMemories("القهوة", facts, limit = 1).size)
        assertTrue(BrainCore.relevantMemories("الطقس عامل إيه", facts).isEmpty())
        assertTrue(BrainCore.relevantMemories("", facts).isEmpty())
        assertEquals(0, BrainCore.scoreMemory("الطقس عامل إيه", facts[1]))
        assertTrue(BrainCore.scoreMemory("موعد الدكتور", facts[2]) > 0)
    }

    // ---------------- Reply quality ----------------

    @Test
    fun replyQualityEmpty() {
        assertEquals(ReplyQuality.Verdict.EMPTY, ReplyQuality.assess(""))
        assertEquals(ReplyQuality.Verdict.EMPTY, ReplyQuality.assess("   "))
        assertEquals(ReplyQuality.Verdict.EMPTY, ReplyQuality.assess("؟؟؟"))
    }

    @Test
    fun replyQualityApologyOnly() {
        assertEquals(
            ReplyQuality.Verdict.APOLOGY_ONLY,
            ReplyQuality.assess("آسف، مش عارف")
        )
        assertEquals(
            ReplyQuality.Verdict.APOLOGY_ONLY,
            ReplyQuality.assess("معلش يا صاحبي")
        )
        assertEquals(
            ReplyQuality.Verdict.APOLOGY_ONLY,
            ReplyQuality.assess("عذراً، الخدمة غير متاحة حالياً")
        )
        assertEquals(
            ReplyQuality.Verdict.APOLOGY_ONLY,
            ReplyQuality.assess("معرفش")
        )
    }

    @Test
    fun replyQualityApologyWithContentIsOk() {
        assertEquals(
            ReplyQuality.Verdict.OK,
            ReplyQuality.assess("آسف، الاجتماع اتأجل لبكره الساعة خمسة")
        )
        assertEquals(
            ReplyQuality.Verdict.OK,
            ReplyQuality.assess("الجو حلو النهارده يا صاحبي")
        )
    }

    @Test
    fun replyQualityTooLongForVoice() {
        val longReply = "الجو حلو النهارده وهنخرج نتمشى على الكورنيش ونشرب قهوة. ".repeat(10)
        assertEquals(
            ReplyQuality.Verdict.TOO_LONG_FOR_VOICE,
            ReplyQuality.assess(longReply)
        )
    }

    @Test
    fun shouldSaveToContextGate() {
        assertFalse(ReplyQuality.shouldSaveToContext(""))
        assertFalse(ReplyQuality.shouldSaveToContext("آسف، مش عارف"))
        assertTrue(ReplyQuality.shouldSaveToContext("الاجتماع بكره الساعة خمسة"))
        val longReply = "الجو حلو النهارده وهنخرج نتمشى على الكورنيش ونشرب قهوة. ".repeat(10)
        assertTrue(ReplyQuality.shouldSaveToContext(longReply))
    }

    // ---------------- Task planner ----------------

    @Test
    fun planSplitsOnConnectorsInOrder() {
        val steps = TaskPlanner.plan("افتح النور وبعدين شغل التكييف وكمان اقفل الباب")
        assertEquals(3, steps.size)
        assertEquals("افتح النور", steps[0].text)
        assertEquals("شغل التكييف", steps[1].text)
        assertEquals("اقفل الباب", steps[2].text)
        assertTrue(steps.none { it.needsConfirmation })
        assertTrue(steps.all { it.kind == TaskPlanner.StepKind.GENERAL })
    }

    @Test
    fun planFlagsConsequentialSteps() {
        val steps = TaskPlanner.plan("ابعت رسالة لأحمد، وبعدين امسح الصور القديمة")
        assertEquals(2, steps.size)
        assertEquals(TaskPlanner.StepKind.SEND, steps[0].kind)
        assertTrue(steps[0].needsConfirmation)
        assertEquals(TaskPlanner.StepKind.DELETE, steps[1].kind)
        assertTrue(steps[1].needsConfirmation)

        val money = TaskPlanner.plan("حوّل لأحمد 500 جنيه ثم اتصل بيه")
        assertEquals(TaskPlanner.StepKind.TRANSFER, money[0].kind)
        assertEquals(TaskPlanner.StepKind.CALL, money[1].kind)

        val spend = TaskPlanner.plan("ادفع فاتورة الكهربا، واشتري لبن")
        assertEquals(TaskPlanner.StepKind.PAY, spend[0].kind)
        assertEquals(TaskPlanner.StepKind.BUY, spend[1].kind)
    }

    @Test
    fun planIgnoresPastTenseNarrationAndBlank() {
        val steps = TaskPlanner.plan("اشتريت لبن امبارح")
        assertEquals(1, steps.size)
        assertEquals(TaskPlanner.StepKind.GENERAL, steps[0].kind)
        assertFalse(steps[0].needsConfirmation)
        assertTrue(TaskPlanner.plan("").isEmpty())
        assertTrue(TaskPlanner.plan("   ").isEmpty())
    }

    @Test
    fun confirmationPromptNamesRiskyStepsOnly() {
        val steps = TaskPlanner.plan("افتح النور وبعدين ابعت رسالة لأحمد")
        val prompt = TaskPlanner.confirmationPrompt(steps)
        assertTrue(prompt.contains("ابعت رسالة لأحمد"))
        assertFalse(prompt.contains("افتح النور"))
        assertTrue(prompt.contains("أيوه"))

        val safe = TaskPlanner.plan("افتح النور وبعدين شغل التكييف")
        assertEquals("", TaskPlanner.confirmationPrompt(safe))
    }

    @Test
    fun confirmationAndRejectionReplies() {
        assertTrue(TaskPlanner.isConfirmationReply("أيوه"))
        assertTrue(TaskPlanner.isConfirmationReply("تمام نفذ"))
        assertTrue(TaskPlanner.isConfirmationReply("تمام"))
        assertTrue(TaskPlanner.isConfirmationReply("يلا نفذ"))
        assertFalse(TaskPlanner.isConfirmationReply("لأ"))
        assertFalse(TaskPlanner.isConfirmationReply("أيوه بس استنى"))

        assertTrue(TaskPlanner.isRejectionReply("لأ"))
        assertTrue(TaskPlanner.isRejectionReply("بلاش"))
        assertTrue(TaskPlanner.isRejectionReply("مش دلوقتي"))
        assertTrue(TaskPlanner.isRejectionReply("لا متبعتش"))
        assertFalse(TaskPlanner.isRejectionReply("لازم تنفذ"))
        assertFalse(TaskPlanner.isRejectionReply("تمام نفذ"))
    }

    // ---------------- Conversation flow ----------------

    @Test
    fun conversationFlowTransitions() {
        val flow = ConversationFlow
        assertEquals(
            ConversationFlow.TurnState.LISTENING,
            flow.next(ConversationFlow.TurnState.IDLE, ConversationFlow.TurnEvent.WAKE)
        )
        // No wake, no turn: speech while idle is ignored.
        assertEquals(
            ConversationFlow.TurnState.IDLE,
            flow.next(ConversationFlow.TurnState.IDLE, ConversationFlow.TurnEvent.USER_SPOKE)
        )
        // Barge-in while speaking, by tap or by voice.
        assertEquals(
            ConversationFlow.TurnState.LISTENING,
            flow.next(ConversationFlow.TurnState.SPEAKING, ConversationFlow.TurnEvent.TAP_INTERRUPT)
        )
        assertEquals(
            ConversationFlow.TurnState.LISTENING,
            flow.next(ConversationFlow.TurnState.SPEAKING, ConversationFlow.TurnEvent.USER_SPOKE)
        )
        // Finished speaking opens the follow-up window.
        assertEquals(
            ConversationFlow.TurnState.FOLLOW_UP,
            flow.next(ConversationFlow.TurnState.SPEAKING, ConversationFlow.TurnEvent.SPEECH_DONE)
        )
        assertEquals(
            ConversationFlow.TurnState.SPEAKING,
            flow.next(ConversationFlow.TurnState.FOLLOW_UP, ConversationFlow.TurnEvent.USER_SPOKE)
        )
        assertEquals(
            ConversationFlow.TurnState.IDLE,
            flow.next(ConversationFlow.TurnState.FOLLOW_UP, ConversationFlow.TurnEvent.SILENCE_TIMEOUT)
        )
        assertEquals(
            ConversationFlow.TurnState.IDLE,
            flow.next(ConversationFlow.TurnState.LISTENING, ConversationFlow.TurnEvent.SILENCE_TIMEOUT)
        )
    }

    @Test
    fun acceptsSpeechWithoutWakeOnlyWhenAwake() {
        assertFalse(
            ConversationFlow.acceptsSpeechWithoutWake(ConversationFlow.TurnState.IDLE)
        )
        assertTrue(
            ConversationFlow.acceptsSpeechWithoutWake(ConversationFlow.TurnState.FOLLOW_UP)
        )
        assertTrue(
            ConversationFlow.acceptsSpeechWithoutWake(ConversationFlow.TurnState.LISTENING)
        )
    }

    @Test
    fun shortenForVoiceKeepsShortTextAndStripsMarkdown() {
        assertEquals("تمام يا صاحبي", ConversationFlow.shortenForVoice("**تمام** يا صاحبي"))
        assertEquals("الجو حلو", ConversationFlow.shortenForVoice("الجو حلو"))
    }

    @Test
    fun shortenForVoiceCutsAtSentenceBoundary() {
        val first = "الجو حلو النهارده وهنخرج نتمشى على الكورنيش ونشرب قهوة هناك مع الصحاب كلهم."
        val longText = first + " " + "وبعدين هنروح السينما ونتفرج على فيلم جديد. ".repeat(10)
        val shortened = ConversationFlow.shortenForVoice(longText)
        assertTrue(shortened.length <= 220)
        assertTrue(shortened.endsWith("."))
        assertTrue(shortened.startsWith("الجو حلو"))
    }

    @Test
    fun shortenForVoiceCutsLongSentenceAtWordBoundary() {
        val longSentence = "كلمة ".repeat(80).trim()
        val shortened = ConversationFlow.shortenForVoice(longSentence)
        assertTrue(shortened.length <= 220)
        assertTrue(shortened.endsWith("…"))
    }
}
