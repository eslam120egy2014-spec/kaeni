package com.kaeni.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.service.KaeniService
import com.kaeni.assistant.ui.screens.KaeniScreen
import com.kaeni.assistant.ui.screens.SettingsScreen
import com.kaeni.assistant.ui.theme.KaeniTheme
import com.kaeni.assistant.ui.theme.parseHexColor

class MainActivity : ComponentActivity() {

    private lateinit var settingsRepo: SettingsRepository
    private var batteryExemptState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsRepo = SettingsRepository.getInstance(this)
        batteryExemptState.value = isIgnoringBatteryOptimizations()

        configureAodWindow()

        setContent {
            val settings by settingsRepo.settings.collectAsStateWithLifecycle()
            val uiState by KaeniStateHolder.uiState.collectAsStateWithLifecycle()
            val accentColor = remember(settings.accentHex) { parseHexColor(settings.accentHex) }
            val isBatteryUnrestricted by batteryExemptState

            var showSettings by rememberSaveable { mutableStateOf(false) }
            var hasMicPermission by remember { mutableStateOf(checkMicPermission()) }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                val micGranted = result[Manifest.permission.RECORD_AUDIO] ?: checkMicPermission()
                hasMicPermission = micGranted
                KaeniStateHolder.update { it.copy(hasMicPermission = micGranted) }
                if (micGranted) {
                    KaeniService.sendAction(this@MainActivity, KaeniService.ACTION_START)
                }
            }

            // Ask for permissions & start the foreground service on first launch
            LaunchedEffect(Unit) {
                val needed = mutableListOf<String>()
                if (!checkMicPermission()) {
                    needed += Manifest.permission.RECORD_AUDIO
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    needed += Manifest.permission.POST_NOTIFICATIONS
                }

                if (needed.isNotEmpty()) {
                    permissionLauncher.launch(needed.toTypedArray())
                } else {
                    hasMicPermission = true
                    KaeniService.sendAction(this@MainActivity, KaeniService.ACTION_START)
                }
            }

            // Adjust screen brightness dynamically: dim while sleeping, brighter when awake or in settings
            LaunchedEffect(uiState.robotState, settings.sleepBrightness, settings.awakeBrightness, showSettings) {
                val targetBrightness = when {
                    showSettings -> settings.awakeBrightness.coerceAtLeast(0.45f)
                    uiState.robotState == RobotState.SLEEPING -> settings.sleepBrightness
                    else -> settings.awakeBrightness
                }
                applyWindowBrightness(targetBrightness)
            }

            // Keep immersive full-screen on AOD face screen, show system bars in Settings for ease
            LaunchedEffect(showSettings) {
                setImmersiveMode(!showSettings)
            }

            KaeniTheme(accentColor = accentColor) {
                Crossfade(
                    targetState = showSettings,
                    animationSpec = tween(260),
                    label = "screen_crossfade"
                ) { inSettings ->
                    if (inSettings) {
                        SettingsScreen(
                            settings = settings,
                            uiState = uiState,
                            accentColor = accentColor,
                            isBatteryUnrestricted = isBatteryUnrestricted,
                            onUpdateSettings = { transform ->
                                settingsRepo.update(transform)
                                if (uiState.isServiceRunning) {
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_SYNC_SETTINGS
                                    )
                                }
                            },
                            onBack = { showSettings = false },
                            onTestVoice = {
                                if (hasMicPermission) {
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_TEST_TTS
                                    )
                                } else {
                                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                }
                            },
                            onClearHistory = {
                                if (uiState.isServiceRunning) {
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_CLEAR_HISTORY
                                    )
                                }
                            },
                            onToggleService = { start ->
                                if (start) {
                                    if (hasMicPermission) {
                                        KaeniService.sendAction(
                                            this@MainActivity,
                                            KaeniService.ACTION_START
                                        )
                                    } else {
                                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    }
                                } else {
                                    stopService(Intent(this@MainActivity, KaeniService::class.java))
                                }
                            },
                            onRequestBatteryExemption = {
                                requestIgnoreBatteryOptimizations()
                            }
                        )
                    } else {
                        KaeniScreen(
                            uiState = uiState,
                            settings = settings,
                            accentColor = accentColor,
                            hasMicPermission = hasMicPermission,
                            onFaceTap = {
                                if (!uiState.isServiceRunning) {
                                    KaeniService.sendAction(this@MainActivity, KaeniService.ACTION_WAKE)
                                } else if (uiState.robotState == RobotState.SLEEPING || uiState.robotState == RobotState.ERROR) {
                                    KaeniService.sendAction(this@MainActivity, KaeniService.ACTION_WAKE)
                                } else {
                                    KaeniService.sendAction(this@MainActivity, KaeniService.ACTION_SLEEP)
                                }
                            },
                            onOpenSettings = { showSettings = true },
                            onRequestMicPermission = {
                                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val micGranted = checkMicPermission()
        batteryExemptState.value = isIgnoringBatteryOptimizations()
        KaeniStateHolder.update { it.copy(hasMicPermission = micGranted) }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (isIgnoringBatteryOptimizations()) return
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun configureAodWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun setImmersiveMode(immersive: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyWindowBrightness(brightness: Float) {
        val clamped = brightness.coerceIn(0.01f, 1.0f)
        val lp = window.attributes
        if (lp.screenBrightness != clamped) {
            lp.screenBrightness = clamped
            window.attributes = lp
        }
    }

    private fun checkMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}

