package com.kaeni.assistant

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.app.NotificationManager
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
import com.kaeni.assistant.model.VoiceEngine

class MainActivity : ComponentActivity() {

    private lateinit var settingsRepo: SettingsRepository
    private var batteryExemptState = mutableStateOf(false)
    private var overlayAllowedState = mutableStateOf(false)
    private var fullScreenIntentAllowedState = mutableStateOf(false)
    // Hoisted out of composition so onResume can refresh them: the
    // mic permission and the settings screen must never go stale
    // (revoked permission shown as granted, Settings left open over
    // a secure lock after Power was pressed).
    private var micPermissionState = mutableStateOf(false)
    private var showSettingsState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsRepo = SettingsRepository.getInstance(this)
        val isRecreation = savedInstanceState != null
        micPermissionState.value = checkMicPermission()
        if (isSecureKeyguardLocked()) showSettingsState.value = false
        batteryExemptState.value = isIgnoringBatteryOptimizations()
        overlayAllowedState.value = Settings.canDrawOverlays(this)
        fullScreenIntentAllowedState.value = canUseFullScreenIntent()

        configureAodWindow()

        setContent {
            val settings by settingsRepo.settings.collectAsStateWithLifecycle()
            val uiState by KaeniStateHolder.uiState.collectAsStateWithLifecycle()
            val accentColor = remember(settings.accentHex) { parseHexColor(settings.accentHex) }
            val isBatteryUnrestricted by batteryExemptState
            val canDrawOverlays by overlayAllowedState
            val canUseFullScreenIntent by fullScreenIntentAllowedState

            var showSettings by showSettingsState
            var hasMicPermission by micPermissionState
            // What to do once the mic permission answer arrives, for
            // the explicit tap that asked for it (enroll / wake /
            // start). A bare grant must not start the service when
            // the user had deliberately stopped it.
            var pendingAfterMic by remember { mutableStateOf<(() -> Unit)?>(null) }
            var revertEnabledOnMicDenial by remember { mutableStateOf(false) }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                val micGranted = result[Manifest.permission.RECORD_AUDIO] ?: checkMicPermission()
                hasMicPermission = micGranted
                KaeniStateHolder.update { it.copy(hasMicPermission = micGranted) }
                val pending = pendingAfterMic
                pendingAfterMic = null
                if (micGranted) {
                    when {
                        pending != null -> pending()
                        // Only an already-enabled service is revived
                        // by a grant; opening the app or rotating it
                        // must never undo a deliberate stop.
                        settingsRepo.settings.value.serviceEnabledByUser ->
                            KaeniService.sendAction(
                                this@MainActivity,
                                KaeniService.ACTION_START
                            )
                    }
                } else if (revertEnabledOnMicDenial) {
                    settingsRepo.update { it.copy(serviceEnabledByUser = false) }
                }
                revertEnabledOnMicDenial = false
            }

            // Ask for permissions & start the foreground service on
            // first launch only, and only when the user has not
            // deliberately stopped Kaeni. Rotation/recreation and
            // reopening after a stop must not restart it (onResume
            // already revives an enabled service killed by MIUI).
            LaunchedEffect(Unit) {
                if (isRecreation) return@LaunchedEffect
                if (!settingsRepo.settings.value.serviceEnabledByUser) {
                    return@LaunchedEffect
                }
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

            // A wake call (either phrase, phone open or locked) always
            // lands on the face, even if Settings was open.
            LaunchedEffect(uiState.robotState) {
                if (uiState.robotState == RobotState.LISTENING) {
                    showSettings = false
                }
            }

            // Keep immersive full-screen on AOD face screen, show system bars in Settings for ease
            LaunchedEffect(showSettings) {
                setImmersiveMode(!showSettings)
            }

            // Keep screen on in desk mode OR while actively talking/listening/thinking
            // so the screen doesn't time out mid-answer over the lock screen.
            val isInteracting = uiState.robotState == RobotState.LISTENING ||
                uiState.robotState == RobotState.THINKING ||
                uiState.robotState == RobotState.SPEAKING
            LaunchedEffect(settings.deskModeEnabled, settings.serviceEnabledByUser, isInteracting) {
                applyKeepScreenOn(
                    isInteracting || (settings.deskModeEnabled && settings.serviceEnabledByUser)
                )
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
                            canDrawOverlays = canDrawOverlays,
                            canUseFullScreenIntent = canUseFullScreenIntent,
                            onUpdateSettings = { transform ->
                                // A secret-encryption failure must not
                                // crash Settings while typing a key.
                                val before = settingsRepo.settings.value
                                runCatching { settingsRepo.update(transform) }
                                val after = settingsRepo.settings.value
                                val wantsService = after.serviceEnabledByUser &&
                                    (after.wakeWordEnabled || after.deskModeEnabled) &&
                                    (!before.wakeWordEnabled || !before.deskModeEnabled ||
                                        after.wakeWordEnabled != before.wakeWordEnabled ||
                                        after.deskModeEnabled != before.deskModeEnabled)
                                if (wantsService && !uiState.isServiceRunning &&
                                    hasMicPermission
                                ) {
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_START
                                    )
                                } else if (uiState.isServiceRunning) {
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_SYNC_SETTINGS
                                    )
                                }
                            },
                            onBack = { showSettings = false },
                            onTestVoice = { engine: VoiceEngine ->
                                // A voice test speaks; it does not
                                // need the mic, so it must not trigger
                                // a mic-permission request (whose grant
                                // then started the whole service).
                                KaeniService.sendAction(
                                    this@MainActivity,
                                    KaeniService.ACTION_TEST_TTS,
                                    voiceEngine = engine
                                )
                            },
                            onDownloadOfflineVoice = {
                                KaeniService.sendAction(
                                    this@MainActivity,
                                    KaeniService.ACTION_DOWNLOAD_OFFLINE_VOICE
                                )
                            },
                            onDeleteOfflineVoice = {
                                KaeniService.sendAction(
                                    this@MainActivity,
                                    KaeniService.ACTION_DELETE_OFFLINE_VOICE
                                )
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
                                // Remember the user's explicit choice so a
                                // MIUI background kill can be told apart
                                // from a deliberate stop.
                                settingsRepo.update { it.copy(serviceEnabledByUser = start) }
                                if (start) {
                                    if (hasMicPermission) {
                                        KaeniService.sendAction(
                                            this@MainActivity,
                                            KaeniService.ACTION_START
                                        )
                                    } else {
                                        revertEnabledOnMicDenial = true
                                        pendingAfterMic = {
                                            KaeniService.sendAction(
                                                this@MainActivity,
                                                KaeniService.ACTION_START
                                            )
                                        }
                                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    }
                                } else {
                                    stopService(Intent(this@MainActivity, KaeniService::class.java))
                                }
                            },
                            onRequestBatteryExemption = {
                                requestIgnoreBatteryOptimizations()
                            },
                            onRequestOverlayPermission = {
                                requestOverlayPermission()
                            },
                            onOpenAppSettings = {
                                openAppSettings()
                            },
                            onRequestFullScreenIntent = {
                                requestFullScreenIntentPermission()
                            },
                            onEnrollWakeWord = { phrase ->
                                val enroll = {
                                    settingsRepo.update {
                                        it.copy(
                                            wakeWordEnabled = true,
                                            serviceEnabledByUser = true
                                        )
                                    }
                                    KaeniService.sendAction(
                                        this@MainActivity,
                                        KaeniService.ACTION_ENROLL_WAKE_WORD,
                                        phrase
                                    )
                                }
                                if (hasMicPermission) {
                                    enroll()
                                } else {
                                    pendingAfterMic = enroll
                                    permissionLauncher.launch(
                                        arrayOf(Manifest.permission.RECORD_AUDIO)
                                    )
                                }
                            },
                            onClearWakeTemplates = { phrase ->
                                KaeniService.sendAction(
                                    this@MainActivity,
                                    KaeniService.ACTION_CLEAR_WAKE_TEMPLATES,
                                    phrase
                                )
                            }
                        )
                    } else {
                        KaeniScreen(
                            uiState = uiState,
                            settings = settings,
                            accentColor = accentColor,
                            hasMicPermission = hasMicPermission,
                            onFaceTap = {
                                when {
                                    !hasMicPermission -> {
                                        // Explicit tap = explicit enable,
                                        // but wake listening needs the
                                        // mic: ask first, wake on grant,
                                        // stay stopped on denial.
                                        val wasEnabled =
                                            settingsRepo.settings.value.serviceEnabledByUser
                                        settingsRepo.update {
                                            it.copy(serviceEnabledByUser = true)
                                        }
                                        revertEnabledOnMicDenial = !wasEnabled
                                        pendingAfterMic = {
                                            KaeniService.sendAction(
                                                this@MainActivity,
                                                KaeniService.ACTION_WAKE
                                            )
                                        }
                                        permissionLauncher.launch(
                                            arrayOf(Manifest.permission.RECORD_AUDIO)
                                        )
                                    }
                                    !uiState.isServiceRunning -> {
                                        settingsRepo.update {
                                            it.copy(serviceEnabledByUser = true)
                                        }
                                        KaeniService.sendAction(
                                            this@MainActivity,
                                            KaeniService.ACTION_WAKE
                                        )
                                    }
                                    uiState.robotState == RobotState.SLEEPING ||
                                        uiState.robotState == RobotState.ERROR ->
                                        KaeniService.sendAction(
                                            this@MainActivity,
                                            KaeniService.ACTION_WAKE
                                        )
                                    else ->
                                        KaeniService.sendAction(
                                            this@MainActivity,
                                            KaeniService.ACTION_SLEEP
                                        )
                                }
                            },
                            onOpenSettings = {
                                // Settings hold API keys: never show
                                // them over a secure lock. Ask Android
                                // to dismiss the keyguard (PIN prompt)
                                // and open Settings only on success.
                                if (isSecureKeyguardLocked()) {
                                    requestKeyguardDismiss { showSettings = true }
                                } else {
                                    showSettings = true
                                }
                            },
                            onRequestMicPermission = {
                                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Relaunched over the lock by wake word / desk mode / full-screen intent.
        KaeniService.cancelWakeNotification(this)
        if (isSecureKeyguardLocked()) showSettingsState.value = false
        configureAodWindow()
        dismissKeyguardIfNotSecure()
    }

    override fun onStop() {
        // Hide Settings immediately when locking so API keys never flash
        // for even one frame when the face reappears over a secure lock.
        if (isSecureKeyguardLocked()) {
            showSettingsState.value = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        KaeniService.cancelWakeNotification(this)
        val micGranted = checkMicPermission()
        val micPermissionChanged =
            KaeniStateHolder.uiState.value.hasMicPermission != micGranted
        micPermissionState.value = micGranted
        if (isSecureKeyguardLocked()) showSettingsState.value = false
        configureAodWindow()
        batteryExemptState.value = isIgnoringBatteryOptimizations()
        overlayAllowedState.value = Settings.canDrawOverlays(this)
        fullScreenIntentAllowedState.value = canUseFullScreenIntent()
        KaeniStateHolder.update { it.copy(hasMicPermission = micGranted) }
        dismissKeyguardIfNotSecure()
        // MIUI/HyperOS may have killed the foreground service while the
        // phone was locked. If the user never stopped it deliberately,
        // revive it as soon as Kaeni is back in front.
        if (micGranted &&
            settingsRepo.settings.value.serviceEnabledByUser &&
            !KaeniStateHolder.uiState.value.isServiceRunning
        ) {
            KaeniService.sendAction(this, KaeniService.ACTION_START)
        } else if (micPermissionChanged &&
            KaeniStateHolder.uiState.value.isServiceRunning
        ) {
            // Permission may have been revoked/granted in system
            // Settings while we were away: let the service re-sync
            // (it stops mic listening itself when revoked). Only
            // when already running, so this never creates it.
            KaeniService.sendAction(this, KaeniService.ACTION_SYNC_SETTINGS)
        }
    }

    private fun isSecureKeyguardLocked(): Boolean = try {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        keyguard.isKeyguardLocked && keyguard.isKeyguardSecure
    } catch (_: Exception) {
        false
    }

    private fun requestKeyguardDismiss(onDismissed: () -> Unit) {
        try {
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            keyguard.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        onDismissed()
                    }
                }
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Kaeni already shows over the lock screen (showWhenLocked). If the
     * lock is just a swipe (no PIN/pattern), dismiss it so taps on the
     * face work immediately. With a secure lock we never prompt for the
     * PIN just to talk to the robot — the face stays usable over it.
     */
    private fun dismissKeyguardIfNotSecure() {
        try {
            val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            if (keyguard.isKeyguardLocked && !keyguard.isKeyguardSecure) {
                keyguard.requestDismissKeyguard(this, null)
            }
        } catch (_: Exception) {
        }
    }

    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) return
        try {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Exception) {
            }
        }
    }

    /** App info page: on Xiaomi this is where Autostart and
     *  Battery → No restrictions live. */
    private fun openAppSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    /**
     * Android 14+ only auto-grants USE_FULL_SCREEN_INTENT to calling and
     * alarm apps; everyone else must be allowed by the user in Settings.
     * Without it, desk mode relies on the overlay-permission launch path.
     */
    private fun canUseFullScreenIntent(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        return try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.canUseFullScreenIntent()
        } catch (_: Exception) {
            false
        }
    }

    private fun requestFullScreenIntentPermission() {
        if (canUseFullScreenIntent()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            openAppSettings()
        }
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

    private fun applyKeepScreenOn(keep: Boolean) {
        if (keep) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun configureAodWindow() {
        val s = settingsRepo.settings.value
        val state = KaeniStateHolder.uiState.value.robotState
        val isInteracting = state == RobotState.LISTENING ||
            state == RobotState.THINKING ||
            state == RobotState.SPEAKING
        applyKeepScreenOn(isInteracting || (s.deskModeEnabled && s.serviceEnabledByUser))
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