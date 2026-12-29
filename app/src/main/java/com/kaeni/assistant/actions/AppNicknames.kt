package com.kaeni.assistant.actions

import com.kaeni.assistant.util.ArabicText

/**
 * Pure logic for phone control (Kaeni 0.14.0): Egyptian app
 * nicknames («افتح الواتس») and the confirmation gate for
 * dangerous actions. No Android dependencies — unit-testable.
 *
 * Safety model: [isDangerousLabel] is the single source of truth
 * for labels that must never be clicked without the user
 * confirming that exact action first (send / delete / pay / buy /
 * confirm-payment …). KaeniAccessibilityService.clickByText
 * refuses such labels unless the caller passes
 * `allowDangerous = true`, which a caller may only do after that
 * confirmation. [requiresConfirmation] is the broader check for a
 * whole spoken action («ابعت رسالة…», «اتصل بـ…», «اطلب…»).
 */
object AppNicknames {

    /**
     * Maps an Egyptian nickname to either a well-known package name
     * (contains a '.') or a label search query for the launcher.
     * Returns null for unknown names — the caller should then fall
     * back to searching installed-app labels with the raw name.
     *
     * Accepts the bare nickname («الواتس») and common spoken forms
     * («افتح الواتس», «شغّل يوتيوب»). Matching is ArabicText-
     * normalized, so hamza/ta-marbuta variants all hit.
     */
    fun nicknameToPackageQuery(name: String): String? {
        var normalized = ArabicText.normalize(name)
        if (normalized.isBlank()) return null
        // Strip a leading open/launch verb: «افتح الواتس», «شغلي الكاميرا».
        for (verb in OPEN_VERBS) {
            if (normalized == verb) return null
            if (normalized.startsWith("$verb ")) {
                normalized = normalized.removePrefix("$verb ").trim()
                break
            }
        }
        NICKNAMES[normalized]?.let { return it }
        // «واتس» vs «الواتس»: try without the definite article too.
        if (normalized.startsWith("ال") && normalized.length > 3) {
            NICKNAMES[normalized.removePrefix("ال")]?.let { return it }
        }
        return null
    }

    /**
     * True when a button/element label is consequential enough
     * that clicking it needs explicit user confirmation first:
     * sending, deleting, paying, buying, confirming a payment,
     * transferring/withdrawing money, subscribing, cancelling a
     * subscription/booking. Word-level matching (after ArabicText
     * normalization) so «حول التطبيق» (About) is not flagged while
     * «تحويل» / «حول فلوس» are.
     */
    fun isDangerousLabel(text: String): Boolean {
        val normalized = ArabicText.normalize(text)
        if (normalized.isBlank()) return false
        if (DANGEROUS_PHRASES.any { normalized.contains(it) }) return true
        val words = normalized.split(' ').filter { it.isNotBlank() }
        return words.any { word ->
            word in DANGEROUS_WORDS ||
                word.removePrefix("ال") in DANGEROUS_WORDS
        }
    }

    /**
     * True when a whole spoken action must be confirmed with the
     * user before executing: anything [isDangerousLabel] flags,
     * plus calling someone, ordering/booking (money), and
     * cancelling a booking/subscription.
     */
    fun requiresConfirmation(actionText: String): Boolean {
        if (isDangerousLabel(actionText)) return true
        val normalized = ArabicText.normalize(actionText)
        if (normalized.isBlank()) return false
        if (CONFIRM_PHRASES.any { normalized.contains(it) }) return true
        val words = normalized.split(' ').filter { it.isNotBlank() }
        return words.any { word ->
            word in CONFIRM_WORDS || word.removePrefix("ال") in CONFIRM_WORDS
        }
    }

    // Keys are written naturally and normalized once at init, so
    // they always match ArabicText.normalize() output exactly
    // (ة→ه, إ→ا, ئ→ي …) without hand-writing normalized spellings.
    private val OPEN_VERBS: Set<String> =
        setOf("افتح", "افتحي", "افتحلي", "شغل", "شغلي", "شغللي", "open", "launch")
            .mapTo(mutableSetOf()) { ArabicText.normalize(it) }

    private val NICKNAMES: Map<String, String> = mapOf(
        // Messaging / social
        "ديدي" to "com.sdu.didi.psnger", "didi" to "com.sdu.didi.psnger", "واتس" to "com.whatsapp",
        "الواتس" to "com.whatsapp",
        "واتساب" to "com.whatsapp",
        "whatsapp" to "com.whatsapp",
        "تيليجرام" to "org.telegram.messenger",
        "تليجرام" to "org.telegram.messenger",
        "telegram" to "org.telegram.messenger",
        "فيس" to "com.facebook.katana",
        "فيسبوك" to "com.facebook.katana",
        "facebook" to "com.facebook.katana",
        "انستا" to "com.instagram.android",
        "انستجرام" to "com.instagram.android",
        "انستغرام" to "com.instagram.android",
        "instagram" to "com.instagram.android",
        "تويتر" to "com.twitter.android",
        "إكس" to "com.twitter.android",
        "twitter" to "com.twitter.android",
        // Video / mail / browser / maps
        "يوتيوب" to "com.google.android.youtube",
        "youtube" to "com.google.android.youtube",
        "جيميل" to "com.google.android.gm",
        "الإيميل" to "com.google.android.gm",
        "الايميل" to "com.google.android.gm",
        "gmail" to "com.google.android.gm",
        "المتصفح" to "com.android.chrome",
        "كروم" to "com.android.chrome",
        "chrome" to "com.android.chrome",
        "خرائط" to "com.google.android.apps.maps",
        "الخرائط" to "com.google.android.apps.maps",
        "خرايط" to "com.google.android.apps.maps",
        "المابس" to "com.google.android.apps.maps",
        "maps" to "com.google.android.apps.maps",
        // Rides / delivery / shopping — package names vary by
        // region/version, so these return a launcher search query.
        "أوبر" to "com.ubercab",
        "اوبر" to "com.ubercab",
        "uber" to "com.ubercab",
        "كريم" to "careem",
        "طلبات" to "talabat",
        "أمازون" to "amazon",
        "امازون" to "amazon",
        "نون" to "noon",
        "جوميا" to "jumia",
        // Device apps — OEM package names differ (Xiaomi etc.),
        // so search by label instead of guessing a package.
        "الكاميرا" to "camera",
        "كاميرا" to "camera",
        "المعرض" to "gallery",
        "الصور" to "gallery",
        "الإعدادات" to "settings",
        "الاعدادات" to "settings",
        "الساعة" to "clock",
        "المنبه" to "clock",
        "المكنسة" to "roborock",
        "مكنسة" to "roborock",
        "روبوروك" to "roborock",
    ).mapKeys { (key, _) -> ArabicText.normalize(key) }

    // Normalized at init for the same reason as NICKNAMES.
    private val DANGEROUS_WORDS: Set<String> = setOf(
        // Send / delete
        "إرسال", "ارسال", "ابعت", "ابعث", "حذف", "احذف", "امسح", "مسح",
        "send", "delete", "remove",
        // Money
        "دفع", "ادفع", "الدفع", "شراء", "اشتري", "اشترى", "تحويل", "سحب",
        "اسحب", "إيداع", "اشترك", "الاشتراك",
        "pay", "buy", "purchase", "checkout", "transfer", "withdraw",
        "subscribe",
        // Confirm (payment/booking dialogs) — gated, not banned:
        // caller confirms with the user, then allowDangerous=true.
        "تأكيد", "اكد", "confirm",
    ).mapTo(mutableSetOf()) { ArabicText.normalize(it) }

    private val DANGEROUS_PHRASES: List<String> = listOf(
        "تأكيد الدفع", "تأكيد الشراء", "تأكيد الطلب", "تأكيد الحجز",
        "حول فلوس", "إلغاء الاشتراك", "الغي الاشتراك",
        "confirm payment", "place order", "pay now",
    ).map { ArabicText.normalize(it) }

    private val CONFIRM_WORDS: Set<String> = setOf(
        // Calling / ordering / booking: consequential even though
        // no single button label says so.
        "اتصل", "كلم", "اطلب", "احجز", "call",
    ).mapTo(mutableSetOf()) { ArabicText.normalize(it) }

    private val CONFIRM_PHRASES: List<String> = listOf(
        "إلغاء الحجز", "الغي الحجز", "إلغاء الطلب", "الغي الطلب",
    ).map { ArabicText.normalize(it) }
}
