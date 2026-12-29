package com.kaeni.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performGesture
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.compose.ui.test.performScrollTo
import com.kaeni.assistant.actions.AppNicknames
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.StructuredMemory
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.service.KaeniService
import com.kaeni.assistant.service.SpeechEnginePolicy
import com.kaeni.assistant.service.SpeechSequencePolicy
import com.kaeni.assistant.service.WakeFaceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device/emulator acceptance tests (docs/ACCEPTANCE.md).
 * These must run on a real emulator or phone before any build is
 * recommended; compiling them is not evidence they pass.
 */
@RunWith(AndroidJUnit4::class)
class KaeniInstrumentationTests {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun coldOpenShowsFaceAndSurvivesRecreate() {
        composeRule.onRoot().assertIsDisplayed()
        composeRule.activityRule.scenario.recreate()
        composeRule.onRoot().assertIsDisplayed()
        composeRule.activityRule.scenario.onActivity { activity ->
            assertFalse(activity.isFinishing)
            assertEquals("com.kaeni.assistant", activity.packageName)
        }
    }

    @Test
    fun faceScreenshotCapturesOnDevice() {
        val bitmap = composeRule.onRoot().captureToImage()
        assertTrue(bitmap.width > 0)
        assertTrue(bitmap.height > 0)
    }

    @Test
    fun longPressOpensSettingsAndBackReturns() {
        composeRule.onRoot().performGesture { longClick() }
        composeRule.onNodeWithText("إعدادات كائني").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("رجوع").performClick()
        composeRule.onRoot().assertIsDisplayed()
    }

    @Test
    fun serviceStartsAndStopsOnExplicitActions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        KaeniService.sendAction(context, KaeniService.ACTION_START)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            KaeniStateHolder.uiState.value.isServiceRunning
        }
        assertTrue(KaeniStateHolder.uiState.value.isServiceRunning)

        context.stopService(Intent(context, KaeniService::class.java))
        composeRule.waitUntil(timeoutMillis = 10_000) {
            !KaeniStateHolder.uiState.value.isServiceRunning
        }
        assertFalse(KaeniStateHolder.uiState.value.isServiceRunning)
    }

    @Test
    fun appDataDirectoriesSurviveAndArePrivate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Upgrade preservation rests on same applicationId + private
        // filesDir; the model/wake directories must be creatable and
        // must not be wiped by opening the app.
        val marker = File(context.filesDir, "acceptance_marker.txt")
        marker.writeText("keep-me")
        composeRule.activityRule.scenario.recreate()
        assertTrue(marker.exists())
        assertEquals("keep-me", marker.readText())
        marker.delete()
    }

    @Test
    fun didiPackageResolvesWhenInstalled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val launch = context.packageManager
            .getLaunchIntentForPackage("com.sdu.didi.psnger")
        // On the user's phone DiDi is installed and this must resolve.
        // On a bare emulator it may be absent; absence here is an
        // environment fact, not an app pass — the gate report must
        // say so instead of counting this as DiDi evidence.
        assumeTrue(
            "DiDi absent in this environment; item stays UNPROVEN",
            launch != null
        )
        assertEquals("com.sdu.didi.psnger", launch!!.component?.packageName)
    }

    /**
     * The exact defect the user rejected: the face must never launch
     * over an unlocked, interactive phone (that reads as «بيفتح
     * لوحده وانا ماسك الموبايل»). Locked or screen-off may launch;
     * an explicit tap never relaunches.
     */
    @Test
    fun wakeFaceGateNeverLaunchesOverUnlockedUse() {
        assertEquals(
            WakeFaceGate.Decision.LISTEN_ONLY,
            WakeFaceGate.decide(
                wakeScreenOnCall = true,
                screenInteractive = true,
                keyguardLocked = false
            )
        )
        assertEquals(
            WakeFaceGate.Decision.LAUNCH_FACE,
            WakeFaceGate.decide(
                wakeScreenOnCall = true,
                screenInteractive = true,
                keyguardLocked = true
            )
        )
        assertEquals(
            WakeFaceGate.Decision.LAUNCH_FACE,
            WakeFaceGate.decide(
                wakeScreenOnCall = true,
                screenInteractive = false,
                keyguardLocked = false
            )
        )
        assertEquals(
            WakeFaceGate.Decision.NO_LAUNCH,
            WakeFaceGate.decide(
                wakeScreenOnCall = true,
                screenInteractive = false,
                keyguardLocked = true,
                explicitUserTap = true
            )
        )
        assertEquals(
            WakeFaceGate.Decision.NO_LAUNCH,
            WakeFaceGate.decide(
                wakeScreenOnCall = false,
                screenInteractive = false,
                keyguardLocked = true
            )
        )
    }

    /**
     * «العربي في النطق» + «بيقطع الإجابة في النص»: a downloaded
     * Egyptian voice beats a non-Egyptian device voice, fallback is
     * one-way per utterance, UI actions wait for speech to finish,
     * and starting speech always cancels a pending sleep.
     */
    @Test
    fun speechPoliciesPreferEgyptianAndNeverCut() {
        assertEquals(
            SpeechEnginePolicy.Engine.OFFLINE_EGYPTIAN,
            SpeechEnginePolicy.decide(
                requested = VoiceEngine.DEVICE,
                offlineDownloaded = true,
                offlineFailedThisUtterance = false,
                deviceReady = true,
                deviceArabicAvailable = true,
                deviceIsEgyptian = false
            )
        )
        // One-way fallback: after offline failed this utterance the
        // device voice finishes it; it never bounces back.
        assertEquals(
            SpeechEnginePolicy.Engine.DEVICE,
            SpeechEnginePolicy.decide(
                requested = VoiceEngine.OFFLINE_MALE,
                offlineDownloaded = true,
                offlineFailedThisUtterance = true,
                deviceReady = true,
                deviceArabicAvailable = true,
                deviceIsEgyptian = false
            )
        )
        assertEquals(
            SpeechSequencePolicy.Next.SPEAK_THEN_ACT,
            SpeechSequencePolicy.decide(
                hasAction = true,
                actionIsInstantInternal = false
            )
        )
        assertTrue(SpeechSequencePolicy.mustCancelPendingSleep(true))
    }

    /** DiDi alias forms the user actually says, plus the gate. */
    @Test
    fun didiAliasesAndConfirmationGate() {
        for (spoken in listOf("ديدي", "الديدي", "افتح الديدي", "شغلي الديدي", "DiDi")) {
            assertEquals(
                "alias «$spoken»",
                "com.sdu.didi.psnger",
                AppNicknames.nicknameToPackageQuery(spoken)
            )
        }
        // Dangerous actions need explicit confirmation; opening an
        // app does not.
        assertTrue(AppNicknames.requiresConfirmation("ابعت رسالة لاحمد"))
        assertTrue(AppNicknames.isDangerousLabel("ادفع"))
        assertFalse(AppNicknames.requiresConfirmation("افتح الديدي"))
    }

    /** Launch resolution against a package that exists here. */
    @Test
    fun ownPackageLaunchIntentResolves() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val launch = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
        assertNotNull(launch)
        assertEquals(context.packageName, launch!!.component?.packageName)
    }

    @Test
    fun structuredMemorySavesSearchesForgetsAndRefusesSecrets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        StructuredMemory.init(context)
        val probe = "اختبار قبول المحاكي رقم سبعة"
        StructuredMemory.forgetMatching(probe)
        val saved = StructuredMemory.remember(probe)
        assertTrue(saved is StructuredMemory.RememberResult.Saved)
        assertTrue(StructuredMemory.search("قبول المحاكي").isNotEmpty())
        // Secrets are never stored, even when asked directly.
        val secret = StructuredMemory.remember("كلمة السر بتاعتي هي قبول123")
        assertTrue(secret is StructuredMemory.RememberResult.Sensitive)
        assertTrue(StructuredMemory.forgetMatching(probe) >= 1)
        assertTrue(StructuredMemory.search("قبول المحاكي").isEmpty())
    }

    @Test
    fun reminderLifecycleNeverConsumesBeforeDelivery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ReminderStore.init(context)
        val probe = "تذكير اختبار قبول المحاكي"
        ReminderStore.reminders()
            .filter { it.text == probe }
            .forEach { ReminderStore.remove(it.id) }
        val reminder = ReminderStore.add(
            probe,
            System.currentTimeMillis() + 60 * 60 * 1000L
        )
        assertNotNull("reminder must schedule on this device", reminder)
        val id = reminder!!.id
        // Begin delivery: record survives until acknowledged.
        assertNotNull(ReminderStore.beginDelivery(id))
        assertTrue(ReminderStore.reminders().any { it.id == id })
        // Failed delivery keeps the record for retry.
        assertTrue(ReminderStore.failDelivery(id))
        assertTrue(ReminderStore.reminders().any { it.id == id })
        // Only acknowledged delivery consumes it.
        assertNotNull(ReminderStore.markDelivered(id))
        assertFalse(ReminderStore.reminders().any { it.id == id })
    }

    @Test
    fun settingsDiagnosticsCardIsReachable() {
        composeRule.onRoot().performGesture { longClick() }
        composeRule.onNodeWithText("إعدادات كائني").assertIsDisplayed()
        composeRule.onNodeWithText("افحص كائني").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("انسخ آخر أخطاء").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("رجوع").performClick()
        composeRule.onRoot().assertIsDisplayed()
    }

    /** Service restart (kill + start) must come back, not wedge. */
    @Test
    fun serviceRestartsCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        KaeniService.sendAction(context, KaeniService.ACTION_START)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            KaeniStateHolder.uiState.value.isServiceRunning
        }
        context.stopService(Intent(context, KaeniService::class.java))
        composeRule.waitUntil(timeoutMillis = 10_000) {
            !KaeniStateHolder.uiState.value.isServiceRunning
        }
        KaeniService.sendAction(context, KaeniService.ACTION_START)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            KaeniStateHolder.uiState.value.isServiceRunning
        }
        assertTrue(KaeniStateHolder.uiState.value.isServiceRunning)
    }

    @Test
    fun instrumentationTargetIsKaeni() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.kaeni.assistant", target.packageName)
        assertNotNull(target.packageManager.getLaunchIntentForPackage(target.packageName))
        assertTrue(
            composeRule.activityRule.scenario.state.isAtLeast(Lifecycle.State.CREATED)
        )
    }
}
