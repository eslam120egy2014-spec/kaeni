package com.kaeni.assistant.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.KaeniUiState
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.ui.components.RobotFace
import com.kaeni.assistant.ui.theme.OledBlack
import com.kaeni.assistant.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure-black Always-On-Display desk screen: clock, date and the robot
 * face only. No buttons, hints, pills or captions on the desk.
 * Tap anywhere to wake & listen (or stop while active), with subtle haptics.
 * Long-press anywhere opens Settings; a faint gear also fades in for
 * a few seconds after a tap, then disappears again.
 * When a Pomodoro focus session is active, a razor-thin arc and subtle
 * remaining time appear right beside the face.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KaeniScreen(
    uiState: KaeniUiState,
    settings: KaeniSettings,
    accentColor: Color,
    hasMicPermission: Boolean,
    onFaceTap: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestMicPermission: () -> Unit
) {
    val isSleeping = uiState.robotState == RobotState.SLEEPING
    val haptic = LocalHapticFeedback.current

    // Update clock cleanly every second boundary
    var currentTimeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            currentTimeMs = System.currentTimeMillis()
            val millisToNextSecond = 1000L - (currentTimeMs % 1000L)
            delay(millisToNextSecond.coerceIn(200L, 1000L))
        }
    }

    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.US) }
    val dateFormat = remember { SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG")) }
    val clockText = remember(currentTimeMs / 60_000L) { timeFormat.format(Date(currentTimeMs)) }
    val dateText = remember(currentTimeMs / 60_000L) { dateFormat.format(Date(currentTimeMs)) }

    // Subtle OLED burn-in protection shift every 60 seconds while sleeping
    var burnInOffset by remember { mutableStateOf(IntOffset.Zero) }
    LaunchedEffect(settings.burnInShiftEnabled, isSleeping) {
        if (!settings.burnInShiftEnabled || !isSleeping) {
            burnInOffset = IntOffset.Zero
            return@LaunchedEffect
        }
        val pattern = listOf(
            IntOffset(0, 0),
            IntOffset(10, -8),
            IntOffset(-8, -10),
            IntOffset(-12, 6),
            IntOffset(8, 10),
            IntOffset(0, -12)
        )
        var idx = 0
        while (true) {
            burnInOffset = pattern[idx % pattern.size]
            idx++
            delay(60_000L)
        }
    }

    val animatedOffset by animateIntOffsetAsState(
        targetValue = burnInOffset,
        animationSpec = tween(durationMillis = 1200),
        label = "burnInShift"
    )

    val clockAlpha by animateFloatAsState(
        targetValue = if (isSleeping) 0.42f else 0.92f,
        animationSpec = tween(600),
        label = "clockAlpha"
    )

    // Faint gear: hidden on the desk, appears briefly after a tap.
    var gearVisible by remember { mutableStateOf(false) }
    LaunchedEffect(gearVisible) {
        if (gearVisible) {
            delay(3_500L)
            gearVisible = false
        }
    }
    val gearAlpha by animateFloatAsState(
        targetValue = if (gearVisible) 0.45f else 0f,
        animationSpec = tween(500),
        label = "gearAlpha"
    )

    val interactionSource = remember { MutableInteractionSource() }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(OledBlack)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        gearVisible = true
                        if (!hasMicPermission) {
                            onRequestMicPermission()
                        } else {
                            onFaceTap()
                        }
                    },
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onOpenSettings()
                    }
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 56.dp)
                    .offset { animatedOffset },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Clock & date
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(top = 18.dp)
                        .alpha(clockAlpha)
                ) {
                    Text(
                        text = clockText,
                        color = TextPrimary,
                        fontSize = 58.sp,
                        fontWeight = FontWeight.ExtraLight,
                        letterSpacing = 2.sp
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = dateText,
                        color = TextPrimary.copy(alpha = 0.68f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Normal
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                // Living robot face centerpiece
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 360.dp),
                    contentAlignment = Alignment.Center
                ) {
                    RobotFace(
                        state = uiState.robotState,
                        accentColor = accentColor,
                        rmsLevel = uiState.rmsLevel,
                        mood = uiState.robotMood,
                        focusActive = uiState.focusActive,
                        focusProgress = uiState.focusProgress,
                        focusIsBreak = uiState.focusIsBreak,
                        circadianNightTint = settings.circadianNightTintEnabled,
                        style = settings.faceStyle
                    )
                }

                // Whisper countdown only while a Pomodoro focus session is actively running
                if (uiState.focusActive && uiState.focusRemainingLabel.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = (if (uiState.focusIsBreak) "راحة " else "تركيز ") + uiState.focusRemainingLabel,
                        color = accentColor.copy(alpha = 0.58f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Light,
                        letterSpacing = 1.sp
                    )
                }

                if (settings.showCaptions &&
                    (uiState.lastReplyText.isNotBlank() ||
                        uiState.partialTranscript.isNotBlank() ||
                        uiState.errorMessage.isNotBlank())
                ) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = uiState.errorMessage.ifBlank {
                            uiState.partialTranscript.ifBlank { uiState.lastReplyText }
                        },
                        color = TextPrimary.copy(alpha = 0.82f),
                        fontSize = 16.sp,
                        lineHeight = 23.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                }
                if (uiState.statusLabel.isNotBlank() &&
                    uiState.robotState != RobotState.SLEEPING
                ) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = uiState.statusLabel,
                        color = accentColor.copy(alpha = 0.65f),
                        fontSize = 13.sp
                    )
                }

                Spacer(modifier = Modifier.weight(1f))
            }

            // Faint settings gear, only for a few seconds after a tap
            if (gearAlpha > 0.01f) {
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(14.dp)
                        .size(44.dp)
                        .alpha(gearAlpha)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "الإعدادات",
                        tint = TextPrimary
                    )
                }
            }
        }
    }
}
