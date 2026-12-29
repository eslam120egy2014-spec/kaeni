package com.kaeni.assistant.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.KaeniUiState
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.ui.components.RobotFace
import com.kaeni.assistant.ui.theme.ErrorAmber
import com.kaeni.assistant.ui.theme.OledBlack
import com.kaeni.assistant.ui.theme.SurfaceElevated
import com.kaeni.assistant.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure-black Always-On-Display desk screen: clock, date and living robot
 * face on pure OLED black. Clean when sleeping, smoothly animated status
 * pill & captions when interacting.
 * Tap anywhere to wake & listen (or stop while active), with haptics + bounce.
 * Long-press anywhere opens Settings; a faint gear also fades in briefly after a tap.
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

    // Update clock cleanly on every second boundary
    var currentTimeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            currentTimeMs = System.currentTimeMillis()
            val millisToNextSecond = 1000L - (currentTimeMs % 1000L)
            delay(millisToNextSecond.coerceIn(200L, 1000L))
        }
    }

    val hourFormat = remember { SimpleDateFormat("HH", Locale.US) }
    val minuteFormat = remember { SimpleDateFormat("mm", Locale.US) }
    val dateFormat = remember { SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG")) }
    val hourText = remember(currentTimeMs / 60_000L) { hourFormat.format(Date(currentTimeMs)) }
    val minuteText = remember(currentTimeMs / 60_000L) { minuteFormat.format(Date(currentTimeMs)) }
    val dateText = remember(currentTimeMs / 60_000L) { dateFormat.format(Date(currentTimeMs)) }

    val pulseTransition = rememberInfiniteTransition(label = "aod_pulse")
    val colonAlpha by pulseTransition.animateFloat(
        initialValue = 0.90f,
        targetValue = 0.30f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "colonAlpha"
    )
    val wakeDotAlpha by pulseTransition.animateFloat(
        initialValue = 0.16f,
        targetValue = 0.50f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "wakeDotAlpha"
    )

    // Spring tap pulse: fires on tap AND when waking from sleep
    var tapPulseKey by remember { mutableIntStateOf(0) }
    var previousState by remember { mutableStateOf(uiState.robotState) }
    LaunchedEffect(uiState.robotState) {
        if (previousState == RobotState.SLEEPING && uiState.robotState == RobotState.LISTENING) {
            tapPulseKey++
        }
        previousState = uiState.robotState
    }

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
        targetValue = if (isSleeping) 0.44f else 0.94f,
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
        targetValue = if (gearVisible) 0.48f else 0f,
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
                        tapPulseKey++
                        // Delegate directly to onFaceTap so pendingAfterMic
                        // always wakes Kaeni right after granting mic permission.
                        onFaceTap()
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
                    .padding(horizontal = 24.dp, vertical = 52.dp)
                    .offset { animatedOffset },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Clock & date with subtle breathing colon
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(top = 18.dp)
                        .alpha(clockAlpha)
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = hourText,
                                color = TextPrimary,
                                fontSize = 60.sp,
                                fontWeight = FontWeight.ExtraLight,
                                letterSpacing = 1.sp
                            )
                            Text(
                                text = ":",
                                color = accentColor,
                                fontSize = 54.sp,
                                fontWeight = FontWeight.ExtraLight,
                                modifier = Modifier
                                    .padding(horizontal = 2.dp)
                                    .alpha(if (isSleeping) 0.65f else colonAlpha)
                            )
                            Text(
                                text = minuteText,
                                color = TextPrimary,
                                fontSize = 60.sp,
                                fontWeight = FontWeight.ExtraLight,
                                letterSpacing = 1.sp
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = dateText,
                        color = TextPrimary.copy(alpha = 0.66f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Normal
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                // Living robot face centerpiece
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 370.dp),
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
                        style = settings.faceStyle,
                        tapPulseKey = tapPulseKey
                    )
                }

                // Sleek Pomodoro focus/break badge
                AnimatedVisibility(
                    visible = uiState.focusActive && uiState.focusRemainingLabel.isNotBlank(),
                    enter = fadeIn(tween(300)),
                    exit = fadeOut(tween(300))
                ) {
                    val pillColor = if (uiState.focusIsBreak) Color(0xFF9BE8C3) else accentColor
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(50))
                            .background(pillColor.copy(alpha = 0.10f))
                            .border(1.dp, pillColor.copy(alpha = 0.30f), RoundedCornerShape(50))
                            .padding(horizontal = 14.dp, vertical = 5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(pillColor)
                        )
                        Text(
                            text = (if (uiState.focusIsBreak) "راحة " else "تركيز ") + uiState.focusRemainingLabel,
                            color = pillColor.copy(alpha = 0.90f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.8.sp
                        )
                    }
                }

                // Subtle active state pill (hidden when sleeping for pure OLED calm)
                AnimatedVisibility(
                    visible = uiState.statusLabel.isNotBlank() && !isSleeping,
                    enter = fadeIn(tween(260)) + slideInVertically(tween(260)) { it / 3 },
                    exit = fadeOut(tween(240))
                ) {
                    val pillTint = if (uiState.robotState == RobotState.ERROR) ErrorAmber else accentColor
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(50))
                            .background(pillTint.copy(alpha = 0.10f))
                            .border(1.dp, pillTint.copy(alpha = 0.25f), RoundedCornerShape(50))
                            .padding(horizontal = 13.dp, vertical = 5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(pillTint)
                        )
                        Text(
                            text = uiState.statusLabel,
                            color = pillTint.copy(alpha = 0.92f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Clean animated captions (visible when interacting or on error)
                val captionText = when {
                    uiState.robotState == RobotState.ERROR && uiState.errorMessage.isNotBlank() ->
                        uiState.errorMessage
                    !isSleeping && uiState.partialTranscript.isNotBlank() ->
                        uiState.partialTranscript
                    !isSleeping && uiState.lastReplyText.isNotBlank() ->
                        uiState.lastReplyText
                    else -> ""
                }
                AnimatedVisibility(
                    visible = settings.showCaptions && captionText.isNotBlank(),
                    enter = fadeIn(tween(280)) + slideInVertically(tween(280)) { it / 4 },
                    exit = fadeOut(tween(320)) + slideOutVertically(tween(280)) { it / 4 }
                ) {
                    val isErr = uiState.robotState == RobotState.ERROR
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .padding(top = 14.dp, start = 10.dp, end = 10.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(
                                if (isErr) ErrorAmber.copy(alpha = 0.08f)
                                else SurfaceElevated.copy(alpha = 0.55f)
                            )
                            .border(
                                1.dp,
                                if (isErr) ErrorAmber.copy(alpha = 0.28f)
                                else accentColor.copy(alpha = 0.14f),
                                RoundedCornerShape(18.dp)
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        if (!isErr &&
                            uiState.robotState == RobotState.THINKING &&
                            uiState.lastUserText.isNotBlank()
                        ) {
                            Text(
                                text = "«${uiState.lastUserText}»",
                                color = accentColor.copy(alpha = 0.65f),
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        Text(
                            text = captionText,
                            color = if (isErr) ErrorAmber else TextPrimary.copy(alpha = 0.90f),
                            fontSize = 15.sp,
                            lineHeight = 23.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))
            }

            // Ultra-dim OLED breathing micro-dot confirming wake-word is active while sleeping
            if (isSleeping && uiState.isWakeListening) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(22.dp)
                        .size(7.dp)
                        .alpha(wakeDotAlpha)
                        .clip(CircleShape)
                        .background(accentColor)
                )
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