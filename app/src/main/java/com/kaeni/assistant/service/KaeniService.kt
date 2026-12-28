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
import com.kaeni.assistant.ai.LocalReplies
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.model.ChatMessage
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.wake.WakePhrase
import com.kaeni.assistant.wake.WakeWordEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Foreground Service keeping Kaeni alive even while the phone is locked:
 * - On-device wake-word engine (wake/WakeWordEngine) listening for
 *   «يا كائني» plus one user-chosen phrase (any word he names and
 *   enrolls; «يا كو» is only the default example), with the phone open
 *   in any app or locked with the screen off — no network, no key
 * - Android SpeechRecognizer (ar-EG) for command listening after waking,
 *   and as a screen-on fallback wake path before enrollment
 * - Zero-cost by default: local replies first, free-tier brains rotating
 *   on limit. Voice is the offline Egyptian model (tiny-voca, downloaded
 *   once from Settings) or the device voice only — no cloud TTS at all.
 * - Partial WakeLock while wake word is enabled + gentle screen wake over lock screen on call
 * - Desk mode is only an optional extra now (face stays on, dim); the
 *   phone can lock normally and the wake engine still hears the call.
 */
class KaeniService : Service(), TextToSpeech.OnInitListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var settingsRepo: SettingsRepository
    private lateinit var powerManager: PowerManager
    private lateinit var audioManager: AudioManager
    // True while another app is recording or a call is active: Kaeni
    // pauses wake listening instead of fighting for the microphone,
    // and resumes by itself when the mic is free again.
    @Volatile private var micBusyByOther = false
    private var micRecheckRunnable: Runnable? = null
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val otherRecording = configs.any { it.clientUid != android.os.Process.myUid() }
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
    private var wakeEngine: WakeWordEngine? = null
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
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
    // Duplicate-utterance guard: recognizer echoes / false wakes must
    // not send the same sentence to the brain twice.
    private var lastUtteranceText = ""
    private var lastUtteranceAtMs = 0L

    // Desk-mode relaunch bookkeeping: when we last brought the face back
    // over the lock, and until when to stay out of the way if the user
    // presses Power again right away (that means "really lock it").
    private var lastDeskRelaunchMs = 0L
    private var deskRelaunchSuppressedUntilMs = 0L
    private var deskRelaunchRunnable: Runnable? = null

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
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    syncWakeWordCpuLock()
                    if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
                        // Drop any half-dead recognizer session first.
                        if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                            stopRecognitionInternal()
                        }
                        maybeScheduleWakeWord()
                    }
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
        setupWakeLocks()
        initTts()
        refreshOfflineVoiceStatus()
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
                // Deliberate stop from the notification: remember it so
                // the revive-on-resume / task-removed logic stays out.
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
                maybeScheduleWakeWord()
            }
            ACTION_ENROLL_WAKE_WORD -> enrollWakeWordSample(phraseFromIntent(intent))
            ACTION_CLEAR_WAKE_TEMPLATES -> clearWakeTemplates(phraseFromIntent(intent))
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
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        wakeEngine?.stop()
        OfflineEgyptianVoice.close()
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
                    scheduleReturnToSleep()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    scheduleReturnToSleep()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    if (isDestroyed) return@post
                    scheduleReturnToSleep()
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
        engineOverride: VoiceEngine? = null
    ) {
        val settings = settingsRepo.settings.value
        val engine = engineOverride ?: settings.voiceEngine

        activeTtsJob?.cancel()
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
        setState(RobotState.THINKING, "بيجهز صوته…")
        activeTtsJob = serviceScope.launch {
            val wav = kotlinx.coroutines.withContext(Dispatchers.Default) {
                OfflineEgyptianVoice.synthesizeWav(
                    context = this@KaeniService,
                    text = text,
                    female = engine == VoiceEngine.OFFLINE_FEMALE,
                    speechRate = settings.speechRate
                )
            }
            if (isDestroyed || !isActive) return@launch
            if (wav != null) {
                KaeniStateHolder.update {
                    it.copy(activeVoiceEngineLabel = engine.label)
                }
                playAudioBytes(wav, "wav")
            } else {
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
            }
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
                refreshOfflineVoiceStatus(
                    "نزل واتأكد منه. اختار «مصري أوفلاين» راجل أو ست من فوق، " +
                        "وبعدها بيشتغل من غير نت خالص."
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

    private fun playAudioBytes(audioBytes: ByteArray, extension: String) {
        try {
            val outFile = File(cacheDir, "kaeni_reply.$extension")
            FileOutputStream(outFile).use { it.write(audioBytes) }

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
                    if (isDestroyed) {
                        stopMediaPlayer()
                        return@setOnPreparedListener
                    }
                    setState(RobotState.SPEAKING, "بيتكلم")
                    mp.start()
                }
                setOnCompletionListener {
                    mainHandler.post {
                        stopMediaPlayer()
                        if (!isDestroyed) scheduleReturnToSleep()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    mainHandler.post {
                        stopMediaPlayer()
                        if (!isDestroyed) scheduleReturnToSleep()
                    }
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
        } catch (_: Exception) {
            stopMediaPlayer()
            scheduleReturnToSleep(extraDelayMs = 2000L)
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
            scheduleReturnToSleep(extraDelayMs = 2600L)
            return
        }
        val utteranceId = UUID.randomUUID().toString()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        setState(RobotState.SPEAKING, "بيتكلم")
        val result = tts?.speak(egyptianizeForDeviceVoice(text), TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result == TextToSpeech.ERROR) {
            scheduleReturnToSleep(extraDelayMs = 2200L)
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
            spoken = spoken.replace(Regex("(?<=^|\s)" + Regex.escape(from) + "(?=\s|$|[.!؟?،])"), to)
        }
        return spoken.replace(Regex("\s+"), " ").trim()
    }

    private fun speakTestPhrase(engineOverride: VoiceEngine? = null) {
        mainHandler.post {
            acquireInteractionWakeLock()
            wakeEngine?.stop()
            cancelScheduledRunnables()
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            stopRecognitionInternal()
            val sample = "أهلاً يا عمو إسلام، أنا كائني، صاحي ومستنيك. الساعة دلوقتي واحدة ونص، تحب أعملك إيه؟"
            KaeniStateHolder.update {
                it.copy(lastUserText = "اختبار الصوت", lastReplyText = sample, errorMessage = "")
            }
            speak(sample, isTest = true, engineOverride = engineOverride)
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
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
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
            startRecognizer(RecognitionMode.COMMAND)
        }
    }

    fun goToSleep(clearError: Boolean = false) {
        mainHandler.post {
            if (isDestroyed) return@post
            cancelScheduledRunnables()
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            stopMediaPlayer()
            tts?.stop()
            stopRecognitionInternal()
            releaseInteractionWakeLock()
            releaseScreenWakeLock()
            KaeniStateHolder.update {
                it.copy(
                    partialTranscript = "",
                    rmsLevel = 0f,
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

    private fun showError(message: String, autoSleepMs: Long = 3800L) {
        KaeniStateHolder.update {
            it.copy(errorMessage = message, partialTranscript = "", rmsLevel = 0f)
        }
        setState(RobotState.ERROR, "فيه مشكلة")
        scheduleReturnToSleep(extraDelayMs = autoSleepMs)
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

            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> goToSleep(clearError = true)
                SpeechRecognizer.ERROR_AUDIO -> showError("مشكلة في الميكروفون، جرب تاني.")
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> showError("مفيش نت للتعرف على الصوت.")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> showError("صلاحية الميكروفون مطلوبة.")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> showError("الميكروفون مشغول لحظة، جرب تاني.")
                else -> goToSleep(clearError = true)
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
                goToSleep(clearError = true)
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
                wakeCustomTemplateCount = wakeEngine().templateCount(WakePhrase.CUSTOM)
            )
        }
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
                        wakeCustomTemplateCount = wakeEngine().templateCount(WakePhrase.CUSTOM)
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
            // Call or another app recording: pause, don't fight for the
            // mic, and re-check until it is free (the recording callback
            // also resumes us the moment the other recording stops).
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
        // Primary path: enrolled on-device engine. It hears «يا كائني»
        // and the user's own phrase with the phone open in any app or
        // locked with the screen off, which Google's SpeechRecognizer
        // cannot do. It runs whenever Kaeni is idle (SLEEPING state),
        // regardless of which app is in front.
        if (wakeEngine().templateCount > 0) {
            if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                stopRecognitionInternal()
            }
            wakeEngine().start()
            KaeniStateHolder.update { it.copy(isWakeListening = true) }
            return
        }
        // Fallback before enrollment: Google recognizer loop, which
        // only works with the screen on (or desk mode keeping it on).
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
        val wakeWords = (settingsRepo.settings.value.wakeWords
            .split(",", "،") +
            listOf("يا كائني", settingsRepo.settings.value.customWakePhraseName))
            .map { normalizeArabic(it) }
            .filter { it.isNotBlank() }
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

    private fun normalizeArabic(text: String): String {
        return text
            .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('ئ', 'ي')
            .replace('ؤ', 'و')
            .lowercase(Locale.getDefault())
            .trim()
    }

    // ---- AI processing ----

    private fun processUserUtterance(userText: String) {
        wakeEngine?.stop()
        val now = System.currentTimeMillis()
        if (userText.trim() == lastUtteranceText &&
            now - lastUtteranceAtMs < DUPLICATE_UTTERANCE_MS
        ) {
            goToSleep(clearError = true)
            return
        }
        lastUtteranceText = userText.trim()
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

        // Zero-cost first: everyday talk is answered on-device
        // instantly, without touching any API quota. Local exchanges
        // are NOT added to conversation history: they only inflated
        // the next brain request's input tokens.
        val (batteryPercent, isCharging) = batteryState()
        val local = LocalReplies.tryLocalReply(userText, batteryPercent, isCharging)
        if (local != null) {
            KaeniStateHolder.update { it.copy(lastReplyText = local.reply) }
            speak(local.reply)
            val localAction = local.action
            if (localAction != null && settings.phoneActionsEnabled) {
                mainHandler.postDelayed({
                    if (isDestroyed) return@postDelayed
                    executePendingAction(localAction)
                }, 1100L)
            }
            return
        }

        setState(RobotState.THINKING, "بيفكر")

        val historySnapshot = conversationHistory.toList()

        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            when (val result = AiClient.ask(settings, historySnapshot, userText)) {
                is AiResult.Success -> {
                    conversationHistory.addLast(ChatMessage("user", userText))
                    conversationHistory.addLast(ChatMessage("assistant", result.reply))
                    while (conversationHistory.size > MAX_HISTORY_MESSAGES) {
                        conversationHistory.removeFirst()
                    }
                    KaeniStateHolder.update { it.copy(lastReplyText = result.reply) }
                    speak(result.reply)
                    val action = result.action
                    if (action != null) {
                        mainHandler.postDelayed({
                            if (isDestroyed) return@postDelayed
                            executePendingAction(action)
                        }, 1100L)
                    }
                }
                is AiResult.Error -> {
                    KaeniStateHolder.update { it.copy(lastReplyText = result.userMessage) }
                    showError(result.userMessage, autoSleepMs = 4500L)
                }
            }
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
        const val EXTRA_WAKE_PHRASE = "com.kaeni.assistant.extra.WAKE_PHRASE"

        private const val NOTIFICATION_ID = 1001
        // Desk mode: brief pause so the Power press finishes, then the
        // face comes back. A second press inside the escape window
        // suppresses relaunching for a while (user really wants lock).
        private const val DESK_RELAUNCH_DELAY_MS = 600L
        private const val DESK_RELAUNCH_ESCAPE_WINDOW_MS = 4_000L
        private const val DESK_RELAUNCH_SUPPRESS_MS = 5 * 60_000L
        private const val MAX_HISTORY_MESSAGES = 4
        private const val DUPLICATE_UTTERANCE_MS = 5_000L
        private const val MIC_BUSY_RECHECK_MS = 5_000L
        private const val CONVERSATION_RESET_MS = 3 * 60 * 1000L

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
                // Android 12+ can refuse a background foreground-service
                // start (ForegroundServiceStartNotAllowedException) when
                // the app has neither the battery exemption nor the
                // overlay permission. Never crash over it: Kaeni revives
                // next time the app is opened.
            }
        }
    }
}

