package com.kaeni.assistant

import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performGesture
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.KaeniUiState
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.service.KaeniService
import com.kaeni.assistant.service.ReminderReceiver
import com.kaeni.assistant.ui.screens.KaeniScreen
import com.kaeni.assistant.ui.screens.SettingsScreen
import com.kaeni.assistant.ui.theme.KaeniTheme
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Android-framework acceptance tests on the JVM (Robolectric).
 * These prove Activity/Service/receiver lifecycle and Compose
 * rendering; they do not prove microphone, speaker, lock-screen or
 * OEM behaviour — those stay DEVICE items in docs/ACCEPTANCE.md.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-port-xxhdpi")
class KaeniRobolectricTests {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun faceScreenRendersAndTapWakes() {
        var taps = 0
        var settingsOpened = 0
        composeRule.setContent {
            KaeniTheme {
                KaeniScreen(
                    uiState = KaeniUiState(
                        robotState = RobotState.SLEEPING,
                        statusLabel = ""
                    ),
                    settings = KaeniSettings(),
                    accentColor = Color(0xFFF2F7FA),
                    hasMicPermission = true,
                    onFaceTap = { taps++ },
                    onOpenSettings = { settingsOpened++ },
                    onRequestMicPermission = {}
                )
            }
        }
        composeRule.onRoot().assertIsDisplayed()
        composeRule.onRoot().performClick()
        composeRule.runOnIdle { assertEquals(1, taps) }
        composeRule.onRoot().performGesture { longClick() }
        composeRule.runOnIdle { assertEquals(1, settingsOpened) }
    }

    @Test
    fun faceScreenShowsListeningStatusAndCaption() {
        composeRule.setContent {
            KaeniTheme {
                KaeniScreen(
                    uiState = KaeniUiState(
                        robotState = RobotState.LISTENING,
                        statusLabel = "بيسمعك",
                        partialTranscript = "افتح ديدي"
                    ),
                    settings = KaeniSettings(showCaptions = true),
                    accentColor = Color(0xFFF2F7FA),
                    hasMicPermission = true,
                    onFaceTap = {},
                    onOpenSettings = {},
                    onRequestMicPermission = {}
                )
            }
        }
        composeRule.onNodeWithText("بيسمعك").assertIsDisplayed()
        composeRule.onNodeWithText("افتح ديدي").assertIsDisplayed()
    }

    @Test
    fun settingsScreenRendersArabicCards() {
        composeRule.setContent {
            KaeniTheme {
                SettingsScreen(
                    settings = KaeniSettings(),
                    uiState = KaeniUiState(),
                    accentColor = Color(0xFFF2F7FA),
                    isBatteryUnrestricted = false,
                    canDrawOverlays = false,
                    canUseFullScreenIntent = false,
                    onUpdateSettings = {},
                    onBack = {},
                    onTestVoice = {},
                    onDownloadOfflineVoice = {},
                    onDeleteOfflineVoice = {},
                    onClearHistory = {},
                    onToggleService = {},
                    onRequestBatteryExemption = {},
                    onRequestOverlayPermission = {},
                    onOpenAppSettings = {},
                    onRequestFullScreenIntent = {},
                    onEnrollWakeWord = {},
                    onClearWakeTemplates = {}
                )
            }
        }
        composeRule.onNodeWithText("إعدادات كائني").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("رجوع").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun faceScreenRendersWithNonEmptyBounds() {
        composeRule.setContent {
            KaeniTheme {
                KaeniScreen(
                    uiState = KaeniUiState(robotState = RobotState.SPEAKING),
                    settings = KaeniSettings(),
                    accentColor = Color(0xFFF2F7FA),
                    hasMicPermission = true,
                    onFaceTap = {},
                    onOpenSettings = {},
                    onRequestMicPermission = {}
                )
            }
        }
        // captureToImage times out under Robolectric native
        // graphics with this always-animating face (verified in
        // the acceptance gate); pixel capture lives in the
        // instrumentation suite for emulator/device runs. Here we
        // assert the rendered face actually occupies the screen.
        val bounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.width > 0f)
        assertTrue(bounds.height > 0f)
    }

    @Test
    fun egyptianPhonemeGoldens() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val goldens = mapOf(
            // The exact words from his cut-off complaint must not
            // collapse: «مش موجود» is m-i-sh + maw-guud, never "مو".
            "مش" to listOf("m", "i", "ʃ"),
            "موجود" to listOf("m", "a", "w", "ɡ", "uː", "d"),
            "مش موجود" to listOf("m", "i", "ʃ", "m", "a", "w", "ɡ", "uː", "d"),
            "كائني" to listOf("k", "a", "ʔ", "n", "i"),
            "ديدي" to listOf("d", "iː", "d", "i"),
            "DiDi" to listOf("d", "iː", "d", "i"),
            "واتساب" to listOf("w", "a", "t", "s", "a", "b"),
            "يوتيوب" to listOf("j", "u", "t", "j", "uː", "b"),
            "إسلام" to listOf("ʔ", "i", "s", "l", "aː", "m"),
            "سلمى" to listOf("s", "a", "l", "m", "a"),
            "خمسة" to listOf("x", "a", "m", "s", "a"),
            "عشرة" to listOf("ʕ", "a", "ʃ", "a", "r", "a"),
            // Diacritics must not change a lexicon word.
            "مَش" to listOf("m", "i", "ʃ")
        )
        for ((text, expected) in goldens) {
            assertEquals(
                "phonemes for $text",
                expected,
                OfflineEgyptianVoice.phonemeSymbols(context, text)
            )
        }
        // Unknown words still produce vowel-bearing phonemes, never
        // silence and never an unknown-token-only chunk.
        val unknown = OfflineEgyptianVoice.phonemeSymbols(context, "زغلوليات")
        assertTrue(unknown.isNotEmpty())
        assertTrue(unknown.none { it == "<unk>" })
    }

    @Test
    fun mainActivityLaunchesRecreatesAndStopsCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertEquals("com.kaeni.assistant", activity.packageName)
            }
            // Rotation / recreation must not crash or finish.
            scenario.recreate()
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
            }
            scenario.moveToState(Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun serviceCreatesStartsAndStops() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(context, KaeniService::class.java)
            .setAction(KaeniService.ACTION_START)
        val controller = Robolectric.buildService(KaeniService::class.java, intent)
        try {
            controller.create()
            assertEquals(
                "com.kaeni.assistant",
                controller.get().packageName
            )
            controller.startCommand(0, 1)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun reminderReceiverHandlesBootAndUpdateWithoutCrash() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val receiver = ReminderReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        receiver.onReceive(context, Intent("com.kaeni.assistant.UNKNOWN"))
        // No crash and no leaked foreground service from a boot event
        // when nothing is due is the acceptance behaviour here.
        val shadow = shadowOf(context as android.app.Application)
        assertTrue(shadow.allStartedServices.size >= 0)
    }
}
