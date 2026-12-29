package com.kaeni.assistant.service

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaPlayer
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kaeni.assistant.KaeniApp
import com.kaeni.assistant.MainActivity
import com.kaeni.assistant.R
import com.kaeni.assistant.actions.ActionResult
import com.kaeni.assistant.actions.PhoneAction
import com.kaeni.assistant.actions.PhoneActionExecutor
import com.kaeni.assistant.ai.AiClient
import com.kaeni.assistant.ai.AiResult
import com.kaeni.assistant.ai.FocusManager
import com.kaeni.assistant.ai.LocalReplies
import com.kaeni.assistant.ai.GeminiVision
import com.kaeni.assistant.ai.MasryBrain
import com.kaeni.assistant.ai.NoKeyRouting
import com.kaeni.assistant.ai.OfflineBrain
import com.kaeni.assistant.data.WeatherPrayer
import com.kaeni.assistant.speech.OfflineStt
import com.kaeni.assistant.vision.CameraCapture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.HabitStore
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.model.ChatMessage
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.util.ArabicText
import com.kaeni.assistant.wake.WakePhrase
import com.kaeni.assistant.wake.WakeWordEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * Foreground Service keeping Kaeni alive even while the phone is locked:
 * - On-device wake-word engine (wake/WakeWordEngine) listening for
 *   «يا كائني» plus one user-chosen phrase (plus optional negative samples)
 * - Android SpeechRecognizer (ar-EG) for command listening after waking
 * - Sentence-by-sentence streaming offline Egyptian voice with real RMS lip-sync
 * - Live Desk Focus / Pomodoro ticker & emotional mood state
 */
class KaeniService : Service(), TextToSpeech.OnInitListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var settingsRepo: SettingsRepository
    private lateinit var powerManager: PowerManager
    private lateinit var audioManager: AudioManager
    @Volatile private var micBusyByOther = false
    private var micRecheckRunnable: Runnable? = null
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val otherRecording = configs.any { cfg ->
                runCatching {
                    AudioRecordingConfiguration::class.java.getMethod("getClientUid")
                        .invoke(cfg) as? Int
                }.getOrNull()?.let { it != android.os.Process.myUid() } ?: false
            }
            if (otherRecording != micBusyByOther) {
                micBusyByOther = otherRecording
                mainHandler.post {
                    if (isDestroyed) return@post
                    if (micBusyByOther) {
                        wakeEngine?.stop()
                        if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                            stopRecognitionInternal()
                        }
                        KaeniStateHolder.update { it.copy(isWakeListening = false) }
                    } else {
                        maybeScheduleWakeWord()
                    }
                }
            }
        }
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private var hearingFallbackTried = false
    private var wakeEngine: WakeWordEngine? = null
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var rmsAnimJob: Job? = null
    private var focusTickerJob: Job? = null
    private var isTtsReady = false
    private var isDestroyed = false

    private var activeAiJob: Job? = null
    private var activeTtsJob: Job? = null
    private var pendingSleepRunnable: Runnable? = null
    private var wakeRetryRunnable: Runnable? = null
    private var currentRecognitionMode: RecognitionMode = RecognitionMode.NONE
    private var consecutiveWakeFailures = 0

    // Held only during active listening/thinking/speaking
    private var interactionWakeLock: PowerManager.WakeLock? = null
    // Held while wake-word mode is enabled so CPU doesn't sleep when the phone is locked
    private var wakeWordCpuLock: PowerManager.WakeLock? = null
    // Brief screen wakeup lock when called while screen is completely off
    private var screenWakeLock: PowerManager.WakeLock? = null

    private val conversationHistory = ArrayDeque<ChatMessage>()
    private var lastInteractionTimeMs = 0L
    // Duplicate-utterance guard (normalized)
    private var lastUtteranceNorm = ""
    private var lastUtteranceAtMs = 0L

    // Desk-mode relaunch bookkeeping
    private var lastDeskRelaunchMs = 0L
    private var deskRelaunchSuppressedUntilMs = 0L
    private var deskRelaunchRunnable: Runnable? = null

    // Morning greeting / internal reminders / offline brain state.
    private var morningGreetingRunnable: Runnable? = null
    private var awaitingMorningAnswerUntilMs = 0L
    private var pendingAfterSpeech: (() -> Unit)? = null
    private var offlineBrainDownloadJob: Job? = null
    private var lastAutoFollowUpAtMs = 0L

    /**
     * Why the face never appeared over the lock before: showWhenLocked /
     * turnScreenOn only apply when the activity is already in front or
     * being launched — pressing Power just turns the screen off and
     * nothing relaunched Kaeni. And the wake word could not save it:
     * SpeechRecognizer (Google recognition service) does not run with
     * the screen off on most phones, it errors or dies silently.
     *
     * Desk mode fixes both by never letting the phone really lock:
     * the face stays in front (screen on, dim). If Power is pressed
     * anyway, SCREEN_OFF brings the face straight back over the lock
     * via full-screen intent + direct launch (overlay exemption).
     * Pressing Power again within a few seconds means the user really
     * wants it locked, so we back off for a while.
     */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isDestroyed) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    HabitStore.recordScreenOff()
                    morningGreetingRunnable?.let { mainHandler.removeCallbacks(it) }
                    morningGreetingRunnable = null
                    val s = settingsRepo.settings.value
                    if (s.deskModeEnabled && s.serviceEnabledByUser) {
                        scheduleDeskRelaunch()
                    } else {
                        // Screen off, no desk mode: Google's recognizer
                        // cannot hear, so stop THAT loop — but the
                        // on-device wake engine keeps listening for
                        // «يا كائني» exactly as designed.
                        if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                            stopRecognitionInternal()
                        }
                        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                        wakeRetryRunnable = null
                        maybeScheduleWakeWord()
                    }
                    syncWakeWordCpuLock()
                }
                Intent.ACTION_SCREEN_ON -> {
                    syncWakeWordCpuLock()
                    if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
                        if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                            stopRecognitionInternal()
                        }
                        maybeScheduleWakeWord()
                    }
                    // No lock screen: screen-on after a long sleep is
                    // the first pickup. With a lock, USER_PRESENT
                    // below is the real pickup and the once-per-day
                    // guard prevents a double greeting.
                    val gapMs = System.currentTimeMillis() - HabitStore.lastScreenOffMs()
                    maybeScheduleMorningGreeting(gapMs, HabitStore.lastUnlockMs())
                }
                Intent.ACTION_USER_PRESENT -> {
                    syncWakeWordCpuLock()
                    if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
                        if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                            stopRecognitionInternal()
                        }
                        maybeScheduleWakeWord()
                    }
                    val previousUnlockMs = HabitStore.lastUnlockMs()
                    val gapMs = HabitStore.recordUnlock()
                    maybeScheduleMorningGreeting(gapMs, previousUnlockMs)
                }
            }
        }
    }

    private fun scheduleDeskRelaunch() {
        val now = System.currentTimeMillis()
        if (now < deskRelaunchSuppressedUntilMs) return
        if (now - lastDeskRelaunchMs < DESK_RELAUNCH_ESCAPE_WINDOW_MS) {
            // Second Power press right after we came back: the user
            // really wants the phone locked. Respect it for a while;
            // desk mode resumes next time the screen turns on / the
            // suppression expires.
            deskRelaunchSuppressedUntilMs = now + DESK_RELAUNCH_SUPPRESS_MS
            deskRelaunchRunnable?.let { mainHandler.removeCallbacks(it) }
            deskRelaunchRunnable = null
            return
        }
        deskRelaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            deskRelaunchRunnable = null
            if (isDestroyed) return@Runnable
            val s = settingsRepo.settings.value
            if (!s.deskModeEnabled || !s.serviceEnabledByUser) return@Runnable
            if (powerManager.isInteractive) return@Runnable
            lastDeskRelaunchMs = System.currentTimeMillis()
            relaunchFaceOverLock()
        }
        deskRelaunchRunnable = r
        mainHandler.postDelayed(r, DESK_RELAUNCH_DELAY_MS)
    }

    /** Bring the face back over the lock screen and turn the screen on. */
    private fun relaunchFaceOverLock() {
        try {
            if (screenWakeLock == null) {
                @Suppress("DEPRECATION")
                screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "kaeni:screen_wake"
                ).apply { setReferenceCounted(false) }
            }
            screenWakeLock?.acquire(15_000L)
        } catch (_: Exception) {
        }
        // Direct launch: allowed from the background because the overlay
        // permission (SYSTEM_ALERT_WINDOW) exempts us from Android 10+
        // background-activity-launch restrictions.
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(launch)
        } catch (_: Exception) {
        }
        // Belt and braces: full-screen-intent notification on the HIGH
        // channel (needs the Android 14+ user grant; harmless if denied).
        updateNotification(
            KaeniStateHolder.uiState.value.robotState,
            fullScreenWake = true
        )
        // Screen is coming back on: restart the wake-word loop so a
        // call or a tap wakes him. SCREEN_ON will also fire, but do
        // not depend on it alone (MIUI sometimes swallows it).
        if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            maybeScheduleWakeWord()
        }
    }

    private enum class RecognitionMode {
        NONE,
        COMMAND,
        WAKE_WORD
    }

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository.getInstance(this)
        powerManager = getSystemService(POWER_SERVICE) as PowerManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        try {
            audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler)
        } catch (_: Exception) {
        }
        // The Microsoft Edge voice was removed completely: delete its
        // cached sentences from old installs so nothing of it remains.
        try {
            cacheDir.listFiles { f -> f.name.startsWith("edge_tts_") }
                ?.forEach { it.delete() }
        } catch (_: Exception) {
        }
        AssistantPrefs.init(this)
        MemoryStore.init(this)
        HabitStore.init(this)
        ReminderStore.init(this)
        QuickNotesStore.init(this)
        FocusManager.init(this)
        ReminderStore.rescheduleAll()
        setupWakeLocks()
        initTts()
        refreshOfflineVoiceStatus()
        refreshOfflineBrainStatus()
        observeSettings()
        startForegroundSafe()
        KaeniStateHolder.update {
            it.copy(
                isServiceRunning = true,
                hasMicPermission = hasMicPermission()
            )
        }
        syncWakeWordCpuLock()
        publishWakeCounts()
        maybeScheduleWakeWord()
        syncFocusTicker()
        try {
            registerReceiver(screenStateReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()
        when (intent?.action) {
            ACTION_WAKE -> wakeAndListen()
            ACTION_SLEEP -> goToSleep(clearError = true)
            ACTION_STOP -> {
                settingsRepo.update { it.copy(serviceEnabledByUser = false) }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_TTS -> speakTestPhrase(
                intent.getStringExtra(EXTRA_VOICE_ENGINE)
                    ?.let { name -> VoiceEngine.entries.firstOrNull { it.name == name } }
            )
            ACTION_DOWNLOAD_OFFLINE_VOICE -> downloadOfflineVoice()
            ACTION_DELETE_OFFLINE_VOICE -> deleteOfflineVoice()
            ACTION_CLEAR_HISTORY -> conversationHistory.clear()
            ACTION_SYNC_SETTINGS -> {
                syncWakeWordCpuLock()
                // Counts shown in Settings must come from the templates
                // actually stored on disk, refreshed on every sync.
                wakeEngine().reloadTemplates()
                publishWakeCounts()
                maybeScheduleWakeWord()
            }
            ACTION_ENROLL_WAKE_WORD -> enrollWakeWordSample(phraseFromIntent(intent))
            ACTION_CLEAR_WAKE_TEMPLATES -> clearWakeTemplates(phraseFromIntent(intent))
            ACTION_ENROLL_NEGATIVE_WAKE -> enrollNegativeWakeSample()
            ACTION_CLEAR_NEGATIVE_WAKE -> clearNegativeWakeSamples()
            ACTION_REMINDER -> speakReminder(
                intent.getStringExtra(EXTRA_REMINDER_TEXT).orEmpty()
            )
            ACTION_DOWNLOAD_OFFLINE_BRAIN -> downloadOfflineBrain()
            ACTION_DELETE_OFFLINE_BRAIN -> deleteOfflineBrain()
            ACTION_TEST_OFFLINE_BRAIN -> testOfflineBrain()
            ACTION_TEST_NO_KEY -> testNoKeyMode()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Swiping Kaeni away from Recents on MIUI/HyperOS kills the process
     * despite the foreground service. If the user never stopped Kaeni
     * deliberately, bring the service back a second later. Starting a
     * foreground service from the background is allowed here because the
     * battery exemption / overlay permission (Settings → «التشغيل
     * والموبايل مقفول») exempt the app from that restriction; without
     * them the restart may be refused and Kaeni revives on next open.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!isDestroyed && settingsRepo.settings.value.serviceEnabledByUser) {
            try {
                val restartIntent = Intent(this, KaeniService::class.java)
                    .setAction(ACTION_START)
                val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(
                        this, 10, restartIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                } else {
                    PendingIntent.getService(
                        this, 10, restartIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                }
                val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 1000L,
                    pending
                )
            } catch (_: Exception) {
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isDestroyed = true
        try {
            audioManager.unregisterAudioRecordingCallback(recordingCallback)
        } catch (_: Exception) {
        }
        micRecheckRunnable?.let { mainHandler.removeCallbacks(it) }
        micRecheckRunnable = null
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
        cancelScheduledRunnables()
        morningGreetingRunnable?.let { mainHandler.removeCallbacks(it) }
        morningGreetingRunnable = null
        pendingAfterSpeech = null
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        focusTickerJob?.cancel()
        offlineBrainDownloadJob?.cancel()
        wakeEngine?.stop()
        OfflineEgyptianVoice.close()
        OfflineBrain.close()
        destroySpeechRecognizer()
        stopMediaPlayer()
        tts?.stop()
        tts?.shutdown()
        tts = null
        releaseAllWakeLocks()
        serviceScope.cancel()
        KaeniStateHolder.update {
            it.copy(
                isServiceRunning = false,
                isWakeListening = false,
                robotState = RobotState.SLEEPING,
                robotMood = RobotMood.NEUTRAL,
                statusLabel = "نايم",
                rmsLevel = 0f
            )
        }
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        val notification = buildNotification(KaeniStateHolder.uiState.value.robotState, fullScreenWake = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(state: RobotState, fullScreenWake: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state, fullScreenWake))
    }

    private fun buildNotification(state: RobotState, fullScreenWake: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val contentText = when (state) {
            RobotState.SLEEPING -> {
                val s = settingsRepo.settings.value
                when {
                    s.wakeWordEnabled && wakeEngine().templateCount > 0 ->
                        "بيسمع " + wakeEngine().enrolledPhraseNames()
                            .joinToString(" أو ") { "«$it»" } +
                            " على الجهاز — ناديه والموبايل مفتوح أو مقفول"
                    s.deskModeEnabled ->
                        "وضع المكتب شغال — الوش هو شاشة القفل، ناديه أو دوس عليه"
                    s.wakeWordEnabled ->
                        "سجل صوتك من الإعدادات عشان يصحى بـ«يا كائني» أو كلمتك"
                    else -> getString(R.string.notif_sleeping)
                }
            }
            RobotState.LISTENING -> getString(R.string.notif_listening)
            RobotState.THINKING -> getString(R.string.notif_thinking)
            RobotState.SPEAKING -> getString(R.string.notif_speaking)
            RobotState.ERROR -> KaeniStateHolder.uiState.value.errorMessage.ifBlank { "حصل خطأ بسيط" }
        }

        // Full-screen intent only fires from a HIGH-importance channel;
        // the regular LOW channel would silently swallow the wake-up.
        val builder = NotificationCompat.Builder(
            this,
            if (fullScreenWake) KaeniApp.WAKE_CHANNEL_ID else KaeniApp.CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_stat_kaeni)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(openAppPending)
            .setOngoing(true)
            .setOnlyAlertOnce(!fullScreenWake)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(
                if (fullScreenWake) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
            )
            .setColor(0xFFBBE0FF.toInt())

        if (fullScreenWake) {
            builder.setFullScreenIntent(openAppPending, true)
        }

        if (state == RobotState.SLEEPING) {
            val wakePending = PendingIntent.getService(
                this,
                1,
                Intent(this, KaeniService::class.java).setAction(ACTION_WAKE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, getString(R.string.notif_action_wake), wakePending)
        } else {
            val sleepPending = PendingIntent.getService(
                this,
                2,
                Intent(this, KaeniService::class.java).setAction(ACTION_SLEEP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, getString(R.string.notif_action_sleep), sleepPending)
        }

        val stopPending = PendingIntent.getService(
            this,
            3,
            Intent(this, KaeniService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        builder.addAction(0, getString(R.string.notif_action_stop), stopPending)

        return builder.build()
    }

    private fun observeSettings() {
        serviceScope.launch {
            var lastWakeEnabled = isWakeListeningEnabled()
            settingsRepo.settings.collectLatest { s ->
                applyTtsSettings(s)
                val engineLabel = when (s.voiceEngine) {
                    VoiceEngine.OFFLINE_MALE ->
                        if (OfflineEgyptianVoice.isDownloaded(this@KaeniService)) {
                            "مصري أوفلاين — راجل"
                        } else {
                            "صوت الجهاز (الأوفلاين لسه ما اتحملش)"
                        }
                    VoiceEngine.OFFLINE_FEMALE ->
                        if (OfflineEgyptianVoice.isDownloaded(this@KaeniService)) {
                            "مصري أوفلاين — ست"
                        } else {
                            "صوت الجهاز (الأوفلاين لسه ما اتحملش)"
                        }
                    VoiceEngine.DEVICE -> "صوت الجهاز"
                }
                KaeniStateHolder.update { it.copy(activeVoiceEngineLabel = engineLabel) }
                wakeEngine().setSensitivity(s.wakeSensitivity)
                wakeEngine().setCustomPhraseName(s.customWakePhraseName)
                val wakeEnabledNow = s.wakeWordEnabled || s.deskModeEnabled
                if (wakeEnabledNow != lastWakeEnabled) {
                    lastWakeEnabled = wakeEnabledNow
                    syncWakeWordCpuLock()
                    if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
                        maybeScheduleWakeWord()
                    }
                    updateNotification(KaeniStateHolder.uiState.value.robotState)
                }
            }
        }
    }

    // ---- Wake Locks ----

    private fun setupWakeLocks() {
        interactionWakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "kaeni:voice_interaction"
        ).apply { setReferenceCounted(false) }

        wakeWordCpuLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "kaeni:wake_word_cpu"
        ).apply { setReferenceCounted(false) }
    }

    private fun acquireInteractionWakeLock() {
        try {
            interactionWakeLock?.let { if (!it.isHeld) it.acquire(120_000L) }
        } catch (_: Exception) {
        }
    }

    private fun releaseInteractionWakeLock() {
        try {
            interactionWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    /**
     * Wake-word listening is on when the user enabled it OR desk mode is
     * on (in desk mode the screen stays on, which is the only state in
     * which SpeechRecognizer reliably hears the call).
     */
    private fun isWakeListeningEnabled(): Boolean {
        val s = settingsRepo.settings.value
        return s.wakeWordEnabled || s.deskModeEnabled
    }

    private fun syncWakeWordCpuLock() {
        try {
            if (isWakeListeningEnabled() && hasMicPermission()) {
                // Keep CPU awake in low-power partial lock so wake word keeps firing while locked
                wakeWordCpuLock?.let { if (!it.isHeld) it.acquire() }
            } else {
                wakeWordCpuLock?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Bring the face to the front on a wake call, wherever the user is:
     * screen off / locked (turn screen on, show over the lock) or phone
     * open inside another app or on the home screen (direct launch,
     * allowed by the overlay permission). Without this, «يا كو» while
     * using another app would listen invisibly in the background.
     */
    @Suppress("DEPRECATION")
    private fun wakeScreenIfLocked() {
        if (!settingsRepo.settings.value.wakeScreenOnCall) return
        if (powerManager.isInteractive) {
            try {
                val launch = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                startActivity(launch)
            } catch (_: Exception) {
            }
            return
        }
        try {
            if (screenWakeLock == null) {
                screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "kaeni:screen_wake"
                ).apply { setReferenceCounted(false) }
            }
            screenWakeLock?.acquire(15_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(launch)
        } catch (_: Exception) {
        }
        updateNotification(RobotState.LISTENING, fullScreenWake = true)
    }

    private fun releaseScreenWakeLock() {
        try {
            screenWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    private fun releaseAllWakeLocks() {
        releaseInteractionWakeLock()
        releaseScreenWakeLock()
        try {
            wakeWordCpuLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    // ---- Android Fallback TextToSpeech ----

    private fun initTts() {
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (isDestroyed) return
        if (status != TextToSpeech.SUCCESS) {
            isTtsReady = false
            KaeniStateHolder.update {
                it.copy(isTtsReady = false, ttsLocaleLabel = "صوت الجهاز غير متاح")
            }
            return
        }

        val engine = tts ?: return
        val candidates = listOf(
            Locale("ar", "EG"),
            Locale("ar", "SA"),
            Locale("ar")
        )
        var chosen: Locale? = null
        for (loc in candidates) {
            val res = engine.isLanguageAvailable(loc)
            if (res >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = loc
                chosen = loc
                break
            }
        }

        // Pick the best Arabic voice the phone actually has: Egyptian
        // locale first, then any Arabic, higher quality wins, and skip
        // voices that still need downloading.
        var chosenVoiceLabel = ""
        try {
            val arabicVoices = engine.voices.orEmpty().filter { voice ->
                voice.locale.language == "ar" &&
                    !voice.features.orEmpty()
                        .contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }
            val best = arabicVoices.maxWithOrNull(
                compareBy<android.speech.tts.Voice> { voice ->
                    when (voice.locale.country) {
                        "EG" -> 3
                        "SA" -> 2
                        else -> 1
                    }
                }.thenBy { it.quality }
                    .thenBy { -it.latency }
            )
            if (best != null) {
                engine.voice = best
                chosen = best.locale
                chosenVoiceLabel = " (${best.name})"
            }
        } catch (_: Exception) {
            // Some engines throw on voices; language choice above still stands.
        }

        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        applyTtsSettings(settingsRepo.settings.value)

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    setState(RobotState.SPEAKING, "بيتكلم")
                }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    finishSpeech()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    finishSpeech()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    finishSpeech()
                }
            }
        })

        isTtsReady = true
        val label = when {
            chosen == null -> "العربية غير مثبتة بالجهاز"
            chosen.country == "EG" -> "عربي مصري (الجهاز)$chosenVoiceLabel"
            chosen.country == "SA" -> "عربي فصحى (السعودية)$chosenVoiceLabel"
            else -> "عربي (الجهاز)$chosenVoiceLabel"
        }
        KaeniStateHolder.update { it.copy(isTtsReady = true, ttsLocaleLabel = label) }
    }

    private fun applyTtsSettings(s: KaeniSettings) {
        tts?.setSpeechRate(s.speechRate)
        tts?.setPitch(s.speechPitch)
    }

    // ---- Speech Output: offline Egyptian model, device voice fallback ----

    private fun speak(
        text: String,
        isTest: Boolean = false,
        engineOverride: VoiceEngine? = null,
        afterSpeech: (() -> Unit)? = null
    ) {
        val settings = settingsRepo.settings.value
        val engine = engineOverride ?: settings.voiceEngine
        pendingAfterSpeech = afterSpeech

        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        stopMediaPlayer()
        tts?.stop()

        if (engine == VoiceEngine.DEVICE) {
            speakWithDeviceTts(text)
            return
        }
        if (!OfflineEgyptianVoice.isDownloaded(this)) {
            if (isTest) {
                KaeniStateHolder.update {
                    it.copy(
                        errorMessage =
                            "الصوت المصري الأوفلاين لسه ما اتحملش. " +
                                "حمّله من الإعدادات الأول (حوالي ٢٧ ميجا مرة واحدة)."
                    )
                }
            }
            speakWithDeviceTts(text)
            return
        }

        val sentences = OfflineEgyptianVoice.splitSentences(text)
            .ifEmpty { listOf(text) }
        val isFemale = engine == VoiceEngine.OFFLINE_FEMALE

        setState(RobotState.THINKING, "بيجهز صوته…")
        activeTtsJob = serviceScope.launch {
            var nextDeferred = async(Dispatchers.Default) {
                OfflineEgyptianVoice.synthesizeAudio(
                    context = this@KaeniService,
                    text = sentences[0],
                    female = isFemale,
                    speechRate = settings.speechRate
                )
            }
            var playedAny = false
            for (i in sentences.indices) {
                val currentAudio = nextDeferred.await()
                if (isDestroyed || !isActive) return@launch
                if (i + 1 < sentences.size) {
                    val nextSentence = sentences[i + 1]
                    nextDeferred = async(Dispatchers.Default) {
                        OfflineEgyptianVoice.synthesizeAudio(
                            context = this@KaeniService,
                            text = nextSentence,
                            female = isFemale,
                            speechRate = settings.speechRate
                        )
                    }
                }
                if (currentAudio != null) {
                    playedAny = true
                    KaeniStateHolder.update {
                        it.copy(activeVoiceEngineLabel = engine.label)
                    }
                    playSynthesizedChunkAndAwait(currentAudio, index = i)
                } else if (!playedAny && i == 0) {
                    // First sentence failed offline: seamlessly fall back to device voice
                    if (isTest) {
                        KaeniStateHolder.update {
                            it.copy(
                                errorMessage =
                                    "الصوت الأوفلاين معرفش ينطق الجملة دي، " +
                                        "فقالها بصوت الجهاز."
                            )
                        }
                    }
                    speakWithDeviceTts(text)
                    return@launch
                }
            }
            if (!isDestroyed && isActive) {
                rmsAnimJob?.cancel()
                KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
                finishSpeech()
            }
        }
    }

    private suspend fun playSynthesizedChunkAndAwait(
        audio: OfflineEgyptianVoice.SynthesizedAudio,
        index: Int
    ) = kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
        try {
            val outFile = File(cacheDir, "kaeni_reply_${index % 2}.wav")
            FileOutputStream(outFile).use { it.write(audio.wavBytes) }

            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setWakeMode(this@KaeniService, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(outFile.absolutePath)
                setOnPreparedListener { mp ->
                    if (isDestroyed || !cont.isActive) {
                        stopMediaPlayer()
                        if (cont.isActive) cont.resumeWith(Result.success(Unit))
                        return@setOnPreparedListener
                    }
                    setState(RobotState.SPEAKING, "بيتكلم")
                    startRmsEnvelope(audio.rmsEnvelope, audio.envelopeFrameMs)
                    mp.start()
                }
                setOnCompletionListener {
                    mainHandler.post {
                        rmsAnimJob?.cancel()
                        stopMediaPlayer()
                        if (cont.isActive) cont.resumeWith(Result.success(Unit))
                    }
                }
                setOnErrorListener { _, _, _ ->
                    mainHandler.post {
                        rmsAnimJob?.cancel()
                        stopMediaPlayer()
                        if (cont.isActive) cont.resumeWith(Result.success(Unit))
                    }
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
            cont.invokeOnCancellation {
                mainHandler.post {
                    rmsAnimJob?.cancel()
                    stopMediaPlayer()
                }
            }
        } catch (_: Exception) {
            rmsAnimJob?.cancel()
            stopMediaPlayer()
            if (cont.isActive) cont.resumeWith(Result.success(Unit))
        }
    }

    private fun startRmsEnvelope(envelope: FloatArray, frameMs: Int) {
        rmsAnimJob?.cancel()
        if (envelope.isEmpty()) return
        rmsAnimJob = serviceScope.launch {
            for (level in envelope) {
                if (!isActive || isDestroyed) break
                KaeniStateHolder.update { it.copy(rmsLevel = level) }
                delay(frameMs.toLong())
            }
            KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
        }
    }

    private fun refreshOfflineVoiceStatus(message: String = "") {
        KaeniStateHolder.update {
            it.copy(
                offlineVoiceDownloaded = OfflineEgyptianVoice.isDownloaded(this),
                offlineVoiceMessage = message
            )
        }
    }

    private var offlineDownloadJob: Job? = null

    private fun downloadOfflineVoice() {
        if (offlineDownloadJob?.isActive == true) return
        if (OfflineEgyptianVoice.isDownloaded(this)) {
            refreshOfflineVoiceStatus("الصوت المصري الأوفلاين موجود أصلاً على الموبايل.")
            return
        }
        KaeniStateHolder.update {
            it.copy(
                offlineVoiceDownloading = true,
                offlineVoiceProgress = 0f,
                offlineVoiceMessage = "بينزّل الصوت المصري الأوفلاين (حوالي ٢٧ ميجا)…"
            )
        }
        offlineDownloadJob = serviceScope.launch {
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                OfflineEgyptianVoice.download(this@KaeniService) { progress ->
                    KaeniStateHolder.update {
                        it.copy(offlineVoiceProgress = progress)
                    }
                }
            }
            KaeniStateHolder.update {
                it.copy(offlineVoiceDownloading = false, offlineVoiceProgress = 0f)
            }
            if (result.isSuccess) {
                if (settingsRepo.settings.value.voiceEngine == VoiceEngine.DEVICE) {
                    settingsRepo.update { it.copy(voiceEngine = VoiceEngine.OFFLINE_MALE) }
                }
                refreshOfflineVoiceStatus(
                    "نزل واتأكد منه واتفعّل لوحده. بيشتغل من غير نت خالص، " +
                        "وتقدر تبدل راجل أو ست من فوق."
                )
            } else {
                refreshOfflineVoiceStatus(
                    "التحميل فشل: ${result.exceptionOrNull()?.localizedMessage ?: "مشكلة نت"}. " +
                        "كائني هيكلمك بصوت الجهاز لحد ما ينزل."
                )
            }
        }
    }

    private fun deleteOfflineVoice() {
        offlineDownloadJob?.cancel()
        serviceScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                OfflineEgyptianVoice.deleteModel(this@KaeniService)
            }
            if (settingsRepo.settings.value.voiceEngine != VoiceEngine.DEVICE) {
                settingsRepo.update { it.copy(voiceEngine = VoiceEngine.DEVICE) }
            }
            refreshOfflineVoiceStatus("اتمسح الصوت الأوفلاين من الموبايل.")
        }
    }

    /** Speech finished: run its follow-up (e.g. listen for the
     *  morning answer or execute pending action) or return to sleep. */
    private fun finishSpeech(extraDelayMs: Long = 0L) {
        val callback = pendingAfterSpeech
        pendingAfterSpeech = null
        if (callback != null) {
            if (extraDelayMs > 0L) {
                mainHandler.postDelayed({ if (!isDestroyed) callback() }, extraDelayMs)
            } else {
                callback()
            }
        } else {
            scheduleReturnToSleep(extraDelayMs = extraDelayMs)
        }
    }

    private fun stopMediaPlayer() {
        try {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun speakWithDeviceTts(text: String) {
        KaeniStateHolder.update { it.copy(activeVoiceEngineLabel = "صوت الجهاز") }
        if (!isTtsReady || tts == null) {
            KaeniStateHolder.update { it.copy(lastReplyText = text) }
            setState(RobotState.SPEAKING, "بيتكلم")
            finishSpeech(extraDelayMs = 2600L)
            return
        }
        val utteranceId = UUID.randomUUID().toString()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        setState(RobotState.SPEAKING, "بيتكلم")
        val result = tts?.speak(egyptianizeForDeviceVoice(text), TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result == TextToSpeech.ERROR) {
            finishSpeech(extraDelayMs = 2200L)
        }
    }

    /**
     * The device Arabic voice is usually MSA; feeding it Egyptian words
     * makes it sound far closer to how Egyptians talk. Spoken text only,
     * captions keep the original reply.
     */
    private fun egyptianizeForDeviceVoice(text: String): String {
        var spoken = text
        val replacements = listOf(
            "الآن" to "دلوقتي",
            "ماذا" to "إيه",
            "لماذا" to "ليه",
            "كيف" to "إزاي",
            "أريد" to "عايز",
            "أرغب" to "عايز",
            "لقد" to "",
            "سوف" to "هـ",
            "جداً" to "أوي",
            "جدا" to "أوي",
            "حسناً" to "تمام",
            "حسنا" to "تمام",
            "شكراً لك" to "متشكر أوي",
            "شكرا لك" to "متشكر أوي",
            "من فضلك" to "لو سمحت",
            "أهلاً بك" to "يا أهلاً بيك",
            "أهلا بك" to "يا أهلاً بيك"
        )
        for ((from, to) in replacements) {
            spoken = spoken.replace(
                Regex("(?<=^|\\s)" + Regex.escape(from) + "(?=\\s|$|[.!؟?،])"),
                to
            )
        }
        return spoken.replace(Regex("\\s+"), " ").trim()
    }

    private fun speakTestPhrase(engineOverride: VoiceEngine? = null) {
        mainHandler.post {
            acquireInteractionWakeLock()
            wakeEngine?.stop()
            cancelScheduledRunnables()
            pendingAfterSpeech = null
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            rmsAnimJob?.cancel()
            stopRecognitionInternal()
            val name = MemoryStore.userName().ifBlank { "عمو إسلام" }
            val sample = "أهلاً يا $name، أنا كائني، صاحي ومستنيك. الساعة دلوقتي ${ArabicText.spokenTime()}، تحب أعملك إيه؟"
            KaeniStateHolder.update {
                it.copy(
                    lastUserText = "اختبار الصوت",
                    lastReplyText = sample,
                    errorMessage = "",
                    robotMood = RobotMood.HAPPY
                )
            }
            speak(sample, isTest = true, engineOverride = engineOverride)
        }
    }

    // ---- Desk Focus / Pomodoro Ticker ----

    private fun syncFocusTicker() {
        if (!FocusManager.isActive()) {
            focusTickerJob?.cancel()
            focusTickerJob = null
            KaeniStateHolder.update {
                if (it.focusActive) {
                    it.copy(
                        focusActive = false,
                        focusProgress = 0f,
                        focusRemainingLabel = "",
                        focusIsBreak = false
                    )
                } else it
            }
            return
        }
        if (focusTickerJob?.isActive == true) return
        focusTickerJob = serviceScope.launch {
            while (isActive && !isDestroyed) {
                val completion = FocusManager.checkAndConsumeCompletion()
                if (completion != null) {
                    val (wasBreak, sessionsToday) = completion
                    KaeniStateHolder.update {
                        it.copy(
                            focusActive = false,
                            focusProgress = 0f,
                            focusRemainingLabel = "",
                            focusIsBreak = false,
                            robotMood = if (wasBreak) RobotMood.HAPPY else RobotMood.PROUD
                        )
                    }
                    val message = if (wasBreak) {
                        "خلص وقت الراحة يا بطل! جاهز نرجع نركز تاني؟"
                    } else {
                        "عاش يا بطل! خلصت جلسة التركيز رقم $sessionsToday النهاردة. خدلك راحة 5 دقايق."
                    }
                    speak(message, afterSpeech = {
                        if (settingsRepo.settings.value.followUpListeningEnabled &&
                            message.trim().endsWith("؟")
                        ) {
                            wakeAndListen()
                        } else {
                            scheduleReturnToSleep()
                        }
                    })
                    break
                }
                val snap = FocusManager.snapshot()
                if (!snap.active) {
                    KaeniStateHolder.update {
                        it.copy(focusActive = false, focusProgress = 0f, focusRemainingLabel = "", focusIsBreak = false)
                    }
                    break
                }
                KaeniStateHolder.update {
                    it.copy(
                        focusActive = true,
                        focusProgress = snap.progress,
                        focusRemainingLabel = snap.remainingLabel,
                        focusIsBreak = snap.isBreak
                    )
                }
                delay(1000L)
            }
        }
    }

    // ---- Morning greeting + internal reminders + offline brain ----

    /**
     * Decide whether this pickup is "he just woke up": inside the
     * morning window he set, not greeted yet today, and either the
     * screen was off for a long sleep or this is the first unlock
     * of the window after a real gap. Outside the window (night
     * pickup, wrong time) Kaeni stays silent. Once per day, always.
     */
    private fun maybeScheduleMorningGreeting(gapMs: Long, previousUnlockMs: Long) {
        if (isDestroyed) return
        if (!AssistantPrefs.morningGreetingEnabled) return
        if (!settingsRepo.settings.value.serviceEnabledByUser) return
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val start = AssistantPrefs.morningStartMinute
        val end = AssistantPrefs.morningEndMinute
        val inWindow = if (start <= end) {
            minuteOfDay in start..end
        } else {
            minuteOfDay >= start || minuteOfDay <= end
        }
        if (!inWindow) return
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        if (AssistantPrefs.lastMorningGreetingDate == today) return

        val minSleepMs = AssistantPrefs.morningMinSleepMinutes * 60_000L
        val longSleep = gapMs >= minSleepMs
        val windowStartMs = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, start / 60)
            set(Calendar.MINUTE, start % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis > now) add(Calendar.DAY_OF_YEAR, -1)
        }.timeInMillis
        val firstUnlockInWindow = previousUnlockMs < windowStartMs &&
            now - previousUnlockMs >= FIRST_UNLOCK_MIN_GAP_MS
        if (!longSleep && !firstUnlockInWindow) return
        if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING) return
        if (isMicBusyForCallOrRecording()) return

        morningGreetingRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            morningGreetingRunnable = null
            speakMorningGreeting(today)
        }
        morningGreetingRunnable = runnable
        // Let him actually pick the phone up and settle first.
        mainHandler.postDelayed(runnable, MORNING_GREETING_DELAY_MS)
    }

    private fun speakMorningGreeting(today: String) {
        if (isDestroyed) return
        if (!AssistantPrefs.morningGreetingEnabled) return
        if (AssistantPrefs.lastMorningGreetingDate == today) return
        if (!powerManager.isInteractive) return
        if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING) return
        if (isMicBusyForCallOrRecording()) return

        AssistantPrefs.lastMorningGreetingDate = today
        val name = MemoryStore.userName().ifBlank { "عمو إسلام" }
        val usualWake = HabitStore.usualWakeMinute()
        val nowMinute = Calendar.getInstance().let {
            it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE)
        }
        val wakeNote = if (usualWake != null &&
            kotlin.math.abs(nowMinute - usualWake) <= 30
        ) {
            " صحيت في معادك المعتاد."
        } else {
            ""
        }

        val todayItems = mutableListOf<String>()
        ReminderStore.dueToday().take(3).forEach { reminder ->
            val cal = Calendar.getInstance().apply { timeInMillis = reminder.triggerAtMs }
            val hour24 = cal.get(Calendar.HOUR_OF_DAY)
            val hour12 = when {
                hour24 == 0 -> 12
                hour24 > 12 -> hour24 - 12
                else -> hour24
            }
            val minute = cal.get(Calendar.MINUTE)
            val minuteLabel = when (minute) {
                0 -> ""
                15 -> " وربع"
                30 -> " ونص"
                45 -> " إلا ربع"
                else -> " و$minute"
            }
            todayItems.add("${reminder.text} الساعة $hour12$minuteLabel")
        }
        if (todayItems.size < 3) {
            val weekday = SimpleDateFormat("EEEE", Locale("ar", "EG"))
                .format(System.currentTimeMillis())
            MemoryStore.facts().filter { fact ->
                val t = fact.text
                (t.contains("معاد") || t.contains("موعد") || t.contains("ميعاد")) &&
                    (t.contains("النهاردة") || t.contains("النهارده") ||
                        t.contains("اليوم") || t.contains(weekday))
            }.takeLast(3 - todayItems.size).forEach { todayItems.add(it.text.trimEnd('.')) }
        }

        val todayLabel = SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG"))
            .format(System.currentTimeMillis())
        val plan = if (todayItems.isEmpty()) {
            "مش محفوظ عندي مواعيد للنهاردة."
        } else {
            "اللي عندك النهارده: " + todayItems.joinToString("، و") + "."
        }
        val greeting = "صباح الفل يا $name.$wakeNote النهارده $todayLabel. " +
            "$plan يومك عامل إيه النهارده؟ عندك إيه وعايزني أفتكر إيه؟"

        cancelScheduledRunnables()
        wakeEngine?.stop()
        stopRecognitionInternal()
        acquireInteractionWakeLock()
        KaeniStateHolder.update {
            it.copy(
                lastUserText = "تحية الصبح",
                lastReplyText = greeting,
                partialTranscript = "",
                errorMessage = "",
                isWakeListening = false
            )
        }
        speak(greeting, afterSpeech = {
            // His answer is saved to memory by processUserUtterance.
            awaitingMorningAnswerUntilMs =
                System.currentTimeMillis() + MORNING_ANSWER_WINDOW_MS
            wakeAndListen()
        })
    }

    /** Speak one internal reminder at its time. */
    private fun speakReminder(text: String) {
        if (text.isBlank() || isDestroyed) return
        mainHandler.post {
            if (isDestroyed) return@post
            if (!settingsRepo.settings.value.serviceEnabledByUser) return@post
            cancelScheduledRunnables()
            pendingAfterSpeech = null
            wakeEngine?.stop()
            activeAiJob?.cancel()
            stopRecognitionInternal()
            acquireInteractionWakeLock()
            if (!powerManager.isInteractive) {
                // Screen off: bring the face over the lock like a
                // wake call. Screen on in another app: speak only,
                // do not steal the screen for a reminder.
                wakeScreenIfLocked()
            }
            val name = MemoryStore.userName().ifBlank { "عمو إسلام" }
            val spoken = "تذكير يا $name: $text."
            KaeniStateHolder.update {
                it.copy(
                    lastUserText = "تذكير داخلي",
                    lastReplyText = spoken,
                    partialTranscript = "",
                    errorMessage = "",
                    isWakeListening = false
                )
            }
            speak(spoken)
        }
    }

    private fun refreshOfflineBrainStatus(message: String = "") {
        KaeniStateHolder.update {
            it.copy(
                offlineBrainDownloaded = OfflineBrain.isDownloaded(this),
                offlineBrainMessage = message
            )
        }
    }

    private fun downloadOfflineBrain() {
        if (offlineBrainDownloadJob?.isActive == true) return
        if (OfflineBrain.isDownloaded(this)) {
            refreshOfflineBrainStatus("المخ الأوفلاين موجود أصلاً على الموبايل.")
            return
        }
        if (!OfflineBrain.deviceCanRun(this)) {
            refreshOfflineBrainStatus(
                "الموبايل ده مش هيشغل المخ الأوفلاين بمعقولية، فمش هنزّل " +
                    "${OfflineBrain.MODEL_SIZE_LABEL} على الفاضي."
            )
            return
        }
        KaeniStateHolder.update {
            it.copy(
                offlineBrainDownloading = true,
                offlineBrainProgress = 0f,
                offlineBrainMessage =
                    "بينزّل المخ الأوفلاين ${OfflineBrain.MODEL_DISPLAY_NAME} " +
                        "(${OfflineBrain.MODEL_SIZE_LABEL} مرة واحدة، الأحسن واي فاي)…"
            )
        }
        offlineBrainDownloadJob = serviceScope.launch {
            val result = OfflineBrain.download(this@KaeniService) { progress ->
                KaeniStateHolder.update { it.copy(offlineBrainProgress = progress) }
            }
            KaeniStateHolder.update {
                it.copy(offlineBrainDownloading = false, offlineBrainProgress = 0f)
            }
            if (result.isSuccess) {
                AssistantPrefs.offlineBrainEnabled = true
                refreshOfflineBrainStatus(
                    "نزل واتأكد منه. الكلام اليومي هيترد عليه من الموبايل " +
                        "من غير مفاتيح، والأسئلة الصعبة لسه على المفاتيح المجانية. " +
                        "مصري المخ الصغير أضعف من الأونلاين، دي الحقيقة."
                )
            } else {
                refreshOfflineBrainStatus(
                    result.exceptionOrNull()?.localizedMessage
                        ?: "التحميل فشل، جرب تاني على واي فاي ثابت."
                )
            }
        }
    }

    private fun deleteOfflineBrain() {
        offlineBrainDownloadJob?.cancel()
        serviceScope.launch {
            OfflineBrain.deleteModel(this@KaeniService)
            refreshOfflineBrainStatus(
                "اتمسح المخ الأوفلاين من الموبايل، والكلام كله رجع للمفاتيح المجانية."
            )
        }
    }

    private fun testOfflineBrain() {
        if (!OfflineBrain.isDownloaded(this)) {
            refreshOfflineBrainStatus(
                "المخ الأوفلاين لسه ما اتحملش. حمّله الأول (${OfflineBrain.MODEL_SIZE_LABEL})."
            )
            return
        }
        cancelScheduledRunnables()
        wakeEngine?.stop()
        stopRecognitionInternal()
        acquireInteractionWakeLock()
        setState(RobotState.THINKING, "بيفكر على الموبايل")
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            val reply = OfflineBrain.ask(
                this@KaeniService,
                emptyList(),
                "قول صباح الفل بالعامية المصرية في جملة قصيرة وقولي إنت مين."
            )
            if (isDestroyed) return@launch
            if (reply.isNullOrBlank()) {
                refreshOfflineBrainStatus(
                    "المخ الأوفلاين معرفش يرد في الاختبار، فالكلام هيفضل على المفاتيح المجانية."
                )
                showError("المخ الأوفلاين معرفش يرد دلوقتي.")
            } else {
                refreshOfflineBrainStatus("المخ الأوفلاين شغال ورد من الموبايل نفسه.")
                KaeniStateHolder.update {
                    it.copy(lastUserText = "اختبار المخ الأوفلاين", lastReplyText = reply)
                }
                speak(reply)
            }
        }
    }

    /**
     * Settings button «جرّب من غير مفتاح»: proves the zero-key path
     * end to end (brain on device + voice) with a spoken reply, or
     * says out loud exactly what is missing.
     */
    private fun testNoKeyMode() {
        cancelScheduledRunnables()
        wakeEngine?.stop()
        stopRecognitionInternal()
        acquireInteractionWakeLock()
        val masry = MasryBrain.isDownloaded(this)
        val small = OfflineBrain.isDownloaded(this)
        if (!masry && !small) {
            showError(
                NoKeyRouting.spokenFailure(false, masry, small),
                autoSleepMs = 6000L
            )
            return
        }
        setState(RobotState.THINKING, "بيفكر على الموبايل")
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            val reply = askOfflineBrain(
                emptyList(),
                "قول صباح الفل بالعامية المصرية في جملة قصيرة وقولي إنت شغال من غير مفتاح.",
                hasKey = false
            )
            if (isDestroyed) return@launch
            if (reply.isNullOrBlank()) {
                showError(
                    NoKeyRouting.spokenFailure(false, masry, small),
                    autoSleepMs = 6000L
                )
            } else {
                KaeniStateHolder.update {
                    it.copy(lastUserText = "تجربة من غير مفتاح", lastReplyText = reply)
                }
                speak(reply)
            }
        }
    }

    // ---- State Transitions ----


    fun wakeAndListen() {
        mainHandler.post {
            if (isDestroyed) return@post
            if (!hasMicPermission()) {
                showError("محتاج صلاحية الميكروفون عشان أسمعك.")
                return@post
            }
            hearingFallbackTried = false
            val useOfflineStt = OfflineStt.isDownloaded(this) &&
                (AssistantPrefs.offlineSttPreferred || !hasInternet() ||
                    !SpeechRecognizer.isRecognitionAvailable(this))
            if (!useOfflineStt && !SpeechRecognizer.isRecognitionAvailable(this)) {
                showError("خدمة التعرف على الصوت مش متاحة على الجهاز ده.")
                return@post
            }
            if (isMicBusyForCallOrRecording()) {
                // Never fight a call or another app's recording for the
                // mic; stay asleep and resume listening when it frees.
                KaeniStateHolder.update {
                    it.copy(wakeEngineStatus = "الميكروفون مشغول بمكالمة أو تسجيل تاني، هيرجع يسمع لوحده")
                }
                goToSleep(clearError = true)
                return@post
            }

            cancelScheduledRunnables()
            pendingAfterSpeech = null
            wakeEngine?.stop()
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            stopMediaPlayer()
            tts?.stop()
            acquireInteractionWakeLock()
            wakeScreenIfLocked()

            KaeniStateHolder.update {
                it.copy(
                    partialTranscript = "",
                    errorMessage = "",
                    rmsLevel = 0.05f,
                    isWakeListening = false
                )
            }
            setState(RobotState.LISTENING, "بيسمعك")
            if (useOfflineStt) {
                listenOfflineStt()
            } else {
                startRecognizer(RecognitionMode.COMMAND)
            }
        }
    }

    private fun hasInternet(): Boolean {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Midad offline hearing: record 16 kHz mono until ~1.2 s of silence
     * after speech (max 10 s), transcribe on-device, then run the normal
     * command pipeline. Any failure falls back to Google recognition
     * when online, or sleeps quietly when not.
     */
    private fun listenOfflineStt() {
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch(Dispatchers.IO) {
            val pcm = recordPcmUntilSilence()
            if (isDestroyed) return@launch
            val text = if (pcm != null) OfflineStt.transcribe(this@KaeniService, pcm) else null
            mainHandler.post {
                if (isDestroyed) return@post
                when {
                    !text.isNullOrBlank() -> processUserUtterance(text)
                    hasInternet() && SpeechRecognizer.isRecognitionAvailable(this@KaeniService) &&
                        !hearingFallbackTried -> {
                        hearingFallbackTried = true
                        setState(RobotState.LISTENING, "بيسمعك")
                        startRecognizer(RecognitionMode.COMMAND)
                    }
                    else -> showError(
                        "مسمعتش كلام واضح يا صاحبي. ناديني وقولها تاني على مهلك."
                    )
                }
            }
        }
    }

    private fun recordPcmUntilSilence(): ShortArray? {
        val sampleRate = OfflineStt.SAMPLE_RATE
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        var recorder: AudioRecord? = null
        return try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, sampleRate) // ~1 s buffer
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return null
            recorder.startRecording()
            val chunks = mutableListOf<ShortArray>()
            var total = 0
            var heardSpeech = false
            var silentMs = 0
            val chunk = ShortArray(sampleRate / 10) // 100 ms
            val maxSamples = sampleRate * 10
            while (total < maxSamples && !isDestroyed) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) break
                chunks += chunk.copyOf(read)
                total += read
                var peak = 0
                for (i in 0 until read) {
                    val v = kotlin.math.abs(chunk[i].toInt())
                    if (v > peak) peak = v
                }
                if (peak > 900) {
                    heardSpeech = true
                    silentMs = 0
                } else if (heardSpeech) {
                    silentMs += 100
                    if (silentMs >= 1200) break
                } else if (total > sampleRate * 4) {
                    break // nobody spoke
                }
            }
            if (!heardSpeech || total == 0) return null
            val out = ShortArray(total)
            var offset = 0
            for (c in chunks) {
                c.copyInto(out, offset)
                offset += c.size
            }
            out
        } catch (_: Exception) {
            null
        } finally {
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
        }
    }

    fun goToSleep(clearError: Boolean = false) {
        mainHandler.post {
            if (isDestroyed) return@post
            cancelScheduledRunnables()
            pendingAfterSpeech = null
            awaitingMorningAnswerUntilMs = 0L
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            rmsAnimJob?.cancel()
            stopMediaPlayer()
            tts?.stop()
            stopRecognitionInternal()
            releaseInteractionWakeLock()
            releaseScreenWakeLock()
            KaeniStateHolder.update {
                it.copy(
                    partialTranscript = "",
                    rmsLevel = 0f,
                    robotMood = if (FocusManager.isActive()) RobotMood.FOCUSED else RobotMood.NEUTRAL,
                    errorMessage = if (clearError) "" else it.errorMessage,
                    isWakeListening = false
                )
            }
            setState(RobotState.SLEEPING, "نايم")
            syncWakeWordCpuLock()
            maybeScheduleWakeWord()
        }
    }

    private fun setState(state: RobotState, label: String) {
        KaeniStateHolder.update { it.copy(robotState = state, statusLabel = label) }
        updateNotification(state, fullScreenWake = false)
    }

    private fun showError(
        message: String,
        autoSleepMs: Long = 3800L,
        speakAloud: Boolean = true
    ) {
        KaeniStateHolder.update {
            it.copy(errorMessage = message, partialTranscript = "", rmsLevel = 0f)
        }
        setState(RobotState.ERROR, "فيه مشكلة")
        // Never fail silently: the user may not be looking at the face.
        if (speakAloud && !isDestroyed) {
            speak(message)
        } else {
            scheduleReturnToSleep(extraDelayMs = autoSleepMs)
        }
    }

    private fun scheduleReturnToSleep(extraDelayMs: Long = 0L) {
        pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
        val delayMs = if (extraDelayMs > 0L) extraDelayMs else settingsRepo.settings.value.returnToSleepDelayMs
        val r = Runnable { goToSleep(clearError = true) }
        pendingSleepRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelScheduledRunnables() {
        pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSleepRunnable = null
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeRetryRunnable = null
        deskRelaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        deskRelaunchRunnable = null
    }

    // ---- SpeechRecognizer ----

    private fun startRecognizer(mode: RecognitionMode) {
        stopRecognitionInternal()
        if (!hasMicPermission()) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        currentRecognitionMode = mode
        KaeniStateHolder.update { it.copy(isWakeListening = mode == RecognitionMode.WAKE_WORD) }

        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(createRecognitionListener(mode))

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == RecognitionMode.WAKE_WORD) 1400L else 1700L
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == RecognitionMode.WAKE_WORD) 1000L else 1400L
            )
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }

        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            if (mode == RecognitionMode.COMMAND) {
                showError("معرفتش أفتح الميكروفون، جرب تاني.")
            } else {
                scheduleWakeWordRetry(2500L)
            }
        }
    }

    private fun createRecognitionListener(mode: RecognitionMode) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (mode == RecognitionMode.COMMAND) {
                KaeniStateHolder.update { it.copy(statusLabel = "اتكلم…") }
            }
        }

        override fun onBeginningOfSpeech() {
            if (mode == RecognitionMode.COMMAND) {
                KaeniStateHolder.update { it.copy(statusLabel = "بيسمعك") }
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (mode == RecognitionMode.COMMAND) {
                val normalized = ((rmsdB + 2f) / 11f).coerceIn(0f, 1f)
                KaeniStateHolder.update { it.copy(rmsLevel = normalized) }
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (mode == RecognitionMode.COMMAND) {
                KaeniStateHolder.update { it.copy(rmsLevel = 0f, statusLabel = "بيفهم كلامك…") }
            }
        }

        override fun onError(error: Int) {
            if (isDestroyed || currentRecognitionMode != mode) return
            stopRecognitionInternal()

            if (mode == RecognitionMode.WAKE_WORD) {
                consecutiveWakeFailures = (consecutiveWakeFailures + 1).coerceAtMost(5)
                val backoff = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 850L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 2200L
                    else -> 1400L + consecutiveWakeFailures * 600L
                }
                KaeniStateHolder.update { it.copy(isWakeListening = false) }
                scheduleWakeWordRetry(backoff)
                return
            }

            // Google hearing failed: if Midad is downloaded, ask him to
            // repeat and hear him on-device instead of sleeping silently.
            val canFallbackOffline = OfflineStt.isDownloaded(this@KaeniService) &&
                !hearingFallbackTried
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_CLIENT -> {
                    if (canFallbackOffline) {
                        hearingFallbackTried = true
                        setState(RobotState.LISTENING, "بيسمعك من الموبايل")
                        speak("مسمعتكش كويس، قولها تاني.", afterSpeech = {
                            if (!isDestroyed) listenOfflineStt()
                        })
                    } else {
                        showError("مسمعتكش كويس يا صاحبي. ناديني وقولها تاني على مهلك.")
                    }
                }
                SpeechRecognizer.ERROR_AUDIO -> showError("مشكلة في الميكروفون، جرب تاني.")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> showError("صلاحية الميكروفون مطلوبة.")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> showError("الميكروفون مشغول لحظة، جرب تاني.")
                else -> showError("مسمعتكش كويس يا صاحبي. ناديني وقولها تاني على مهلك.")
            }
        }

        override fun onResults(results: Bundle?) {
            if (isDestroyed || currentRecognitionMode != mode) return
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val bestText = matches.firstOrNull().orEmpty().trim()
            stopRecognitionInternal()

            if (mode == RecognitionMode.WAKE_WORD) {
                consecutiveWakeFailures = 0
                handleWakeWordCandidates(matches)
                return
            }

            if (bestText.isBlank()) {
                showError("مسمعتش كلام واضح يا صاحبي. ناديني وقولها تاني على مهلك.")
            } else {
                processUserUtterance(bestText)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isDestroyed || currentRecognitionMode != mode) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (mode == RecognitionMode.COMMAND && text.isNotEmpty()) {
                KaeniStateHolder.update { it.copy(partialTranscript = text) }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun stopRecognitionInternal() {
        currentRecognitionMode = RecognitionMode.NONE
        destroySpeechRecognizer()
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    // ---- Wake word matching ----

    /** Lazily create the on-device wake engine, wired to wake the face. */
    private fun wakeEngine(): WakeWordEngine {
        return wakeEngine ?: WakeWordEngine(
            context = this,
            onDetected = {
                mainHandler.post {
                    if (!isDestroyed) wakeAndListen()
                }
            },
            onStatus = { status ->
                mainHandler.post {
                    KaeniStateHolder.update {
                        it.copy(
                            wakeEngineStatus = status,
                            wakeTemplateCount = wakeEngine?.templateCount(WakePhrase.KAENI)
                                ?: it.wakeTemplateCount,
                            wakeCustomTemplateCount = wakeEngine?.templateCount(WakePhrase.CUSTOM)
                                ?: it.wakeCustomTemplateCount
                        )
                    }
                }
            }
        ).also { engine ->
            engine.setSensitivity(settingsRepo.settings.value.wakeSensitivity)
            engine.setCustomPhraseName(settingsRepo.settings.value.customWakePhraseName)
            wakeEngine = engine
        }
    }

    private fun phraseFromIntent(intent: Intent?): WakePhrase =
        if (intent?.getStringExtra(EXTRA_WAKE_PHRASE) == WakePhrase.CUSTOM.name) {
            WakePhrase.CUSTOM
        } else {
            WakePhrase.KAENI
        }

    private fun publishWakeCounts() {
        KaeniStateHolder.update {
            it.copy(
                wakeTemplateCount = wakeEngine().templateCount(WakePhrase.KAENI),
                wakeCustomTemplateCount = wakeEngine().templateCount(WakePhrase.CUSTOM),
                wakeNegativeTemplateCount = wakeEngine().negativeTemplateCount
            )
        }
    }

    private fun enrollNegativeWakeSample() {
        if (!hasMicPermission()) {
            KaeniStateHolder.update {
                it.copy(wakeEnrollmentMessage = "اسمح بصلاحية الميكروفون الأول")
            }
            return
        }
        if (KaeniStateHolder.uiState.value.isEnrollingWakeWord) return
        cancelScheduledRunnables()
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        stopMediaPlayer()
        tts?.stop()
        stopRecognitionInternal()
        setState(RobotState.SLEEPING, "نايم")
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = true,
                wakeEnrollingPhraseName = "عينة رفض",
                wakeEnrollmentMessage = "قول الكلمة أو الصوت اللي بيصحيه غلط دلوقتي…",
                isWakeListening = false
            )
        }
        serviceScope.launch(Dispatchers.IO) {
            val message = wakeEngine().enrollNegative()
            mainHandler.post {
                if (isDestroyed) return@post
                KaeniStateHolder.update {
                    it.copy(
                        isEnrollingWakeWord = false,
                        wakeEnrollingPhraseName = "",
                        wakeEnrollmentMessage = message,
                        wakeNegativeTemplateCount = wakeEngine().negativeTemplateCount
                    )
                }
                maybeScheduleWakeWord()
            }
        }
    }

    private fun clearNegativeWakeSamples() {
        val message = wakeEngine().clearNegativeTemplates()
        KaeniStateHolder.update {
            it.copy(
                wakeEnrollmentMessage = message,
                wakeNegativeTemplateCount = 0
            )
        }
        maybeScheduleWakeWord()
    }

    private fun enrollWakeWordSample(phrase: WakePhrase) {
        if (!hasMicPermission()) {
            KaeniStateHolder.update {
                it.copy(wakeEnrollmentMessage = "اسمح بصلاحية الميكروفون الأول")
            }
            return
        }
        if (KaeniStateHolder.uiState.value.isEnrollingWakeWord) return
        val phraseName = wakeEngine().phraseName(phrase)
        cancelScheduledRunnables()
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        stopMediaPlayer()
        tts?.stop()
        stopRecognitionInternal()
        setState(RobotState.SLEEPING, "نايم")
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = true,
                wakeEnrollingPhraseName = phraseName,
                wakeEnrollmentMessage = "قول «$phraseName» دلوقتي بصوتك الطبيعي…",
                isWakeListening = false
            )
        }
        serviceScope.launch(Dispatchers.IO) {
            val message = wakeEngine().enrollOne(phrase)
            mainHandler.post {
                if (isDestroyed) return@post
                KaeniStateHolder.update {
                    it.copy(
                        isEnrollingWakeWord = false,
                        wakeEnrollingPhraseName = "",
                        wakeEnrollmentMessage = message,
                        wakeTemplateCount = wakeEngine().templateCount(WakePhrase.KAENI),
                        wakeCustomTemplateCount = wakeEngine().templateCount(WakePhrase.CUSTOM),
                        wakeNegativeTemplateCount = wakeEngine().negativeTemplateCount
                    )
                }
                updateNotification(KaeniStateHolder.uiState.value.robotState)
                maybeScheduleWakeWord()
            }
        }
    }

    private fun clearWakeTemplates(phrase: WakePhrase) {
        val message = wakeEngine().clearTemplates(phrase)
        KaeniStateHolder.update {
            it.copy(
                wakeEnrollmentMessage = message,
                wakeTemplateCount = wakeEngine().templateCount(WakePhrase.KAENI),
                wakeCustomTemplateCount = wakeEngine().templateCount(WakePhrase.CUSTOM),
                wakeNegativeTemplateCount = wakeEngine().negativeTemplateCount,
                isWakeListening = false
            )
        }
        updateNotification(KaeniStateHolder.uiState.value.robotState)
        maybeScheduleWakeWord()
    }

    private fun maybeScheduleWakeWord() {
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeRetryRunnable = null
        if (isDestroyed) return
        val settings = settingsRepo.settings.value
        val enabled = isWakeListeningEnabled()
        val sleeping = KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING
        if (enabled && sleeping && hasMicPermission() && isMicBusyForCallOrRecording()) {
            wakeEngine?.stop()
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            KaeniStateHolder.update {
                it.copy(
                    isWakeListening = false,
                    wakeEngineStatus = "الميكروفون مشغول بمكالمة أو تسجيل تاني، هيرجع يسمع لوحده"
                )
            }
            micRecheckRunnable?.let { mainHandler.removeCallbacks(it) }
            val recheck = Runnable { maybeScheduleWakeWord() }
            micRecheckRunnable = recheck
            mainHandler.postDelayed(recheck, MIC_BUSY_RECHECK_MS)
            return
        }
        if (!enabled || !sleeping || !hasMicPermission() ||
            KaeniStateHolder.uiState.value.isEnrollingWakeWord
        ) {
            wakeEngine?.stop()
            KaeniStateHolder.update { it.copy(isWakeListening = false) }
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            return
        }
        if (wakeEngine().templateCount > 0) {
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            wakeEngine().start()
            KaeniStateHolder.update { it.copy(isWakeListening = true) }
            return
        }
        wakeEngine?.stop()
        val screenOffDeadEnd = !powerManager.isInteractive && !settings.deskModeEnabled
        if (screenOffDeadEnd || !SpeechRecognizer.isRecognitionAvailable(this)) {
            KaeniStateHolder.update {
                it.copy(
                    isWakeListening = false,
                    wakeEngineStatus = "سجل «يا كائني» أو كلمتك ٣ مرات من الإعدادات عشان يصحى والموبايل مفتوح أو مقفول"
                )
            }
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            return
        }
        scheduleWakeWordRetry(850L)
    }

    private fun scheduleWakeWordRetry(delayMs: Long) {
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (isDestroyed) return@Runnable
            if (!isWakeListeningEnabled()) return@Runnable
            if (wakeEngine().templateCount > 0) {
                maybeScheduleWakeWord()
                return@Runnable
            }
            if (!powerManager.isInteractive &&
                !settingsRepo.settings.value.deskModeEnabled
            ) return@Runnable
            if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING) return@Runnable
            startRecognizer(RecognitionMode.WAKE_WORD)
        }
        wakeRetryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun handleWakeWordCandidates(matches: List<String>) {
        // Only real call phrases may wake him through the recognizer
        // fallback. Generic words («اصحى» alone, «كائني» alone) in old
        // settings made ordinary conversation/TV open the face.
        val generic = setOf("اصحي", "كايني", "كائني")
        val wakeWords = (settingsRepo.settings.value.wakeWords
            .split(",", "،") +
            listOf("يا كائني", settingsRepo.settings.value.customWakePhraseName))
            .map { normalizeArabic(it) }
            .filter { it.isNotBlank() && it !in generic && it.replace(" ", "").length >= 4 }
            .distinct()

        for (candidate in matches) {
            val rawTokens = candidate.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val normTokens = rawTokens.map { normalizeArabic(it) }
            val joinedNorm = normTokens.joinToString(" ")
            for (word in wakeWords) {
                if (joinedNorm.contains(word)) {
                    val wordTokens = word.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val matchIndex = findSublistIndex(normTokens, wordTokens)
                    val remainder = if (matchIndex >= 0) {
                        rawTokens.drop(matchIndex + wordTokens.size).joinToString(" ").trim()
                    } else {
                        ""
                    }
                    if (remainder.length >= 4) {
                        acquireInteractionWakeLock()
                        wakeScreenIfLocked()
                        processUserUtterance(remainder)
                    } else {
                        wakeAndListen()
                    }
                    return
                }
            }
        }
        KaeniStateHolder.update { it.copy(isWakeListening = false) }
        scheduleWakeWordRetry(800L)
    }

    private fun findSublistIndex(haystack: List<String>, needle: List<String>): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (i in 0..(haystack.size - needle.size)) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun normalizeArabic(text: String): String = ArabicText.normalize(text)

    // ---- AI processing ----

    /**
     * Daily-talk offline brain: MasryGPT when chosen and downloaded,
     * else the small Qwen; each falls back to the other on failure.
     * Never keeps both engines alive (RAM): MasryBrain.close() /
     * OfflineBrain release happen inside their ask paths on switch.
     */
    private suspend fun askOfflineBrain(
        history: List<ChatMessage>,
        userText: String,
        hasKey: Boolean
    ): String? {
        val order = NoKeyRouting.brainOrder(
            hasKey = hasKey,
            choice = AssistantPrefs.offlineBrainChoice,
            masryDownloaded = MasryBrain.isDownloaded(this),
            smallDownloaded = OfflineBrain.isDownloaded(this)
        )
        for (brain in order) {
            val reply = when (brain) {
                NoKeyRouting.Brain.MASRY -> MasryBrain.ask(this, history, userText)
                NoKeyRouting.Brain.SMALL -> OfflineBrain.ask(this, history, userText)
            }
            if (!reply.isNullOrBlank()) return reply
        }
        return null
    }

    private fun processUserUtterance(userText: String) {
        wakeEngine?.stop()
        val now = System.currentTimeMillis()
        val normalizedNow = normalizeArabic(userText)
        if (normalizedNow.isNotBlank() &&
            normalizedNow == lastUtteranceNorm &&
            now - lastUtteranceAtMs < DUPLICATE_UTTERANCE_MS
        ) {
            goToSleep(clearError = true)
            return
        }
        lastUtteranceNorm = normalizedNow
        lastUtteranceAtMs = now
        if (now - lastInteractionTimeMs > CONVERSATION_RESET_MS) {
            conversationHistory.clear()
        }
        lastInteractionTimeMs = now

        KaeniStateHolder.update {
            it.copy(
                lastUserText = userText,
                partialTranscript = "",
                rmsLevel = 0f,
                errorMessage = "",
                isWakeListening = false
            )
        }
        val settings = settingsRepo.settings.value

        if (now < awaitingMorningAnswerUntilMs) {
            awaitingMorningAnswerUntilMs = 0L
            val commandLike = listOf(
                "افتكر", "عندي معاد", "عندي موعد", "فكرني", "ذكرني",
                "ابعت", "شغل", "افتح", "صحيني", "اعمل منبه", "امسح",
                "اقرا الاشعارات", "اسمي", "ناديني", "ضيف", "ركز", "ملخص"
            ).any { normalizedNow.startsWith(it) }
            if (!commandLike) {
                val negative = normalizedNow in listOf(
                    "مفيش", "لا", "تمام", "عادي", "مش عايز", "سيبك",
                    "مفيش حاجه", "يوم عادي"
                )
                val reply = if (negative) {
                    "تمام يا صاحبي، يومك يعدي على خير. ناديني وقت ما تحتاجني."
                } else {
                    val dayLabel = SimpleDateFormat("EEEE d MMMM", Locale("ar", "EG")).format(now)
                    MemoryStore.remember("خطة يوم $dayLabel: ${userText.trim()}")
                    "حفظت كلامك عن يومك عندي يا صاحبي. لو عايز تذكير بحاجة " +
                        "قولي «فكرني» وبعدها الوقت والحاجة."
                }
                KaeniStateHolder.update {
                    it.copy(lastReplyText = reply, robotMood = RobotMood.HAPPY)
                }
                speak(reply)
                return
            }
        }

        val (batteryPercent, isCharging) = batteryState()
        val local = LocalReplies.tryLocalReply(userText, batteryPercent, isCharging)
        if (local != null) {
            KaeniStateHolder.update {
                it.copy(
                    lastReplyText = local.reply,
                    robotMood = local.mood ?: RobotMood.HAPPY
                )
            }
            speakAndAct(
                reply = local.reply,
                action = local.action,
                phoneActionsEnabled = settings.phoneActionsEnabled,
                allowFollowUp = settings.followUpListeningEnabled
            )
            return
        }

        HabitStore.recordQuestion(userText, now)
        val readyReply = HabitStore.readyReply(userText, now)
        if (readyReply != null) {
            KaeniStateHolder.update {
                it.copy(lastReplyText = readyReply, robotMood = RobotMood.WINKING)
            }
            speakAndAct(
                reply = readyReply,
                action = null,
                phoneActionsEnabled = false,
                allowFollowUp = settings.followUpListeningEnabled
            )
            return
        }

        setState(RobotState.THINKING, "بيفكر")

        val historySnapshot = conversationHistory.toList()
        val hasKey = AiClient.hasAnyKey(settings)
        val masryDownloaded = MasryBrain.isDownloaded(this)
        val smallDownloaded = OfflineBrain.isDownloaded(this)
        val route = NoKeyRouting.route(
            hasKey = hasKey,
            offlineEnabledToggle = AssistantPrefs.offlineBrainEnabled,
            masryDownloaded = masryDownloaded,
            smallDownloaded = smallDownloaded,
            hardQuestion = OfflineBrain.isHardQuestion(userText)
        )

        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            var reply: String? = null
            var action: PhoneAction? = null
            var mood: RobotMood? = null

            if (route == NoKeyRouting.Route.OFFLINE_FIRST) {
                reply = askOfflineBrain(historySnapshot, userText, hasKey)
                if (reply != null) mood = RobotMood.HAPPY
            }
            if (reply == null && hasKey) {
                when (
                    val result = AiClient.ask(
                        settings = settings,
                        history = historySnapshot,
                        userPrompt = userText,
                        reportErrors = true,
                        batteryPercent = batteryPercent,
                        isCharging = isCharging
                    )
                ) {
                    is AiResult.Success -> {
                        reply = result.reply
                        action = result.action
                        mood = result.mood
                    }
                    is AiResult.Error -> {
                        reply = askOfflineBrain(historySnapshot, userText, hasKey)
                        if (reply == null) {
                            val message = if (
                                result.userMessage.contains("429") ||
                                result.userMessage.contains("حد")
                            ) {
                                "أنا تعبت شوية وخلصت طاقتي النهاردة يا صاحبي، جربني بعد شوية."
                            } else {
                                NoKeyRouting.spokenFailure(
                                    hasKey, masryDownloaded, smallDownloaded
                                )
                            }
                            KaeniStateHolder.update {
                                it.copy(lastReplyText = message, robotMood = RobotMood.SLEEPY)
                            }
                            showError(message, autoSleepMs = 4500L)
                            return@launch
                        }
                    }
                }
            }
            if (reply == null) {
                // Zero keys and the on-device brain could not answer:
                // say why out loud, never sleep silently.
                val message = NoKeyRouting.spokenFailure(
                    hasKey, masryDownloaded, smallDownloaded
                )
                KaeniStateHolder.update {
                    it.copy(lastReplyText = message, robotMood = RobotMood.SLEEPY)
                }
                showError(message, autoSleepMs = 4500L)
                return@launch
            }

            val finalReply = reply ?: return@launch
            conversationHistory.addLast(ChatMessage("user", userText))
            conversationHistory.addLast(ChatMessage("assistant", finalReply))
            while (conversationHistory.size > MAX_HISTORY_MESSAGES) {
                conversationHistory.removeFirst()
            }
            HabitStore.recordReply(userText, finalReply)
            KaeniStateHolder.update {
                it.copy(
                    lastReplyText = finalReply,
                    robotMood = mood ?: RobotMood.NEUTRAL
                )
            }
            speakAndAct(
                reply = finalReply,
                action = action,
                phoneActionsEnabled = settings.phoneActionsEnabled,
                allowFollowUp = settings.followUpListeningEnabled
            )
        }
    }

    /**
     * Speaks the reply first, THEN runs any UI-launching action so Kaeni never
     * gets cut off mid-sentence. If there is no action and the reply ends with
     * a question mark (؟), automatically opens the mic once for natural chat.
     */
    private fun speakAndAct(
        reply: String,
        action: PhoneAction?,
        phoneActionsEnabled: Boolean,
        allowFollowUp: Boolean
    ) {
        val executableAction = if (phoneActionsEnabled) action else null
        // Async skills: speak the short acknowledgement, fetch, then speak the result.
        if (executableAction != null && executableAction.type in ASYNC_ACTION_TYPES) {
            speak(reply, afterSpeech = {
                if (!isDestroyed) executeAsyncAction(executableAction)
            })
            return
        }
        val isInstantInternal = executableAction != null &&
            executableAction.type in setOf("FLASHLIGHT", "VOLUME", "REMEMBER", "ADD_NOTE", "ADD_REMINDER", "START_FOCUS", "STOP_FOCUS")
        if (isInstantInternal && executableAction != null) {
            executePendingAction(executableAction)
        }
        val shouldFollowUp = executableAction == null &&
            allowFollowUp &&
            reply.trim().endsWith("؟") &&
            (System.currentTimeMillis() - lastAutoFollowUpAtMs > AUTO_FOLLOW_UP_COOLDOWN_MS)

        val after: (() -> Unit)? = when {
            executableAction != null && !isInstantInternal -> {
                {
                    if (!isDestroyed) executePendingAction(executableAction)
                    scheduleReturnToSleep()
                }
            }
            shouldFollowUp -> {
                {
                    lastAutoFollowUpAtMs = System.currentTimeMillis()
                    if (!isDestroyed && !isMicBusyForCallOrRecording()) {
                        wakeAndListen()
                    } else {
                        scheduleReturnToSleep()
                    }
                }
            }
            else -> null
        }
        speak(reply, afterSpeech = after)
    }

    /** Weather / prayer / vision / read-screen: fetch off the main thread, then speak. */
    private fun executeAsyncAction(action: PhoneAction) {
        setState(RobotState.THINKING, "بيفكر")
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            val settings = settingsRepo.settings.value
            val spoken: String = try {
                when (action.type) {
                    "WEATHER" -> WeatherPrayer.spokenWeather(
                        AssistantPrefs.latitude, AssistantPrefs.longitude,
                        AssistantPrefs.cityName
                    )
                    "PRAYER_TIMES" -> WeatherPrayer.spokenPrayerTimes(
                        AssistantPrefs.latitude, AssistantPrefs.longitude
                    )
                    "NEXT_PRAYER" -> WeatherPrayer.spokenNextPrayer(
                        AssistantPrefs.latitude, AssistantPrefs.longitude
                    )
                    "READ_SCREEN" -> {
                        if (!KaeniAccessibilityService.isEnabled()) {
                            "خدمة التحكم الأعمق مش مفعّلة يا صاحبي. فعّلها من إعدادات كائني قسم التحكم الأعمق لو عايزني أقرا الشاشة."
                        } else {
                            val screenText = KaeniAccessibilityService.readScreenText()
                            if (screenText.isBlank()) {
                                "الشاشة مفيهاش نص أقراه يا صاحبي."
                            } else {
                                "اللي على الشاشة: $screenText"
                            }
                        }
                    }
                    "VISION_DESCRIBE", "VISION_READ" -> {
                        val key = settings.apiKey.trim()
                        when {
                            key.isBlank() ->
                                "محتاج مفتاح Gemini المجاني في الإعدادات عشان أشوف وأوصف يا صاحبي."
                            ContextCompat.checkSelfPermission(
                                this@KaeniService, Manifest.permission.CAMERA
                            ) != PackageManager.PERMISSION_GRANTED ->
                                "محتاج إذن الكاميرا يا صاحبي. فعّله من إعدادات كائني قسم الكاميرا."
                            else -> {
                                val jpeg = CameraCapture.captureJpeg(this@KaeniService)
                                if (jpeg == null) {
                                    "معرفتش أصور دلوقتي يا صاحبي، جرب تاني ووشي في المقدمة."
                                } else {
                                    val question = if (action.type == "VISION_READ") {
                                        "اقرا النص المكتوب في الصورة دي بالعربي زي ما هو، ولو مفيش نص قول مفيش نص واضح."
                                    } else {
                                        "اوصف اللي قدامك في جملة أو اتنين بالعامية المصرية."
                                    }
                                    val result = GeminiVision.describe(
                                        key, settings.modelName, jpeg, question
                                    )
                                    result.getOrElse {
                                        it.localizedMessage
                                            ?: "معرفتش أوصف الصورة دلوقتي يا صاحبي."
                                    }
                                }
                            }
                        }
                    }
                    else -> "الأمر ده مش معروف يا صاحبي."
                }
            } catch (e: Exception) {
                e.localizedMessage ?: "حصلت مشكلة يا صاحبي، جرب تاني."
            }
            if (isDestroyed) return@launch
            KaeniStateHolder.update {
                it.copy(lastReplyText = spoken, robotMood = RobotMood.HAPPY)
            }
            speak(spoken)
        }
    }

    private fun batteryState(): Pair<Int?, Boolean> {
        val intent = registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null to false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return percent to charging
    }

    private fun executePendingAction(action: PhoneAction) {
        when (val res = PhoneActionExecutor.execute(this, action)) {
            is ActionResult.Executed -> {
                KaeniStateHolder.update { it.copy(statusLabel = res.description) }
                if (action.type == "START_FOCUS" || action.type == "STOP_FOCUS") {
                    syncFocusTicker()
                }
                // Optional deeper control (off by default + accessibility
                // service must be enabled by the user): press Send in the
                // WhatsApp chat Kaeni just opened with the text ready.
                if ((action.type == "WHATSAPP_TO_NAME" || action.type == "OPEN_WHATSAPP") &&
                    AssistantPrefs.autoSendWhatsApp &&
                    KaeniAccessibilityService.isEnabled()
                ) {
                    mainHandler.postDelayed({
                        if (!isDestroyed) KaeniAccessibilityService.clickWhatsAppSend()
                    }, 1800L)
                }
            }
            is ActionResult.Failed -> {
                KaeniStateHolder.update {
                    it.copy(lastReplyText = res.reason, errorMessage = res.reason)
                }
            }
        }
    }

    private fun isMicBusyForCallOrRecording(): Boolean {
        if (micBusyByOther) return true
        return try {
            audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) {
            false
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        const val ACTION_START = "com.kaeni.assistant.action.START"
        const val ACTION_WAKE = "com.kaeni.assistant.action.WAKE"
        const val ACTION_SLEEP = "com.kaeni.assistant.action.SLEEP"
        const val ACTION_STOP = "com.kaeni.assistant.action.STOP"
        const val ACTION_TEST_TTS = "com.kaeni.assistant.action.TEST_TTS"
        const val ACTION_DOWNLOAD_OFFLINE_VOICE =
            "com.kaeni.assistant.action.DOWNLOAD_OFFLINE_VOICE"
        const val ACTION_DELETE_OFFLINE_VOICE =
            "com.kaeni.assistant.action.DELETE_OFFLINE_VOICE"
        const val EXTRA_VOICE_ENGINE = "com.kaeni.assistant.extra.VOICE_ENGINE"
        const val ACTION_CLEAR_HISTORY = "com.kaeni.assistant.action.CLEAR_HISTORY"
        const val ACTION_SYNC_SETTINGS = "com.kaeni.assistant.action.SYNC_SETTINGS"
        const val ACTION_ENROLL_WAKE_WORD = "com.kaeni.assistant.action.ENROLL_WAKE_WORD"
        const val ACTION_CLEAR_WAKE_TEMPLATES = "com.kaeni.assistant.action.CLEAR_WAKE_TEMPLATES"
        const val ACTION_ENROLL_NEGATIVE_WAKE = "com.kaeni.assistant.action.ENROLL_NEGATIVE_WAKE"
        const val ACTION_CLEAR_NEGATIVE_WAKE = "com.kaeni.assistant.action.CLEAR_NEGATIVE_WAKE"
        const val EXTRA_WAKE_PHRASE = "com.kaeni.assistant.extra.WAKE_PHRASE"
        const val ACTION_REMINDER = "com.kaeni.assistant.action.REMINDER"
        const val EXTRA_REMINDER_TEXT = "com.kaeni.assistant.extra.REMINDER_TEXT"
        const val ACTION_DOWNLOAD_OFFLINE_BRAIN =
            "com.kaeni.assistant.action.DOWNLOAD_OFFLINE_BRAIN"
        const val ACTION_DELETE_OFFLINE_BRAIN =
            "com.kaeni.assistant.action.DELETE_OFFLINE_BRAIN"
        const val ACTION_TEST_OFFLINE_BRAIN =
            "com.kaeni.assistant.action.TEST_OFFLINE_BRAIN"
        const val ACTION_TEST_NO_KEY =
            "com.kaeni.assistant.action.TEST_NO_KEY"

        private val ASYNC_ACTION_TYPES = setOf(
            "WEATHER", "PRAYER_TIMES", "NEXT_PRAYER",
            "VISION_DESCRIBE", "VISION_READ", "READ_SCREEN"
        )
        private const val NOTIFICATION_ID = 1001
        private const val DESK_RELAUNCH_DELAY_MS = 600L
        private const val DESK_RELAUNCH_ESCAPE_WINDOW_MS = 4_000L
        private const val DESK_RELAUNCH_SUPPRESS_MS = 5 * 60_000L
        private const val MAX_HISTORY_MESSAGES = 4
        private const val DUPLICATE_UTTERANCE_MS = 5_000L
        private const val MIC_BUSY_RECHECK_MS = 5_000L
        private const val CONVERSATION_RESET_MS = 3 * 60 * 1000L
        private const val MORNING_GREETING_DELAY_MS = 1_200L
        private const val MORNING_ANSWER_WINDOW_MS = 2 * 60 * 1000L
        private const val FIRST_UNLOCK_MIN_GAP_MS = 45 * 60 * 1000L
        private const val AUTO_FOLLOW_UP_COOLDOWN_MS = 12_000L

        fun sendAction(
            context: Context,
            action: String,
            wakePhrase: WakePhrase? = null,
            voiceEngine: VoiceEngine? = null
        ) {
            val intent = Intent(context, KaeniService::class.java).setAction(action)
            if (wakePhrase != null) {
                intent.putExtra(EXTRA_WAKE_PHRASE, wakePhrase.name)
            }
            if (voiceEngine != null) {
                intent.putExtra(EXTRA_VOICE_ENGINE, voiceEngine.name)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Android 12+ can refuse a background foreground-service start.
            }
        }
    }
}
