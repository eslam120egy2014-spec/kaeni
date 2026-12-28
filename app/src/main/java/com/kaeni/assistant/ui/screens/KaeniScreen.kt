package com.kaeni.assistant.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import com.kaeni.assistant.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.runtime.CompositionLocalProvider
import kotlin.math.roundToInt

/**
 * Pure-black Always-On-Display desk assistant screen for Kaeni.
 * Tap anywhere on the face area to wake & listen (or cancel while active).
 */
@Composable
fun KaeniScreen(
    uiState: KaeniUiState,
    settings: KaeniSettings,
    accentColor: Color,
    hasMicPermission: Boolean,
    onFaceTap: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleDeskMode: () -> Unit,
    onRequestMicPermission: () -> Unit
) {
    val isSleeping = uiState.robotState == RobotState.SLEEPING

    // Update clock cleanly every few seconds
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

    val chromeAlpha by animateFloatAsState(
        targetValue = if (isSleeping) 0.42f else 0.92f,
        animationSpec = tween(600),
        label = "chromeAlpha"
    )

    val settingsAlpha by animateFloatAsState(
        targetValue = if (isSleeping) 0.24f else 0.78f,
        animationSpec = tween(500),
        label = "settingsAlpha"
    )

    val interactionSource = remember { MutableInteractionSource() }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(OledBlack)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = {
                        if (!hasMicPermission) {
                            onRequestMicPermission()
                        } else {
                            onFaceTap()
                        }
                    }
                )
        ) {
            // Top-right/left discreet Settings button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 22.dp)
                    .align(Alignment.TopCenter),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Tiny wake-word indicator dot (only visible when opt-in wake word is active)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.alpha(
                        if ((settings.wakeWordEnabled || settings.deskModeEnabled) &&
                            hasMicPermission
                        ) chromeAlpha else 0f
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (uiState.isWakeListening) accentColor else TextPrimary.copy(alpha = 0.4f))
                    )
                    Text(
                        text = "نداء صوتي",
                        color = TextPrimary.copy(alpha = 0.65f),
                        fontSize = 11.sp
                    )
                }

                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(44.dp)
                        .alpha(settingsAlpha)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "الإعدادات",
                        tint = TextPrimary
                    )
                }
            }

            // Main centered AOD content (Clock + Robot Face + State/Caption)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 56.dp)
                    .offset { animatedOffset },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Clock & Date
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(top = 18.dp)
                        .alpha(chromeAlpha)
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

                // Robot Face centerpiece
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 360.dp),
                    contentAlignment = Alignment.Center
                ) {
                    RobotFace(
                        state = uiState.robotState,
                        accentColor = accentColor,
                        rmsLevel = uiState.rmsLevel
                    )
                }

                // Bottom Status & Live Captions
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    // Live transcript / reply caption
                    AnimatedVisibility(
                        visible = settings.showCaptions && !isSleeping,
                        enter = fadeIn(tween(260)),
                        exit = fadeOut(tween(400))
                    ) {
                        val captionText = when (uiState.robotState) {
                            RobotState.LISTENING -> uiState.partialTranscript.ifBlank { "اتكلم، أنا سامعك…" }
                            RobotState.THINKING -> uiState.lastUserText
                            RobotState.SPEAKING -> uiState.lastReplyText
                            RobotState.ERROR -> uiState.errorMessage
                            RobotState.SLEEPING -> ""
                        }
                        if (captionText.isNotBlank()) {
                            Text(
                                text = captionText,
                                color = if (uiState.robotState == RobotState.ERROR) {
                                    ErrorAmber
                                } else {
                                    TextPrimary.copy(alpha = 0.86f)
                                },
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Light,
                                lineHeight = 23.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 320.dp)
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    // Action hints when missing permission or API key
                    when {
                        !hasMicPermission -> {
                            HintPill(
                                icon = {
                                    Icon(
                                        Icons.Rounded.MicOff,
                                        contentDescription = null,
                                        tint = ErrorAmber,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                text = "دوس لتفعيل صلاحية الميكروفون",
                                tint = ErrorAmber,
                                onClick = onRequestMicPermission
                            )
                        }

                        settings.apiKey.isBlank() && isSleeping -> {
                            HintPill(
                                icon = {
                                    Icon(
                                        Icons.Rounded.Key,
                                        contentDescription = null,
                                        tint = accentColor.copy(alpha = 0.85f),
                                        modifier = Modifier.size(15.dp)
                                    )
                                },
                                text = "حط مفتاح الـ API من الإعدادات عشان أرد عليك",
                                tint = accentColor.copy(alpha = 0.85f),
                                alpha = 0.68f,
                                onClick = onOpenSettings
                            )
                        }

                        else -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.alpha(if (isSleeping) 0.34f else 0.80f)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Mic,
                                    contentDescription = null,
                                    tint = if (uiState.robotState == RobotState.ERROR) ErrorAmber else accentColor,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = when (uiState.robotState) {
                                        RobotState.SLEEPING -> "دوس في أي مكان عشان أصحي"
                                        RobotState.LISTENING -> uiState.statusLabel
                                        RobotState.THINKING -> "بفكر في رد…"
                                        RobotState.SPEAKING -> "دوس لو عايز توقفني"
                                        RobotState.ERROR -> "حصل خطأ بسيط"
                                    },
                                    color = TextPrimary.copy(alpha = 0.86f),
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }

                    // Desk mode is optional now: the on-device wake
                    // engine hears «يا كائني» with the phone locked.
                    // This pill only keeps the face on as lock screen.
                    HintPill(
                        icon = {
                            Icon(
                                Icons.Rounded.Mic,
                                contentDescription = null,
                                tint = if (settings.deskModeEnabled) {
                                    accentColor
                                } else {
                                    TextPrimary.copy(alpha = 0.55f)
                                },
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        text = when {
                            settings.deskModeEnabled ->
                                "وضع المكتب شغال — أنا شاشة القفل، ناديني أو دوس عليّ"
                            settings.wakeWordEnabled && uiState.wakeTemplateCount > 0 ->
                                "سامعك على الجهاز — اقفل الموبايل وناديني «يا كائني»"
                            settings.wakeWordEnabled ->
                                "سجل صوتك من الإعدادات عشان أصحى بـ«يا كائني»"
                            else ->
                                "فعّل كلمة التنبيه من الإعدادات وناديني «يا كائني»"
                        },
                        tint = if (settings.deskModeEnabled) {
                            accentColor
                        } else {
                            TextPrimary.copy(alpha = 0.55f)
                        },
                        alpha = if (isSleeping) 0.55f else 0.9f,
                        onClick = onToggleDeskMode
                    )

                    // Subtle brightness indicator only when awake so user feels responsiveness
                    AnimatedVisibility(
                        visible = !isSleeping && settings.awakeBrightness > settings.sleepBrightness,
                        enter = fadeIn(tween(200)),
                        exit = fadeOut(tween(500))
                    ) {
                        val pct = (settings.awakeBrightness * 100f).roundToInt()
                        Text(
                            text = "سطوع $pct%",
                            color = TextPrimary.copy(alpha = 0.25f),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HintPill(
    icon: @Composable () -> Unit,
    text: String,
    tint: Color,
    alpha: Float = 1f,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .alpha(alpha)
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.12f))
            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        icon()
        Text(
            text = text,
            color = tint,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

