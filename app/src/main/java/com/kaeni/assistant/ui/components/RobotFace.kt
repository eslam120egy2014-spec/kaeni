package com.kaeni.assistant.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import com.kaeni.assistant.model.FaceStyle
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.ui.theme.ErrorAmber
import com.kaeni.assistant.ui.theme.SoftBlueBloom
import kotlinx.coroutines.delay
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Expressive EVE/Vector-inspired Canvas companion face for Kaeni.
 * Pure OLED black friendly, 60fps procedural vector animations:
 * - 9 distinct face silhouettes drawn completely in code
 * - Ambient floating stardust, listening sonar ripples, thinking orbitals
 * - Dual-harmonic silk voice wave synced to live RMS audio level
 * - Glossy eye catchlights, cheek blush, floating love hearts, sleeping Zzz
 * - Spring tap-bounce shockwave and error head-shake
 * - Live circadian night tint and Pomodoro focus comet ring
 */
@Composable
fun RobotFace(
    state: RobotState,
    accentColor: Color,
    rmsLevel: Float,
    modifier: Modifier = Modifier,
    mood: RobotMood = RobotMood.NEUTRAL,
    focusActive: Boolean = false,
    focusProgress: Float = 0f,
    focusIsBreak: Boolean = false,
    circadianNightTint: Boolean = false,
    style: FaceStyle = FaceStyle.ROBOT,
    tapPulseKey: Int = 0
) {
    // Live circadian hour (refreshes every minute instead of freezing at composition).
    var nightHour by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) }
    LaunchedEffect(circadianNightTint) {
        if (!circadianNightTint) return@LaunchedEffect
        while (true) {
            nightHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            delay(60_000L)
        }
    }

    val baseAccent = when {
        mood == RobotMood.LOVE -> tintMix(accentColor, Color(0xFFFF8DB8), 0.60f)
        style == FaceStyle.SUN && state != RobotState.ERROR ->
            tintMix(accentColor, Color(0xFFFFD07A), 0.55f)
        style == FaceStyle.CYBER && state != RobotState.ERROR ->
            tintMix(accentColor, Color(0xFF66E0FF), 0.45f)
        circadianNightTint && nightHour in 0..5 ->
            tintMix(accentColor, Color(0xFFFFC98B), 0.45f)
        else -> accentColor
    }

    val moodEyeScale = when (mood) {
        RobotMood.HAPPY, RobotMood.LOVE -> 0.86f
        RobotMood.LAUGHING -> 0.72f
        RobotMood.SURPRISED -> 1.24f
        RobotMood.CURIOUS -> 1.08f
        RobotMood.FOCUSED, RobotMood.PROUD -> 0.92f
        RobotMood.SAD -> 0.74f
        RobotMood.SLEEPY -> 0.46f
        else -> 1f
    }
    val moodSlantOffset = when (mood) {
        RobotMood.SAD -> -11f
        RobotMood.FOCUSED -> 6f
        RobotMood.CURIOUS -> -5f
        RobotMood.PROUD -> 4f
        else -> 0f
    }

    // Tap shockwave & playful squash/stretch bounce
    val tapRipple = remember { Animatable(0f) }
    val tapScale = remember { Animatable(1f) }
    LaunchedEffect(tapPulseKey) {
        if (tapPulseKey > 0) {
            tapRipple.snapTo(0.01f)
            tapScale.snapTo(0.90f)
            tapScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium
                )
            )
        }
    }
    LaunchedEffect(tapPulseKey) {
        if (tapPulseKey > 0) {
            tapRipple.snapTo(0.01f)
            tapRipple.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 720, easing = FastOutSlowInEasing)
            )
            tapRipple.snapTo(0f)
        }
    }

    // Gentle head-shake when entering ERROR
    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(state) {
        if (state == RobotState.ERROR) {
            for (delta in listOf(-1f, 1f, -0.7f, 0.7f, -0.35f, 0f)) {
                shakeOffset.animateTo(delta, tween(durationMillis = 55, easing = LinearEasing))
            }
        } else {
            shakeOffset.snapTo(0f)
        }
    }

    val infinite = rememberInfiniteTransition(label = "kaeni_living_loop")

    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )

    val slowPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 9000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "slowPhase"
    )

    val breath by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breath"
    )

    // Continuous sonar ripple phase for LISTENING
    val ripplePhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ripplePhase"
    )

    // Natural calm blinking when awake, rare soft drowsy dip when sleeping
    var blinkTarget by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(state) {
        blinkTarget = 1f
        while (true) {
            val waitMs = when (state) {
                RobotState.SLEEPING -> Random.nextLong(5200L, 9000L)
                RobotState.LISTENING -> Random.nextLong(2900L, 5200L)
                RobotState.SPEAKING -> Random.nextLong(2700L, 4800L)
                RobotState.THINKING -> Random.nextLong(3400L, 5800L)
                RobotState.ERROR -> 4200L
            }
            delay(waitMs)
            blinkTarget = if (state == RobotState.SLEEPING) 0.55f else 0.06f
            delay(if (state == RobotState.SLEEPING) 420L else 130L)
            blinkTarget = 1f
            if (state != RobotState.SLEEPING && Random.nextInt(5) == 0) {
                delay(170L)
                blinkTarget = 0.08f
                delay(110L)
                blinkTarget = 1f
            }
        }
    }

    val blink by animateFloatAsState(
        targetValue = blinkTarget,
        animationSpec = tween(
            durationMillis = if (state == RobotState.SLEEPING) 360 else 90,
            easing = FastOutSlowInEasing
        ),
        label = "blink"
    )

    val eyeColor by animateColorAsState(
        targetValue = when (state) {
            RobotState.SLEEPING -> baseAccent.copy(alpha = 0.48f)
            RobotState.LISTENING -> baseAccent
            RobotState.THINKING -> tintMix(baseAccent, SoftBlueBloom, 0.25f).copy(alpha = 0.94f)
            RobotState.SPEAKING -> baseAccent
            RobotState.ERROR -> ErrorAmber
        },
        animationSpec = tween(520),
        label = "eyeColor"
    )

    val bloomColor by animateColorAsState(
        targetValue = when (state) {
            RobotState.ERROR -> ErrorAmber
            else -> tintMix(baseAccent, SoftBlueBloom, 0.42f)
        },
        animationSpec = tween(520),
        label = "bloomColor"
    )

    val glowAlpha by animateFloatAsState(
        targetValue = when (state) {
            RobotState.SLEEPING -> 0.07f
            RobotState.LISTENING -> 0.20f
            RobotState.THINKING -> 0.14f
            RobotState.SPEAKING -> 0.23f
            RobotState.ERROR -> 0.16f
        },
        animationSpec = tween(600),
        label = "glowAlpha"
    )

    val eyeOpenScale by animateFloatAsState(
        targetValue = moodEyeScale * when (state) {
            RobotState.SLEEPING -> 0.24f
            RobotState.LISTENING -> 1.09f
            RobotState.THINKING -> 0.80f
            RobotState.SPEAKING -> 0.96f
            RobotState.ERROR -> 0.66f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "eyeOpenScale"
    )

    val smileAmount by animateFloatAsState(
        targetValue = if (state == RobotState.SPEAKING || mood == RobotMood.HAPPY ||
            mood == RobotMood.LAUGHING || mood == RobotMood.LOVE || mood == RobotMood.PROUD
        ) 1f else 0f,
        animationSpec = tween(320, easing = FastOutSlowInEasing),
        label = "smileAmount"
    )

    val slantDegrees by animateFloatAsState(
        targetValue = moodSlantOffset + when (state) {
            RobotState.SLEEPING -> 6f
            RobotState.LISTENING -> 8f
            RobotState.THINKING -> 5f
            RobotState.SPEAKING -> 9f
            RobotState.ERROR -> -10f
        },
        animationSpec = tween(420),
        label = "slant"
    )

    val smoothRms by animateFloatAsState(
        targetValue = rmsLevel.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 75),
        label = "rms"
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.50f)
    ) {
        val w = size.width
        val h = size.height

        val floatY = when (state) {
            RobotState.SLEEPING -> (breath - 0.5f) * h * 0.05f
            RobotState.LISTENING -> (breath - 0.5f) * h * 0.025f - smoothRms * h * 0.022f
            RobotState.THINKING -> (breath - 0.5f) * h * 0.024f
            RobotState.SPEAKING -> sin((phase * 2.5f).toDouble()).toFloat() * h * 0.022f
            RobotState.ERROR -> 0f
        }

        val cx = w / 2f + shakeOffset.value * w * 0.028f
        val cy = h / 2f + floatY

        val driftX = when (state) {
            RobotState.THINKING -> sin(phase.toDouble()).toFloat() * w * 0.062f
            RobotState.LISTENING -> cos((phase * 0.5f).toDouble()).toFloat() * w * 0.012f
            RobotState.SPEAKING -> sin((phase * 0.9f).toDouble()).toFloat() * w * 0.012f
            else -> 0f
        }
        val driftY = when (state) {
            RobotState.THINKING -> -h * 0.026f + cos((phase * 2f).toDouble()).toFloat() * h * 0.008f
            RobotState.SLEEPING -> h * 0.02f
            else -> 0f
        }

        withTransform({
            scale(scaleX = tapScale.value, scaleY = 2f - tapScale.value, pivot = Offset(cx, cy))
        }) {
            // 0. Tap shockwave ripple
            if (tapRipple.value > 0.01f) {
                val p = tapRipple.value
                val r = w * (0.14f + p * 0.42f)
                drawCircle(
                    color = bloomColor.copy(alpha = (1f - p) * 0.42f),
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = w * (0.012f * (1f - p) + 0.002f))
                )
            }

            // 1. Ambient floating stardust particles (OLED-safe micro-dots)
            drawAmbientParticles(
                cx = cx,
                cy = cy,
                w = w,
                h = h,
                color = bloomColor,
                slowPhase = slowPhase,
                state = state,
                rms = smoothRms
            )

            // 2. Listening sonar ripples synced live to user voice
            if (state == RobotState.LISTENING) {
                for (i in 0..1) {
                    val rp = (ripplePhase + i * 0.5f) % 1f
                    val radius = w * (0.20f + rp * (0.28f + smoothRms * 0.14f))
                    val alpha = (1f - rp) * (0.16f + smoothRms * 0.24f)
                    drawCircle(
                        color = bloomColor.copy(alpha = alpha),
                        radius = radius,
                        center = Offset(cx, cy - h * 0.03f),
                        style = Stroke(width = w * (0.005f + smoothRms * 0.006f))
                    )
                }
            }

            // 3. Thinking neural counter-rotating orbital arcs
            if (state == RobotState.THINKING) {
                val orbitR = w * 0.44f
                val angleA = (slowPhase * 180f / PI.toFloat()) * 2.2f
                val angleB = -angleA * 1.4f
                drawArc(
                    color = bloomColor.copy(alpha = 0.24f),
                    startAngle = angleA,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(cx - orbitR, cy - orbitR * 0.80f),
                    size = Size(orbitR * 2f, orbitR * 1.60f),
                    style = Stroke(width = w * 0.0065f, cap = StrokeCap.Round)
                )
                drawArc(
                    color = eyeColor.copy(alpha = 0.34f),
                    startAngle = angleB + 180f,
                    sweepAngle = 54f,
                    useCenter = false,
                    topLeft = Offset(cx - orbitR * 0.90f, cy - orbitR * 0.72f),
                    size = Size(orbitR * 1.80f, orbitR * 1.44f),
                    style = Stroke(width = w * 0.0055f, cap = StrokeCap.Round)
                )
            }

            // 4. Error pulsing amber ring
            if (state == RobotState.ERROR) {
                val errR = w * (0.39f + breath * 0.035f)
                drawCircle(
                    color = ErrorAmber.copy(alpha = 0.16f + breath * 0.14f),
                    radius = errR,
                    center = Offset(cx, cy),
                    style = Stroke(width = w * 0.007f)
                )
            }

            // 5. Pomodoro focus comet ring
            if (focusActive) {
                val ringRadius = w * 0.475f
                val clamped = focusProgress.coerceIn(0f, 1f)
                val ringColor = if (focusIsBreak) Color(0xFF9BE8C3) else baseAccent
                drawArc(
                    color = ringColor.copy(alpha = 0.14f),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(cx - ringRadius, cy - ringRadius),
                    size = Size(ringRadius * 2f, ringRadius * 2f),
                    style = Stroke(width = w * 0.007f, cap = StrokeCap.Round)
                )
                drawArc(
                    color = ringColor.copy(alpha = 0.90f),
                    startAngle = -90f,
                    sweepAngle = 360f * clamped,
                    useCenter = false,
                    topLeft = Offset(cx - ringRadius, cy - ringRadius),
                    size = Size(ringRadius * 2f, ringRadius * 2f),
                    style = Stroke(width = w * 0.0085f, cap = StrokeCap.Round)
                )
                val tipAngle = (-90f + 360f * clamped) * PI.toFloat() / 180f
                val tip = Offset(
                    cx + cos(tipAngle) * ringRadius,
                    cy + sin(tipAngle) * ringRadius
                )
                drawCircle(
                    color = ringColor.copy(alpha = 0.35f),
                    radius = w * 0.026f,
                    center = tip
                )
                drawCircle(
                    color = Color.White,
                    radius = w * 0.011f,
                    center = tip
                )
            }

            // 6. Velvety OLED radial bloom behind the face
            val bloomRadius = w * (0.45f + if (state == RobotState.SPEAKING) smoothRms * 0.06f else 0f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        bloomColor.copy(
                            alpha = glowAlpha + when (state) {
                                RobotState.LISTENING -> smoothRms * 0.11f
                                RobotState.SPEAKING -> smoothRms * 0.09f
                                else -> 0f
                            }
                        ),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy - h * 0.04f),
                    radius = bloomRadius
                ),
                radius = bloomRadius,
                center = Offset(cx, cy - h * 0.04f)
            )

            // 7. Face-style backdrop silhouette
            drawFaceStyleBackdrop(
                style = style,
                cx = cx,
                cy = cy,
                w = w,
                h = h,
                color = eyeColor,
                bloomColor = bloomColor,
                breath = breath,
                phase = phase,
                slowPhase = slowPhase,
                state = state,
                rms = smoothRms
            )

            // 8. Expressive eyes with glossy catchlights
            val eyeSpacing = when (style) {
                FaceStyle.ORB -> w * 0.17f
                FaceStyle.CYBER -> w * 0.215f
                FaceStyle.GHOST -> w * 0.185f
                else -> w * 0.225f
            }
            val eyeWidth = when (style) {
                FaceStyle.MINIMAL -> w * 0.115f
                FaceStyle.ORB -> w * 0.135f
                FaceStyle.CYBER -> w * 0.225f
                FaceStyle.GHOST -> w * 0.175f
                else -> w * 0.205f
            }
            val baseEyeHeight = when (style) {
                FaceStyle.MINIMAL -> h * 0.21f
                FaceStyle.ORB -> h * 0.25f
                FaceStyle.CYBER -> h * 0.24f
                FaceStyle.GHOST -> h * 0.30f
                else -> h * 0.34f
            }
            val eyeCenterY = cy - h * 0.075f + driftY
            val rmsBoost = when (state) {
                RobotState.LISTENING -> 1f + smoothRms * 0.11f
                RobotState.SPEAKING -> 1f + smoothRms * 0.06f
                else -> 1f
            }

            val leftCenter = Offset(cx - eyeSpacing + driftX, eyeCenterY)
            val rightCenter = Offset(cx + eyeSpacing + driftX, eyeCenterY)

            // Subtle happy/proud cheek blush
            if (state != RobotState.SLEEPING && state != RobotState.ERROR &&
                (mood == RobotMood.HAPPY || mood == RobotMood.LAUGHING ||
                    mood == RobotMood.LOVE || mood == RobotMood.PROUD ||
                    style == FaceStyle.GHOST)
            ) {
                val blushColor = if (mood == RobotMood.LOVE) Color(0xFFFF6EA8) else tintMix(bloomColor, Color(0xFFFFB0C8), 0.55f)
                val blushAlpha = if (mood == RobotMood.LOVE) 0.28f else 0.16f
                for (side in listOf(-1f, 1f)) {
                    drawOval(
                        brush = Brush.radialGradient(
                            colors = listOf(blushColor.copy(alpha = blushAlpha), Color.Transparent),
                            center = Offset(cx + side * w * 0.33f + driftX * 0.5f, cy + h * 0.10f),
                            radius = w * 0.085f
                        ),
                        topLeft = Offset(cx + side * w * 0.33f - w * 0.085f + driftX * 0.5f, cy + h * 0.045f),
                        size = Size(w * 0.17f, h * 0.11f)
                    )
                }
            }

            if (state == RobotState.SLEEPING) {
                drawMinimalSleepEye(
                    center = leftCenter,
                    width = eyeWidth * 0.96f,
                    curveDepth = baseEyeHeight * 0.15f * (0.86f + 0.14f * breath) * blink,
                    tiltDeg = slantDegrees,
                    color = eyeColor,
                    bloomColor = bloomColor
                )
                drawMinimalSleepEye(
                    center = rightCenter,
                    width = eyeWidth * 0.96f,
                    curveDepth = baseEyeHeight * 0.15f * (0.86f + 0.14f * breath) * blink,
                    tiltDeg = -slantDegrees,
                    color = eyeColor,
                    bloomColor = bloomColor
                )
                drawSleepingZzz(cx, cy, w, h, eyeColor, slowPhase)
            } else if (mood == RobotMood.LAUGHING) {
                // Joyful squinting crescent laugh eyes
                drawLaughingEye(leftCenter, eyeWidth * 0.95f, baseEyeHeight * 0.28f, slantDegrees * 0.6f, eyeColor, bloomColor)
                drawLaughingEye(rightCenter, eyeWidth * 0.95f, baseEyeHeight * 0.28f, -slantDegrees * 0.6f, eyeColor, bloomColor)
            } else {
                val leftScale = if (mood == RobotMood.CURIOUS) 1.07f else 1f
                val rightScale = if (mood == RobotMood.CURIOUS) 0.90f else 1f
                val leftH = (baseEyeHeight * eyeOpenScale * leftScale * blink * rmsBoost)
                    .coerceAtLeast(eyeWidth * 0.10f)
                val rightH = if (mood == RobotMood.WINKING) {
                    (baseEyeHeight * 0.09f).coerceAtLeast(eyeWidth * 0.08f)
                } else {
                    (baseEyeHeight * eyeOpenScale * rightScale * blink * rmsBoost)
                        .coerceAtLeast(eyeWidth * 0.10f)
                }

                if (style == FaceStyle.CYBER) {
                    drawCyberEye(leftCenter, eyeWidth, leftH, slantDegrees, eyeColor, bloomColor, phase)
                    drawCyberEye(rightCenter, eyeWidth, rightH, -slantDegrees, eyeColor, bloomColor, phase)
                } else {
                    val bounce = if (state == RobotState.SPEAKING) {
                        abs(sin((phase * 4f).toDouble())).toFloat() * (0.6f + smoothRms * 0.8f)
                    } else 0f
                    drawGlossyOvalEye(
                        center = leftCenter,
                        width = eyeWidth,
                        height = leftH,
                        tiltDeg = slantDegrees,
                        color = eyeColor,
                        bloomColor = bloomColor,
                        smileAmount = smileAmount,
                        speakingBounce = bounce,
                        showCatchlight = style != FaceStyle.MINIMAL
                    )
                    drawGlossyOvalEye(
                        center = rightCenter,
                        width = eyeWidth,
                        height = rightH,
                        tiltDeg = -slantDegrees,
                        color = eyeColor,
                        bloomColor = bloomColor,
                        smileAmount = smileAmount,
                        speakingBounce = bounce,
                        showCatchlight = style != FaceStyle.MINIMAL
                    )
                }
            }

            // 9. Mood particle overlays (Love hearts / Surprise sparkles)
            if (mood == RobotMood.LOVE && state != RobotState.SLEEPING) {
                drawFloatingHearts(cx, cy, w, h, slowPhase, Color(0xFFFF8DB8))
            } else if (mood == RobotMood.SURPRISED && state != RobotState.SLEEPING) {
                drawSparkles(cx, cy, w, h, eyeColor, phase)
            }

            // 10. Face-style foreground details
            drawFaceStyleForeground(style, cx, cy, w, h, eyeColor, bloomColor, phase, state)

            // 11. Expressive bottom voice wave / thinking glider / cyber bars
            val lineY = cy + h * 0.255f
            when (state) {
                RobotState.SLEEPING -> {
                    val dotAlpha = 0.14f + breath * 0.14f
                    drawCircle(
                        color = bloomColor.copy(alpha = dotAlpha * 0.55f),
                        radius = w * 0.022f,
                        center = Offset(cx, lineY)
                    )
                    drawCircle(
                        color = eyeColor.copy(alpha = dotAlpha),
                        radius = w * 0.009f,
                        center = Offset(cx, lineY)
                    )
                }

                RobotState.LISTENING -> {
                    if (style == FaceStyle.CYBER) {
                        drawCyberEqualizer(
                            center = Offset(cx, lineY),
                            width = w * 0.34f,
                            maxHeight = h * (0.045f + smoothRms * 0.11f),
                            phase = phase * 3.0f,
                            color = eyeColor,
                            bloomColor = bloomColor,
                            energy = 0.30f + smoothRms * 0.70f
                        )
                    } else {
                        drawDualSilkWave(
                            center = Offset(cx, lineY),
                            width = w * 0.38f,
                            amplitude = h * (0.026f + smoothRms * 0.072f),
                            frequency = 3.2f,
                            phase = phase * 2.4f,
                            strokeWidth = w * 0.008f,
                            color = bloomColor.copy(alpha = 0.76f + smoothRms * 0.24f),
                            glowColor = bloomColor.copy(alpha = 0.28f)
                        )
                    }
                }

                RobotState.SPEAKING -> {
                    val syllable = 0.38f + 0.62f * maxOf(
                        smoothRms,
                        abs(sin((phase * 3.8f).toDouble())).toFloat() * 0.75f
                    )
                    if (style == FaceStyle.CYBER) {
                        drawCyberEqualizer(
                            center = Offset(cx, lineY),
                            width = w * 0.40f,
                            maxHeight = h * (0.055f + syllable * 0.115f),
                            phase = phase * 5.2f,
                            color = eyeColor,
                            bloomColor = bloomColor,
                            energy = syllable
                        )
                    } else {
                        drawDualSilkWave(
                            center = Offset(cx, lineY),
                            width = w * 0.44f,
                            amplitude = h * (0.032f + syllable * 0.068f),
                            frequency = 4.0f,
                            phase = phase * 5.2f,
                            strokeWidth = w * 0.009f,
                            color = eyeColor.copy(alpha = 0.94f),
                            glowColor = bloomColor.copy(alpha = 0.30f)
                        )
                    }
                }

                RobotState.THINKING -> {
                    val trackW = w * 0.28f
                    drawLine(
                        color = eyeColor.copy(alpha = 0.16f),
                        start = Offset(cx - trackW / 2f, lineY),
                        end = Offset(cx + trackW / 2f, lineY),
                        strokeWidth = w * 0.006f,
                        cap = StrokeCap.Round
                    )
                    // Three soft trailing gliding beads
                    for (idx in 2 downTo 0) {
                        val lag = idx * 0.22f
                        val t = (sin((phase * 1.55f - lag).toDouble()).toFloat() + 1f) / 2f
                        val beadX = cx - trackW / 2f + t * trackW
                        val fade = 1f - idx * 0.32f
                        drawCircle(
                            color = bloomColor.copy(alpha = 0.26f * fade),
                            radius = w * (0.028f * fade),
                            center = Offset(beadX, lineY)
                        )
                        drawCircle(
                            color = eyeColor.copy(alpha = 0.94f * fade),
                            radius = w * (0.0115f * fade),
                            center = Offset(beadX, lineY)
                        )
                    }
                }

                RobotState.ERROR -> {
                    val lineW = w * 0.18f
                    drawLine(
                        color = ErrorAmber.copy(alpha = 0.72f),
                        start = Offset(cx - lineW / 2f, lineY),
                        end = Offset(cx + lineW / 2f, lineY),
                        strokeWidth = w * 0.009f,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawAmbientParticles(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    color: Color,
    slowPhase: Float,
    state: RobotState,
    rms: Float
) {
    val count = if (state == RobotState.SLEEPING) 4 else 10
    val speed = when (state) {
        RobotState.SLEEPING -> 0.5f
        RobotState.SPEAKING -> 1.8f
        RobotState.THINKING -> 2.1f
        RobotState.LISTENING -> 1.4f
        RobotState.ERROR -> 0.4f
    }
    for (i in 0 until count) {
        val seed = i * 2.39996f // golden angle spread
        val angle = seed + slowPhase * (0.18f * speed * if (i % 2 == 0) 1f else -1f)
        val dist = w * (0.31f + (i % 4) * 0.055f + sin((slowPhase + i).toDouble()).toFloat() * 0.025f)
        val px = cx + cos(angle) * dist
        val py = cy + sin(angle) * dist * 0.68f
        val pulse = (sin((slowPhase * 2f + i * 1.7f).toDouble()).toFloat() + 1f) / 2f
        val alpha = (if (state == RobotState.SLEEPING) 0.10f else 0.24f) * (0.35f + pulse * 0.65f) + rms * 0.08f
        val r = w * (0.0045f + (i % 3) * 0.0018f)
        drawCircle(
            color = color.copy(alpha = alpha.coerceIn(0f, 0.55f)),
            radius = r,
            center = Offset(px, py)
        )
    }
}

private fun DrawScope.drawSleepingZzz(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    color: Color,
    slowPhase: Float
) {
    for (i in 0..2) {
        val p = ((slowPhase / (2f * PI.toFloat())) + i * 0.33f) % 1f
        val alpha = sin((p * PI).toDouble()).toFloat() * 0.55f
        val size = w * (0.020f + p * 0.018f)
        val zx = cx + w * (0.28f + p * 0.14f + sin((p * 6f).toDouble()).toFloat() * 0.015f)
        val zy = cy - h * (0.10f + p * 0.34f)
        val zPath = Path().apply {
            moveTo(zx - size, zy - size * 0.6f)
            lineTo(zx + size, zy - size * 0.6f)
            lineTo(zx - size, zy + size * 0.6f)
            lineTo(zx + size, zy + size * 0.6f)
        }
        drawPath(
            path = zPath,
            color = color.copy(alpha = alpha),
            style = Stroke(width = w * 0.006f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

private fun DrawScope.drawFloatingHearts(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    slowPhase: Float,
    color: Color
) {
    for (i in 0..3) {
        val p = ((slowPhase / (2f * PI.toFloat())) * 1.4f + i * 0.25f) % 1f
        val side = if (i % 2 == 0) -1f else 1f
        val hx = cx + side * w * (0.31f + (i / 2) * 0.09f) + sin((p * 5f + i).toDouble()).toFloat() * w * 0.02f
        val hy = cy - h * (0.02f + p * 0.38f)
        val r = w * (0.022f + (1f - p) * 0.010f)
        val alpha = sin((p * PI).toDouble()).toFloat() * 0.72f
        val heart = Path().apply {
            moveTo(hx, hy + r * 0.7f)
            cubicTo(hx - r * 1.2f, hy - r * 0.1f, hx - r * 0.7f, hy - r * 1.1f, hx, hy - r * 0.35f)
            cubicTo(hx + r * 0.7f, hy - r * 1.1f, hx + r * 1.2f, hy - r * 0.1f, hx, hy + r * 0.7f)
            close()
        }
        drawPath(heart, color = color.copy(alpha = alpha))
    }
}

private fun DrawScope.drawSparkles(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    color: Color,
    phase: Float
) {
    val spots = listOf(
        Offset(cx - w * 0.38f, cy - h * 0.22f),
        Offset(cx + w * 0.38f, cy - h * 0.20f),
        Offset(cx + w * 0.34f, cy - h * 0.36f)
    )
    spots.forEachIndexed { idx, spot ->
        val r = w * (0.018f + 0.010f * abs(sin((phase * 2.5f + idx).toDouble())).toFloat())
        drawLine(color.copy(alpha = 0.75f), Offset(spot.x - r, spot.y), Offset(spot.x + r, spot.y), w * 0.006f, StrokeCap.Round)
        drawLine(color.copy(alpha = 0.75f), Offset(spot.x, spot.y - r), Offset(spot.x, spot.y + r), w * 0.006f, StrokeCap.Round)
    }
}

private fun DrawScope.drawFaceStyleBackdrop(
    style: FaceStyle,
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    color: Color,
    bloomColor: Color,
    breath: Float,
    phase: Float,
    slowPhase: Float,
    state: RobotState,
    rms: Float
) {
    val topY = cy - h * 0.34f
    when (style) {
        FaceStyle.ROBOT -> {
            drawLine(
                color = color.copy(alpha = 0.55f),
                start = Offset(cx, topY + h * 0.10f),
                end = Offset(cx, topY - h * 0.07f),
                strokeWidth = w * 0.009f,
                cap = StrokeCap.Round
            )
            val tipPulse = 0.32f + breath * 0.30f + rms * 0.28f
            drawCircle(
                color = bloomColor.copy(alpha = tipPulse),
                radius = w * (0.032f + rms * 0.014f),
                center = Offset(cx, topY - h * 0.095f)
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.90f),
                radius = w * 0.014f,
                center = Offset(cx, topY - h * 0.095f)
            )
        }

        FaceStyle.CAT, FaceStyle.OWL -> {
            val earSpread = w * 0.30f
            val earW = w * 0.165f
            val earH = if (style == FaceStyle.CAT) h * 0.31f else h * 0.21f
            val twitch = if (style == FaceStyle.CAT && state == RobotState.LISTENING) {
                sin((phase * 3.0f).toDouble()).toFloat() * 4f
            } else 0f
            for (side in listOf(-1f, 1f)) {
                val baseX = cx + side * earSpread
                withTransform({
                    rotate(
                        degrees = if (side > 0) twitch else -twitch * 0.4f,
                        pivot = Offset(baseX, topY + h * 0.16f)
                    )
                }) {
                    val path = Path().apply {
                        moveTo(baseX - earW / 2f, topY + h * 0.16f)
                        lineTo(baseX + side * earW * 0.18f, topY + h * 0.16f - earH)
                        lineTo(baseX + earW / 2f, topY + h * 0.16f)
                        close()
                    }
                    drawPath(path, color = bloomColor.copy(alpha = 0.18f))
                    drawPath(
                        path,
                        color = color.copy(alpha = 0.80f),
                        style = Stroke(width = w * 0.0085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }

        FaceStyle.MOON -> {
            val r = w * 0.35f
            val center = Offset(cx, cy - h * 0.02f)
            drawCircle(
                color = bloomColor.copy(alpha = 0.16f),
                radius = r,
                center = center,
                style = Stroke(width = w * 0.032f)
            )
            drawArc(
                color = color.copy(alpha = 0.84f),
                startAngle = 52f,
                sweepAngle = 256f,
                useCenter = false,
                topLeft = Offset(center.x - r, center.y - r),
                size = Size(r * 2f, r * 2f),
                style = Stroke(width = w * 0.017f, cap = StrokeCap.Round)
            )
            // Twinkling constellation stars around the crescent
            val stars = listOf(
                Triple(cx + w * 0.32f, cy - h * 0.30f, 0.024f),
                Triple(cx + w * 0.40f, cy - h * 0.14f, 0.013f),
                Triple(cx - w * 0.36f, cy - h * 0.24f, 0.016f)
            )
            stars.forEachIndexed { i, (sx, sy, srBase) ->
                val sr = w * srBase * (0.72f + 0.38f * abs(sin((slowPhase * 2f + i * 1.4f).toDouble())).toFloat())
                drawLine(color.copy(alpha = 0.88f), Offset(sx - sr, sy), Offset(sx + sr, sy), w * 0.0065f, StrokeCap.Round)
                drawLine(color.copy(alpha = 0.88f), Offset(sx, sy - sr), Offset(sx, sy + sr), w * 0.0065f, StrokeCap.Round)
            }
        }

        FaceStyle.SUN -> {
            val rIn = w * 0.33f
            val center = Offset(cx, cy - h * 0.02f)
            val rotDeg = (slowPhase * 180f / PI.toFloat()) * 0.6f
            for (i in 0 until 12) {
                val angle = (i * 30f + rotDeg) * PI.toFloat() / 180f
                val long = i % 2 == 0
                val pulse = if (state == RobotState.SPEAKING) rms * 0.045f else breath * 0.018f
                val rOut = rIn + w * ((if (long) 0.095f else 0.055f) + pulse)
                drawLine(
                    color = color.copy(alpha = if (long) 0.84f else 0.50f),
                    start = Offset(center.x + cos(angle) * rIn, center.y + sin(angle) * rIn * 0.82f),
                    end = Offset(center.x + cos(angle) * rOut, center.y + sin(angle) * rOut * 0.82f),
                    strokeWidth = w * (if (long) 0.011f else 0.007f),
                    cap = StrokeCap.Round
                )
            }
        }

        FaceStyle.ORB -> {
            val r = w * (0.31f + rms * 0.045f)
            val center = Offset(cx, cy - h * 0.04f)
            drawCircle(
                color = bloomColor.copy(alpha = 0.10f),
                radius = r * 1.15f,
                center = center
            )
            // Outer tilted gyro ring
            withTransform({
                rotate(degrees = (slowPhase * 180f / PI.toFloat()), pivot = center)
            }) {
                drawArc(
                    color = color.copy(alpha = 0.65f),
                    startAngle = 0f,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = Offset(center.x - r * 1.16f, center.y - r * 0.86f),
                    size = Size(r * 2.32f, r * 1.72f),
                    style = Stroke(width = w * 0.009f, cap = StrokeCap.Round)
                )
            }
            // Inner counter-rotating ring
            withTransform({
                rotate(degrees = -(slowPhase * 180f / PI.toFloat()) * 1.3f, pivot = center)
            }) {
                drawArc(
                    color = bloomColor.copy(alpha = 0.52f),
                    startAngle = 140f,
                    sweepAngle = 200f,
                    useCenter = false,
                    topLeft = Offset(center.x - r, center.y - r * 0.96f),
                    size = Size(r * 2f, r * 1.92f),
                    style = Stroke(width = w * 0.0075f, cap = StrokeCap.Round)
                )
            }
        }

        FaceStyle.CYBER -> {
            // Subtle HUD corner brackets framing the mech-visor eyes
            val bx = w * 0.41f
            val byTop = cy - h * 0.34f
            val byBot = cy + h * 0.24f
            val len = w * 0.065f
            val stroke = w * 0.0085f
            val c = color.copy(alpha = 0.62f + rms * 0.25f)
            // Top-left
            drawLine(c, Offset(cx - bx, byTop), Offset(cx - bx + len, byTop), stroke, StrokeCap.Round)
            drawLine(c, Offset(cx - bx, byTop), Offset(cx - bx, byTop + len), stroke, StrokeCap.Round)
            // Top-right
            drawLine(c, Offset(cx + bx, byTop), Offset(cx + bx - len, byTop), stroke, StrokeCap.Round)
            drawLine(c, Offset(cx + bx, byTop), Offset(cx + bx, byTop + len), stroke, StrokeCap.Round)
            // Bottom-left
            drawLine(c, Offset(cx - bx, byBot), Offset(cx - bx + len, byBot), stroke, StrokeCap.Round)
            drawLine(c, Offset(cx - bx, byBot), Offset(cx - bx, byBot - len), stroke, StrokeCap.Round)
            // Bottom-right
            drawLine(c, Offset(cx + bx, byBot), Offset(cx + bx - len, byBot), stroke, StrokeCap.Round)
            drawLine(c, Offset(cx + bx, byBot), Offset(cx + bx, byBot - len), stroke, StrokeCap.Round)
        }

        FaceStyle.GHOST -> {
            // Soft floating spirit halo silhouette
            val gw = w * 0.56f
            val ghTop = cy - h * 0.34f
            val ghBot = cy + h * 0.20f
            val sway = sin(phase.toDouble()).toFloat() * w * 0.015f
            val body = Path().apply {
                moveTo(cx - gw / 2f, cy - h * 0.04f)
                cubicTo(cx - gw / 2f, ghTop, cx + gw / 2f, ghTop, cx + gw / 2f, cy - h * 0.04f)
                lineTo(cx + gw / 2f + sway * 0.4f, ghBot)
                quadraticTo(cx + gw * 0.25f, ghBot - h * 0.06f, cx + sway, ghBot + h * 0.03f)
                quadraticTo(cx - gw * 0.25f, ghBot - h * 0.06f, cx - gw / 2f - sway * 0.4f, ghBot)
                close()
            }
            drawPath(body, color = bloomColor.copy(alpha = 0.08f))
            drawPath(
                body,
                color = color.copy(alpha = 0.38f),
                style = Stroke(width = w * 0.009f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        FaceStyle.MINIMAL -> Unit
    }
}

private fun DrawScope.drawFaceStyleForeground(
    style: FaceStyle,
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    color: Color,
    bloomColor: Color,
    phase: Float,
    state: RobotState
) {
    when (style) {
        FaceStyle.CAT -> {
            val sway = if (state == RobotState.SPEAKING || state == RobotState.LISTENING) {
                sin((phase * 2.5f).toDouble()).toFloat() * h * 0.018f
            } else 0f
            for (side in listOf(-1f, 1f)) {
                for (row in 0 until 3) {
                    val y = cy + h * (0.10f + row * 0.055f)
                    drawLine(
                        color = color.copy(alpha = 0.48f),
                        start = Offset(cx + side * w * 0.13f, y),
                        end = Offset(cx + side * w * 0.41f, y + (row - 1) * h * 0.035f + sway * (row - 1)),
                        strokeWidth = w * 0.0055f,
                        cap = StrokeCap.Round
                    )
                }
            }
            val nose = Path().apply {
                moveTo(cx - w * 0.024f, cy + h * 0.095f)
                lineTo(cx + w * 0.024f, cy + h * 0.095f)
                lineTo(cx, cy + h * 0.145f)
                close()
            }
            drawPath(nose, color = tintMix(bloomColor, Color(0xFFFFB0C8), 0.35f).copy(alpha = 0.9f))
        }

        FaceStyle.OWL -> {
            for (side in listOf(-1f, 1f)) {
                drawArc(
                    color = color.copy(alpha = 0.58f),
                    startAngle = if (side < 0) 200f else 290f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(cx + side * w * 0.225f - w * 0.15f, cy - h * 0.34f),
                    size = Size(w * 0.30f, h * 0.30f),
                    style = Stroke(width = w * 0.0085f, cap = StrokeCap.Round)
                )
            }
            val beak = Path().apply {
                moveTo(cx - w * 0.036f, cy + h * 0.08f)
                lineTo(cx + w * 0.036f, cy + h * 0.08f)
                lineTo(cx, cy + h * 0.175f)
                close()
            }
            drawPath(beak, color = Color(0xFFFFC98B).copy(alpha = 0.92f))
        }

        else -> Unit
    }
}

private fun DrawScope.drawMinimalSleepEye(
    center: Offset,
    width: Float,
    curveDepth: Float,
    tiltDeg: Float,
    color: Color,
    bloomColor: Color
) {
    withTransform({
        rotate(degrees = tiltDeg, pivot = center)
    }) {
        val path = Path().apply {
            moveTo(center.x - width * 0.42f, center.y - curveDepth * 0.25f)
            quadraticTo(
                center.x,
                center.y + curveDepth * 1.65f,
                center.x + width * 0.42f,
                center.y - curveDepth * 0.25f
            )
        }
        drawPath(
            path = path,
            color = bloomColor.copy(alpha = 0.16f),
            style = Stroke(width = width * 0.18f, cap = StrokeCap.Round)
        )
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = (width * 0.09f).coerceAtLeast(3f), cap = StrokeCap.Round)
        )
    }
}

private fun DrawScope.drawLaughingEye(
    center: Offset,
    width: Float,
    curveDepth: Float,
    tiltDeg: Float,
    color: Color,
    bloomColor: Color
) {
    withTransform({
        rotate(degrees = tiltDeg, pivot = center)
    }) {
        val path = Path().apply {
            moveTo(center.x - width * 0.42f, center.y + curveDepth * 0.55f)
            quadraticTo(
                center.x,
                center.y - curveDepth * 1.55f,
                center.x + width * 0.42f,
                center.y + curveDepth * 0.55f
            )
        }
        drawPath(
            path = path,
            color = bloomColor.copy(alpha = 0.24f),
            style = Stroke(width = width * 0.20f, cap = StrokeCap.Round)
        )
        drawPath(
            path = path,
            color = Color.White.copy(alpha = 0.96f),
            style = Stroke(width = (width * 0.105f).coerceAtLeast(3.5f), cap = StrokeCap.Round)
        )
    }
}

private fun DrawScope.drawGlossyOvalEye(
    center: Offset,
    width: Float,
    height: Float,
    tiltDeg: Float,
    color: Color,
    bloomColor: Color,
    smileAmount: Float,
    speakingBounce: Float,
    showCatchlight: Boolean
) {
    val h = height * (1f + speakingBounce * 0.045f)
    withTransform({
        rotate(degrees = tiltDeg, pivot = center)
    }) {
        // Outer velvety halo layers for OLED depth
        drawOval(
            color = bloomColor.copy(alpha = 0.11f),
            topLeft = Offset(center.x - width * 0.64f, center.y - h * 0.64f),
            size = Size(width * 1.28f, h * 1.28f)
        )
        drawOval(
            color = bloomColor.copy(alpha = 0.21f),
            topLeft = Offset(center.x - width * 0.54f, center.y - h * 0.54f),
            size = Size(width * 1.08f, h * 1.08f)
        )

        // Core soft luminous oval eye
        drawOval(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.98f),
                    color
                ),
                startY = center.y - h / 2f,
                endY = center.y + h / 2f
            ),
            topLeft = Offset(center.x - width / 2f, center.y - h / 2f),
            size = Size(width, h)
        )

        // Crisp subtle glossy catchlight gives eyes hardware-companion life
        if (showCatchlight && h > width * 0.42f) {
            drawOval(
                color = Color.White.copy(alpha = 0.68f),
                topLeft = Offset(center.x - width * 0.26f, center.y - h * 0.34f),
                size = Size(width * 0.26f, h * 0.20f)
            )
        }

        // Gentle lower cheek cutout creates an effortless Pixar-style smile
        if (smileAmount > 0.02f && h > width * 0.34f) {
            val maskOffsetY = h * (0.86f - smileAmount * 0.38f)
            drawOval(
                color = Color.Black,
                topLeft = Offset(center.x - width * 0.58f, center.y + maskOffsetY - h * 0.38f),
                size = Size(width * 1.16f, h * 0.76f)
            )
        }
    }
}

private fun DrawScope.drawCyberEye(
    center: Offset,
    width: Float,
    height: Float,
    tiltDeg: Float,
    color: Color,
    bloomColor: Color,
    phase: Float
) {
    val radius = CornerRadius(height * 0.26f, height * 0.26f)
    withTransform({
        rotate(degrees = tiltDeg * 0.75f, pivot = center)
    }) {
        drawRoundRect(
            color = bloomColor.copy(alpha = 0.16f),
            topLeft = Offset(center.x - width * 0.58f, center.y - height * 0.62f),
            size = Size(width * 1.16f, height * 1.24f),
            cornerRadius = CornerRadius(height * 0.35f, height * 0.35f)
        )
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.White.copy(alpha = 0.94f), color),
                startY = center.y - height / 2f,
                endY = center.y + height / 2f
            ),
            topLeft = Offset(center.x - width / 2f, center.y - height / 2f),
            size = Size(width, height),
            cornerRadius = radius
        )
        // Subtle animated horizontal scanline shimmer across the visor eye
        val scanT = (sin(phase.toDouble()).toFloat() + 1f) / 2f
        val scanY = center.y - height * 0.35f + scanT * height * 0.70f
        drawLine(
            color = Color.Black.copy(alpha = 0.24f),
            start = Offset(center.x - width * 0.44f, scanY),
            end = Offset(center.x + width * 0.44f, scanY),
            strokeWidth = (height * 0.09f).coerceAtLeast(2f)
        )
    }
}

private fun DrawScope.drawDualSilkWave(
    center: Offset,
    width: Float,
    amplitude: Float,
    frequency: Float,
    phase: Float,
    strokeWidth: Float,
    color: Color,
    glowColor: Color
) {
    val steps = 52
    val primary = Path()
    val harmonic = Path()
    for (i in 0..steps) {
        val u = i.toFloat() / steps
        val x = center.x - width / 2f + u * width
        val envelope = sin((u * PI).toDouble()).toFloat()
        val y1 = center.y + sin((u * PI * frequency + phase).toDouble()).toFloat() * amplitude * envelope
        val y2 = center.y + sin((u * PI * (frequency * 1.5f) - phase * 0.7f).toDouble()).toFloat() * (amplitude * 0.58f) * envelope
        if (i == 0) {
            primary.moveTo(x, y1)
            harmonic.moveTo(x, y2)
        } else {
            primary.lineTo(x, y1)
            harmonic.lineTo(x, y2)
        }
    }

    drawPath(
        path = harmonic,
        color = glowColor.copy(alpha = glowColor.alpha * 0.9f),
        style = Stroke(width = strokeWidth * 1.15f, cap = StrokeCap.Round)
    )
    drawPath(
        path = primary,
        color = glowColor,
        style = Stroke(width = strokeWidth * 3.6f, cap = StrokeCap.Round)
    )
    drawPath(
        path = primary,
        color = color,
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
    )
}

private fun DrawScope.drawCyberEqualizer(
    center: Offset,
    width: Float,
    maxHeight: Float,
    phase: Float,
    color: Color,
    bloomColor: Color,
    energy: Float
) {
    val bars = 9
    val gap = width / (bars - 1)
    val barW = (gap * 0.44f).coerceAtLeast(3f)
    for (i in 0 until bars) {
        val u = i.toFloat() / (bars - 1)
        val env = sin((u * PI).toDouble()).toFloat()
        val wave = 0.25f + 0.75f * abs(sin((phase + i * 0.85f).toDouble())).toFloat()
        val bh = (maxHeight * env * wave * energy).coerceAtLeast(barW)
        val bx = center.x - width / 2f + i * gap
        drawRoundRect(
            color = bloomColor.copy(alpha = 0.26f),
            topLeft = Offset(bx - barW * 0.9f, center.y - bh * 0.6f),
            size = Size(barW * 1.8f, bh * 1.2f),
            cornerRadius = CornerRadius(barW, barW)
        )
        drawRoundRect(
            color = color.copy(alpha = 0.92f),
            topLeft = Offset(bx - barW / 2f, center.y - bh / 2f),
            size = Size(barW, bh),
            cornerRadius = CornerRadius(barW / 2f, barW / 2f)
        )
    }
}

private fun tintMix(a: Color, b: Color, bWeight: Float): Color {
    val aw = 1f - bWeight
    return Color(
        red = a.red * aw + b.red * bWeight,
        green = a.green * aw + b.green * bWeight,
        blue = a.blue * aw + b.blue * bWeight,
        alpha = 1f
    )
}