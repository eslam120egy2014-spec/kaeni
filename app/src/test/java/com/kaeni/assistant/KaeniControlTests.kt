package com.kaeni.assistant

import com.kaeni.assistant.actions.AppNicknames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kaeni 0.14.0 phone-control slice: Egyptian app nicknames and
 * the dangerous-action confirmation gate (pure logic only; the
 * accessibility service itself needs a device).
 */
class KaeniControlTests {

    // ---- nicknameToPackageQuery ----

    @Test
    fun nicknamesResolveToKnownPackages() {
        assertEquals("com.whatsapp", AppNicknames.nicknameToPackageQuery("واتس"))
        assertEquals("com.whatsapp", AppNicknames.nicknameToPackageQuery("الواتس"))
        assertEquals("com.whatsapp", AppNicknames.nicknameToPackageQuery("واتساب"))
        assertEquals(
            "com.google.android.youtube",
            AppNicknames.nicknameToPackageQuery("يوتيوب"),
        )
        assertEquals("com.facebook.katana", AppNicknames.nicknameToPackageQuery("فيس"))
        assertEquals(
            "com.facebook.katana",
            AppNicknames.nicknameToPackageQuery("فيسبوك"),
        )
        assertEquals(
            "com.instagram.android",
            AppNicknames.nicknameToPackageQuery("انستا"),
        )
        assertEquals(
            "com.google.android.apps.maps",
            AppNicknames.nicknameToPackageQuery("خرائط"),
        )
        assertEquals(
            "com.google.android.apps.maps",
            AppNicknames.nicknameToPackageQuery("المابس"),
        )
        assertEquals("com.ubercab", AppNicknames.nicknameToPackageQuery("أوبر"))
        assertEquals(
            "org.telegram.messenger",
            AppNicknames.nicknameToPackageQuery("تيليجرام"),
        )
        assertEquals("com.twitter.android", AppNicknames.nicknameToPackageQuery("تويتر"))
        assertEquals("com.twitter.android", AppNicknames.nicknameToPackageQuery("إكس"))
        assertEquals("com.google.android.gm", AppNicknames.nicknameToPackageQuery("جيميل"))
        assertEquals(
            "com.google.android.gm",
            AppNicknames.nicknameToPackageQuery("الإيميل"),
        )
        assertEquals("com.android.chrome", AppNicknames.nicknameToPackageQuery("المتصفح"))
        assertEquals("com.android.chrome", AppNicknames.nicknameToPackageQuery("كروم"))
    }

    @Test
    fun nicknamesResolveToSearchQueriesWhenPackageVaries() {
        assertEquals("careem", AppNicknames.nicknameToPackageQuery("كريم"))
        assertEquals("talabat", AppNicknames.nicknameToPackageQuery("طلبات"))
        assertEquals("amazon", AppNicknames.nicknameToPackageQuery("أمازون"))
        assertEquals("noon", AppNicknames.nicknameToPackageQuery("نون"))
        assertEquals("jumia", AppNicknames.nicknameToPackageQuery("جوميا"))
        assertEquals("camera", AppNicknames.nicknameToPackageQuery("الكاميرا"))
        assertEquals("gallery", AppNicknames.nicknameToPackageQuery("المعرض"))
        assertEquals("gallery", AppNicknames.nicknameToPackageQuery("الصور"))
        assertEquals("settings", AppNicknames.nicknameToPackageQuery("الإعدادات"))
        assertEquals("clock", AppNicknames.nicknameToPackageQuery("الساعة"))
        assertEquals("clock", AppNicknames.nicknameToPackageQuery("المنبه"))
        assertEquals("roborock", AppNicknames.nicknameToPackageQuery("المكنسة"))
        assertEquals("roborock", AppNicknames.nicknameToPackageQuery("روبوروك"))
    }

    @Test
    fun nicknamesAcceptSpokenOpenFormsAndEnglish() {
        assertEquals(
            "com.whatsapp",
            AppNicknames.nicknameToPackageQuery("افتح الواتس"),
        )
        assertEquals(
            "com.google.android.youtube",
            AppNicknames.nicknameToPackageQuery("شغّل يوتيوب"),
        )
        assertEquals("camera", AppNicknames.nicknameToPackageQuery("افتحلي الكاميرا"))
        assertEquals("com.whatsapp", AppNicknames.nicknameToPackageQuery("whatsapp"))
        assertEquals("com.whatsapp", AppNicknames.nicknameToPackageQuery("WhatsApp"))
    }

    @Test
    fun unknownNicknamesReturnNull() {
        assertNull(AppNicknames.nicknameToPackageQuery(""))
        assertNull(AppNicknames.nicknameToPackageQuery("افتح"))
        assertNull(AppNicknames.nicknameToPackageQuery("برنامج مش موجود"))
        assertNull(AppNicknames.nicknameToPackageQuery("حاجة تانية خالص"))
    }

    // ---- isDangerousLabel ----

    @Test
    fun dangerousLabelsAreFlagged() {
        assertTrue(AppNicknames.isDangerousLabel("إرسال"))
        assertTrue(AppNicknames.isDangerousLabel("ابعت"))
        assertTrue(AppNicknames.isDangerousLabel("حذف"))
        assertTrue(AppNicknames.isDangerousLabel("احذف الحساب"))
        assertTrue(AppNicknames.isDangerousLabel("ادفع الآن"))
        assertTrue(AppNicknames.isDangerousLabel("تأكيد الدفع"))
        assertTrue(AppNicknames.isDangerousLabel("تأكيد"))
        assertTrue(AppNicknames.isDangerousLabel("اشتري دلوقتي"))
        assertTrue(AppNicknames.isDangerousLabel("تحويل"))
        assertTrue(AppNicknames.isDangerousLabel("حول فلوس"))
        assertTrue(AppNicknames.isDangerousLabel("إلغاء الاشتراك"))
        assertTrue(AppNicknames.isDangerousLabel("Send"))
        assertTrue(AppNicknames.isDangerousLabel("Pay now"))
        assertTrue(AppNicknames.isDangerousLabel("Delete"))
    }

    @Test
    fun benignLabelsAreNotFlagged() {
        assertFalse(AppNicknames.isDangerousLabel("تشغيل"))
        assertFalse(AppNicknames.isDangerousLabel("رجوع"))
        assertFalse(AppNicknames.isDangerousLabel("التالي"))
        assertFalse(AppNicknames.isDangerousLabel("حول التطبيق"))
        assertFalse(AppNicknames.isDangerousLabel("إلغاء"))
        assertFalse(AppNicknames.isDangerousLabel("بحث"))
        assertFalse(AppNicknames.isDangerousLabel(""))
    }

    // ---- requiresConfirmation ----

    @Test
    fun consequentialActionsRequireConfirmation() {
        assertTrue(AppNicknames.requiresConfirmation("ابعت رسالة لأحمد"))
        assertTrue(AppNicknames.requiresConfirmation("اتصل بأحمد"))
        assertTrue(AppNicknames.requiresConfirmation("كلم ماما"))
        assertTrue(AppNicknames.requiresConfirmation("اطلب أكل من طلبات"))
        assertTrue(AppNicknames.requiresConfirmation("احجز عربية"))
        assertTrue(AppNicknames.requiresConfirmation("ادفع الفاتورة"))
        assertTrue(AppNicknames.requiresConfirmation("امسح الصورة دي"))
        assertTrue(AppNicknames.requiresConfirmation("الغي الحجز"))
    }

    @Test
    fun harmlessActionsDoNotRequireConfirmation() {
        assertFalse(AppNicknames.requiresConfirmation("افتح يوتيوب"))
        assertFalse(AppNicknames.requiresConfirmation("نزل لتحت"))
        assertFalse(AppNicknames.requiresConfirmation("اطلع لفوق"))
        assertFalse(AppNicknames.requiresConfirmation("اقرا الشاشة"))
        assertFalse(AppNicknames.requiresConfirmation("ارجع"))
        assertFalse(AppNicknames.requiresConfirmation(""))
    }

    @Test
    fun didiNicknameResolvesArabicAndEnglish() {
        // DiDi is installed on his phone; «ديدي» must resolve to its
        // real package, never to a not-installed claim.
        assertEquals("com.sdu.didi.psnger", AppNicknames.nicknameToPackageQuery("ديدي"))
        assertEquals("com.sdu.didi.psnger", AppNicknames.nicknameToPackageQuery("DiDi"))
        assertEquals("com.sdu.didi.psnger", AppNicknames.nicknameToPackageQuery("افتح ديدي"))
    }
}
