package com.kaeni.assistant.ui.components

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.ui.theme.ErrorAmber
import com.kaeni.assistant.ui.theme.SoftBlueBloom
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import java.util.Calendar
import kotlin.random.Random

/**
 * Minimalist EVE-inspired Canvas robot face for Kaeni.
 * Floating luminous oval eyes with subtle inward slant on pure OLED black,
 * serene curved sleeping eyelids, and a delicate silk sine-wave voice line.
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
    circadianNightTint: Boolean = false
) {
    // Gentle warm amber shift late at night (00:00-05:30) on OLED,
    // and a soft pink tint for the love mood.
    val nightHour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val baseAccent = when {
        mood == RobotMood.LOVE -> tintMix(accentColor, Color(0xFFFF9EBB), 0.55f)
        circadianNightTint && nightHour in 0..5 ->
            tintMix(accentColor, Color(0xFFFFC98B), 0.45f)
        else -> accentColor
    }
    val moodEyeScale = when (mood) {
        RobotMood.HAPPY, RobotMood.LAUGHING, RobotMood.LOVE -> 0.82f
        RobotMood.SURPRISED -> 1.22f
        RobotMood.CURIOUS -> 1.08f
        RobotMood.FOCUSED, RobotMood.PROUD -> 0.92f
        RobotMood.SAD -> 0.72f
        RobotMood.SLEEPY -> 0.45f
        else -> 1f
    }
    val moodSlantOffset = when (mood) {
        RobotMood.SAD -> -10f
        RobotMood.FOCUSED -> 5f
        RobotMood.CURIOUS -> -4f
        RobotMood.PROUD -> 3f
        else -> 0f
    }
    val infinite = rememberInfiniteTransition(label = "kaeni_minimal_loop")

    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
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
                RobotState.ERROR -> 4500L
            }
            delay(waitMs)
            blinkTarget = if (state == RobotState.SLEEPING) 0.55f else 0.08f
            delay(if (state == RobotState.SLEEPING) 420L else 135L)
            blinkTarget = 1f
            if (state != RobotState.SLEEPING && Random.nextInt(5) == 0) {
                delay(180L)
                blinkTarget = 0.10f
                delay(115L)
                blinkTarget = 1f
            }
        }
    }

    val blink by animateFloatAsState(
        targetValue = blinkTarget,
        animationSpec = tween(
            durationMillis = if (state == RobotState.SLEEPING) 360 else 95,
            easing = FastOutSlowInEasing
        ),
        label = "blink"
    )

    val eyeColor by animateColorAsState(
        targetValue = when (state) {
            RobotState.SLEEPING -> baseAccent.copy(alpha = 0.44f)
            RobotState.LISTENING -> baseAccent
            RobotState.THINKING -> baseAccent.copy(alpha = 0.90f)
            RobotState.SPEAKING -> baseAccent
            RobotState.ERROR -> ErrorAmber
        },
        animationSpec = tween(550),
        label = "eyeColor"
    )

    val bloomColor by animateColorAsState(
        targetValue = when (state) {
            RobotState.ERROR -> ErrorAmber
            else -> tintMix(baseAccent, SoftBlueBloom, 0.45f)
        },
        animationSpec = tween(550),
        label = "bloomColor"
    )

    val glowAlpha by animateFloatAsState(
        targetValue = when (state) {
            RobotState.SLEEPING -> 0.05f
            RobotState.LISTENING -> 0.16f
            RobotState.THINKING -> 0.11f
            RobotState.SPEAKING -> 0.18f
            RobotState.ERROR -> 0.13f
        },
        animationSpec = tween(650),
        label = "glowAlpha"
    )

    val eyeOpenScale by animateFloatAsState(
        targetValue = moodEyeScale * when (state) {
            RobotState.SLEEPING -> 0.24f
            RobotState.LISTENING -> 1.08f
            RobotState.THINKING -> 0.78f
            RobotState.SPEAKING -> 0.95f
            RobotState.ERROR -> 0.66f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "eyeOpenScale"
    )

    val smileAmount by animateFloatAsState(
        targetValue = if (state == RobotState.SPEAKING || mood == RobotMood.HAPPY ||
            mood == RobotMood.LAUGHING || mood == RobotMood.LOVE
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
            RobotState.ERROR -> -9f
        },
        animationSpec = tween(420),
        label = "slant"
    )

    val smoothRms by animateFloatAsState(
        targetValue = rmsLevel.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 85),
        label = "rms"
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.55f)
    ) {
        val w = size.width
        val h = size.height
        val floatY = when (state) {
            RobotState.SLEEPING -> (breath - 0.5f) * h * 0.045f
            RobotState.LISTENING -> (breath - 0.5f) * h * 0.025f - smoothRms * h * 0.015f
            RobotState.THINKING -> (breath - 0.5f) * h * 0.02f
            RobotState.SPEAKING -> sin((phase * 2.5f).toDouble()).toFloat() * h * 0.018f
            RobotState.ERROR -> 0f
        }

        val cx = w / 2f
        val cy = h / 2f + floatY

        val driftX = when (state) {
            RobotState.THINKING -> sin(phase.toDouble()).toFloat() * w * 0.055f
            RobotState.LISTENING -> cos((phase * 0.5f).toDouble()).toFloat() * w * 0.010f
            RobotState.SPEAKING -> sin((phase * 0.8f).toDouble()).toFloat() * w * 0.010f
            else -> 0f
        }
        val driftY = when (state) {
            RobotState.THINKING -> -h * 0.022f
            RobotState.SLEEPING -> h * 0.02f
            else -> 0f
        }

        // Pomodoro focus ring: razor-thin arc around the face,
        // only while a focus/break session is running.
        if (focusActive) {
            val ringRadius = w * 0.465f
            drawArc(
                color = baseAccent.copy(alpha = 0.14f),
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(cx - ringRadius, cy - ringRadius),
                size = Size(ringRadius * 2f, ringRadius * 2f),
                style = Stroke(width = w * 0.006f, cap = StrokeCap.Round)
            )
            drawArc(
                color = (if (focusIsBreak) Color(0xFF9BE8C3) else baseAccent)
                    .copy(alpha = 0.85f),
                startAngle = -90f,
                sweepAngle = 360f * focusProgress.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(cx - ringRadius, cy - ringRadius),
                size = Size(ringRadius * 2f, ringRadius * 2f),
                style = Stroke(width = w * 0.006f, cap = StrokeCap.Round)
            )
        }

        // 1. Ultra-soft velvety OLED halo (no hard visor box!)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    bloomColor.copy(alpha = glowAlpha + if (state == RobotState.LISTENING) smoothRms * 0.07f else 0f),
                    Color.Transparent
                ),
                center = Offset(cx, cy - h * 0.04f),
                radius = w * 0.44f
            ),
            radius = w * 0.44f,
            center = Offset(cx, cy - h * 0.04f)
        )

        // 2. Minimalist glowing oval eyes with iconic gentle inward slant
        val eyeSpacing = w * 0.225f
        val eyeWidth = w * 0.205f
        val baseEyeHeight = h * 0.34f
        val eyeCenterY = cy - h * 0.08f + driftY
        val rmsBoost = if (state == RobotState.LISTENING) 1f + smoothRms * 0.09f else 1f

        val leftCenter = Offset(cx - eyeSpacing + driftX, eyeCenterY)
        val rightCenter = Offset(cx + eyeSpacing + driftX, eyeCenterY)

        if (state == RobotState.SLEEPING) {
            drawMinimalSleepEye(
                center = leftCenter,
                width = eyeWidth * 0.96f,
                curveDepth = baseEyeHeight * 0.14f * (0.85f + 0.15f * breath) * blink,
                tiltDeg = slantDegrees,
                color = eyeColor,
                bloomColor = bloomColor
            )
            drawMinimalSleepEye(
                center = rightCenter,
                width = eyeWidth * 0.96f,
                curveDepth = baseEyeHeight * 0.14f * (0.85f + 0.15f * breath) * blink,
                tiltDeg = -slantDegrees,
                color = eyeColor,
                bloomColor = bloomColor
            )
        } else {
            val activeH = (baseEyeHeight * eyeOpenScale * blink * rmsBoost).coerceAtLeast(eyeWidth * 0.10f)
            val rightActiveH = if (mood == RobotMood.WINKING) {
                (activeH * 0.12f).coerceAtLeast(eyeWidth * 0.08f)
            } else {
                activeH
            }
            drawMinimalOvalEye(
                center = leftCenter,
                width = eyeWidth,
                height = activeH,
                tiltDeg = slantDegrees,
                color = eyeColor,
                bloomColor = bloomColor,
                smileAmount = smileAmount,
                speakingBounce = if (state == RobotState.SPEAKING) abs(sin((phase * 4f).toDouble())).toFloat() else 0f
            )
            drawMinimalOvalEye(
                center = rightCenter,
                width = eyeWidth,
                height = rightActiveH,
                tiltDeg = -slantDegrees,
                color = eyeColor,
                bloomColor = bloomColor,
                smileAmount = smileAmount,
                speakingBounce = if (state == RobotState.SPEAKING) abs(sin((phase * 4f).toDouble())).toFloat() else 0f
            )
        }

        // 3. Hairline silk wave / thinking glider below eyes (zero chunky bars!)
        val lineY = cy + h * 0.25f
        when (state) {
            RobotState.SLEEPING -> {
                // Barely-there calm breath dot
                val dotAlpha = 0.12f + breath * 0.10f
                drawCircle(
                    color = eyeColor.copy(alpha = dotAlpha),
                    radius = w * 0.008f,
                    center = Offset(cx, lineY)
                )
            }

            RobotState.LISTENING -> {
                drawSilkWave(
                    center = Offset(cx, lineY),
                    width = w * 0.34f,
                    amplitude = h * (0.022f + smoothRms * 0.055f),
                    frequency = 3.2f,
                    phase = phase * 2.2f,
                    strokeWidth = w * 0.0075f,
                    color = bloomColor.copy(alpha = 0.72f + smoothRms * 0.25f),
                    glowColor = bloomColor.copy(alpha = 0.22f)
                )
            }

            RobotState.SPEAKING -> {
                val syllable = 0.45f + 0.55f * abs(sin((phase * 3.8f).toDouble())).toFloat()
                drawSilkWave(
                    center = Offset(cx, lineY),
                    width = w * 0.40f,
                    amplitude = h * (0.030f + syllable * 0.048f),
                    frequency = 3.8f,
                    phase = phase * 5.0f,
                    strokeWidth = w * 0.0085f,
                    color = eyeColor.copy(alpha = 0.90f),
                    glowColor = bloomColor.copy(alpha = 0.26f)
                )
            }

            RobotState.THINKING -> {
                // Subtle hairline track with a smooth gliding luminous bead
                val trackW = w * 0.24f
                drawLine(
                    color = eyeColor.copy(alpha = 0.16f),
                    start = Offset(cx - trackW / 2f, lineY),
                    end = Offset(cx + trackW / 2f, lineY),
                    strokeWidth = w * 0.006f,
                    cap = StrokeCap.Round
                )
                val t = (sin((phase * 1.4f).toDouble()).toFloat() + 1f) / 2f
                val beadX = cx - trackW / 2f + t * trackW
                drawCircle(
                    color = bloomColor.copy(alpha = 0.28f),
                    radius = w * 0.028f,
                    center = Offset(beadX, lineY)
                )
                drawCircle(
                    color = eyeColor.copy(alpha = 0.92f),
                    radius = w * 0.011f,
                    center = Offset(beadX, lineY)
                )
            }

            RobotState.ERROR -> {
                val lineW = w * 0.16f
                drawLine(
                    color = ErrorAmber.copy(alpha = 0.65f),
                    start = Offset(cx - lineW / 2f, lineY),
                    end = Offset(cx + lineW / 2f, lineY),
                    strokeWidth = w * 0.008f,
                    cap = StrokeCap.Round
                )
            }
        }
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
        // Soft diffused bloom behind eyelid
        drawPath(
            path = path,
            color = bloomColor.copy(alpha = 0.14f),
            style = Stroke(width = width * 0.16f, cap = StrokeCap.Round)
        )
        // Serene thin eyelid arc
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = (width * 0.088f).coerceAtLeast(3f), cap = StrokeCap.Round)
        )
    }
}

private fun DrawScope.drawMinimalOvalEye(
    center: Offset,
    width: Float,
    height: Float,
    tiltDeg: Float,
    color: Color,
    bloomColor: Color,
    smileAmount: Float,
    speakingBounce: Float
) {
    val h = height * (1f + speakingBounce * 0.04f)
    withTransform({
        rotate(degrees = tiltDeg, pivot = center)
    }) {
        // Outer velvety halo layers for OLED depth
        drawOval(
            color = bloomColor.copy(alpha = 0.11f),
            topLeft = Offset(center.x - width * 0.62f, center.y - h * 0.62f),
            size = Size(width * 1.24f, h * 1.24f)
        )
        drawOval(
            color = bloomColor.copy(alpha = 0.19f),
            topLeft = Offset(center.x - width * 0.54f, center.y - h * 0.54f),
            size = Size(width * 1.08f, h * 1.08f)
        )

        // Core soft luminous oval eye
        drawOval(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.96f),
                    color
                ),
                startY = center.y - h / 2f,
                endY = center.y + h / 2f
            ),
            topLeft = Offset(center.x - width / 2f, center.y - h / 2f),
            size = Size(width, h)
        )

        // Gentle lower cheek cutout creates an effortless Pixar-style smile when speaking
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

private fun DrawScope.drawSilkWave(
    center: Offset,
    width: Float,
    amplitude: Float,
    frequency: Float,
    phase: Float,
    strokeWidth: Float,
    color: Color,
    glowColor: Color
) {
    val steps = 48
    val path = Path()
    for (i in 0..steps) {
        val u = i.toFloat() / steps
        val x = center.x - width / 2f + u * width
        val envelope = sin((u * PI).toDouble()).toFloat()
        val y = center.y + sin((u * PI * frequency + phase).toDouble()).toFloat() * amplitude * envelope
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }

    drawPath(
        path = path,
        color = glowColor,
        style = Stroke(width = strokeWidth * 3.4f, cap = StrokeCap.Round)
    )
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
    )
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

