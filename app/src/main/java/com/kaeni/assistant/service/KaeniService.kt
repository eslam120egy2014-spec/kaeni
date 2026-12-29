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
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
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
import com.kaeni.assistant.voice.GeminiTts
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.HabitStore
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.StructuredMemory
import com.kaeni.assistant.data.ActionLog
import com.kaeni.assistant.ai.TaskPlanner
import com.kaeni.assistant.ai.ReplyQuality
import com.kaeni.assistant.ai.ConversationFlow
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.SettingsRepository
import com.kaeni.assistant.model.ChatMessage
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.util.ArabicText
import com.kaeni.assistant.util.KaeniDiagnostics
import com.kaeni.assistant.model.AiProvider
import com.kaeni.assistant.wake.WakePhrase
import com.kaeni.assistant.wake.WakeWordEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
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
    // Last-resort guard: an exception escaping any service job must
    // reset the face and say so, never crash the process or leave
    // the face stuck in THINKING/SPEAKING forever.
    private val jobExceptionHandler = CoroutineExceptionHandler { _, error ->
        if (error is CancellationException) return@CoroutineExceptionHandler
        mainHandler.post {
            if (isDestroyed) return@post
            clearTransientFlags()
            showError("حصلت مشكلة مفاجئة يا صاحبي، جرب تاني.")
        }
    }
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + jobExceptionHandler
    )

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
                        // A call/recording taking the mic mid-command
                        // ends command listening too, not just wake
                        // listening; stale audio must not be processed
                        // after the call.
                        val wasCommandListening =
                            currentRecognitionMode == RecognitionMode.COMMAND ||
                                offlineListeningActive
                        stopRecognitionInternal()
                        cancelOfflineListening()
                        KaeniStateHolder.update {
                            it.copy(
                                isWakeListening = false,
                                wakeEngineStatus =
                                    "الميكروفون مشغول بمكالمة أو تسجيل تاني، هيرجع يسمع لوحده"
                            )
                        }
                        if (wasCommandListening) goToSleep(clearError = true)
                    } else {
                        maybeScheduleWakeWord()
                    }
                }
            }
        }
    }

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var recognitionGeneration = 0L
    private var recognizerWatchdog: Runnable? = null
    @Volatile private var lastRecognizerEventMs = 0L
    // Hearing-recovery bookkeeping («مسمعتكش كويس» loop): attempts
    // in this wake cycle, whether we already asked for the missing
    // part, loudest frame seen, and the last Midad recording facts
    // — together they classify every hearing failure in diagnostics.
    private var hearingAttempts = 0
    private var askedMissingPart = false
    private var peakCommandRmsDb = -2f
    @Volatile private var lastMidadHeardSpeech = false
    @Volatile private var lastMidadSpeechMs = 0L
    @Volatile private var lastMidadPeakRms = 0f
    @Volatile private var lastMidadSpeechGate = 0f
    @Volatile private var wakeEngine: WakeWordEngine? = null
    private var wakeEngineInitJob: Job? = null
    private val wakeEngineWaiters = mutableListOf<(WakeWordEngine) -> Unit>()
    private var wakeOpsJob: Job? = null
    private var templateReloadJob: Job? = null
    private var transientStopRunnable: Runnable? = null
    @Volatile private var enrollGeneration = 0L
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var currentUtteranceId: String? = null
    @Volatile private var speechGeneration = 0L
    private var speechWatchdog: Runnable? = null
    private var errorWatchdog: Runnable? = null
    @Volatile private var errorGeneration = 0L
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaPlayer: MediaPlayer? = null
    private var rmsAnimJob: Job? = null
    private var focusTickerJob: Job? = null
    @Volatile private var isTtsReady = false
    @Volatile private var ttsArabicAvailable = false
    @Volatile private var ttsIsEgyptian = false
    @Volatile private var currentDeviceUtteranceText: String? = null
    @Volatile private var currentDeviceUtteranceGen: Long = -1L
    @Volatile private var ttsReinitTried = false
    @Volatile private var isDestroyed = false
    @Volatile private var foregroundStarted = false
    // Offline (Midad) command recording: cancellable from any thread.
    @Volatile private var offlineRecorder: AudioRecord? = null
    @Volatile private var offlineListeningGeneration = 0L
    @Volatile private var offlineListeningActive = false
    private var lastDeliveredReminderId = -1L
    private var lastDeliveredReminderAtMs = 0L
    private var deskRelaunchRetryRunnable: Runnable? = null
    private var pendingFocusMessage: String? = null
    private var focusRetryRunnable: Runnable? = null

    private var activeAiJob: Job? = null
    private var activeTtsJob: Job? = null
    private var pendingSleepRunnable: Runnable? = null
    private var wakeRetryRunnable: Runnable? = null
    private var wakeListenRunnable: Runnable? = null
    @Volatile private var wakeListenGeneration = 0L
    private var currentRecognitionMode: RecognitionMode = RecognitionMode.NONE
    private var consecutiveWakeFailures = 0
    // Command endpointing («بيقاطعني… باخد نفسي بيجاوب»): last
    // partial / last loud frame of the current Google session, and
    // a held transcript waiting briefly for its continuation when
    // the recognizer endpointed before enough silence had passed.
    private var lastCommandPartial = ""
    private var lastCommandSpeechAtMs = 0L
    private var commandSpeechStartedAtMs = 0L
    private var pendingContinuationBase: String? = null
    private var continuationWaitRunnable: Runnable? = null
    // Wake re-arm watchdog + deduped reason logging («مش بيرد»).
    private var wakeWatchdogRunnable: Runnable? = null
    private var lastWakeBlockReason: String? = null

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
    @Volatile private var offlineVoiceFailedGen: Long = -1L
    @Volatile private var pendingPlanSteps: List<TaskPlanner.PlanStep>? = null
    @Volatile private var pendingPlanExpiresMs: Long = 0L

    // Desk-mode relaunch bookkeeping
    private var lastDeskRelaunchMs = 0L
    private var deskRelaunchSuppressedUntilMs = 0L
    private var deskRelaunchRunnable: Runnable? = null

    // Morning greeting / internal reminders / offline brain state.
    private var morningGreetingRunnable: Runnable? = null
    private var awaitingMorningAnswerUntilMs = 0L
    private var pendingAfterSpeech: (() -> Unit)? = null
    private val reminderQueue = ArrayDeque<Pair<String, Long>>()
    private var reminderSpeechActive = false
    private var reminderSpeechWatchdog: Runnable? = null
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
                    val gapMs = HabitStore.lastScreenOffMsOrNull()?.let { System.currentTimeMillis() - it } ?: 0L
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
            // Desk mode must come back on its own when the
            // suppression expires, not only on the next screen-on
            // (which may never come while the phone sits locked).
            deskRelaunchRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            val retry = Runnable {
                deskRelaunchRetryRunnable = null
                if (isDestroyed) return@Runnable
                val s = settingsRepo.settings.value
                if (s.deskModeEnabled && s.serviceEnabledByUser &&
                    !powerManager.isInteractive
                ) {
                    lastDeskRelaunchMs = 0L
                    scheduleDeskRelaunch()
                }
            }
            deskRelaunchRetryRunnable = retry
            mainHandler.postDelayed(retry, DESK_RELAUNCH_SUPPRESS_MS + 500L)
            return
        }
        deskRelaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            deskRelaunchRunnable = null
            if (isDestroyed) return@Runnable
            val s = settingsRepo.settings.value
            if (!s.deskModeEnabled || !s.serviceEnabledByUser) return@Runnable
            if (powerManager.isInteractive) return@Runnable
            if (isMicBusyForCallOrRecording()) {
                // Never steal the screen from a call; try again soon.
                scheduleDeskRelaunchRetry()
                return@Runnable
            }
            lastDeskRelaunchMs = System.currentTimeMillis()
            relaunchFaceOverLock()
        }
        deskRelaunchRunnable = r
        mainHandler.postDelayed(r, DESK_RELAUNCH_DELAY_MS)
    }

    private fun scheduleDeskRelaunchRetry() {
        deskRelaunchRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val retry = Runnable {
            deskRelaunchRetryRunnable = null
            if (isDestroyed) return@Runnable
            val s = settingsRepo.settings.value
            if (s.deskModeEnabled && s.serviceEnabledByUser &&
                !powerManager.isInteractive
            ) {
                scheduleDeskRelaunch()
            }
        }
        deskRelaunchRetryRunnable = retry
        mainHandler.postDelayed(retry, 30_000L)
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
        var launched = false
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(launch)
            launched = true
        } catch (_: Exception) {
        }
        if (!launched) {
            // Never fail silently: without the overlay permission
            // Android refuses the background launch, and the user
            // must be told which permission desk mode is missing.
            val canOverlay = try {
                Settings.canDrawOverlays(this)
            } catch (_: Exception) {
                false
            }
            KaeniStateHolder.update {
                it.copy(
                    wakeEngineStatus = if (canOverlay) {
                        "وضع المكتب معرفش يرجع بالوش فوق القفل، هيحاول تاني"
                    } else {
                        "وضع المكتب محتاج إذن الظهور فوق التطبيقات من الإعدادات عشان يرجع فوق القفل"
                    }
                )
            }
            scheduleDeskRelaunchRetry()
        }
        // Dedicated high-priority full-screen notification (separate ID
        // from the ongoing foreground service notification so Android 10+
        // and MIUI/HyperOS actually treat it as a fresh wake alert).
        postWakeFullScreenNotification(
            contentText = "كائني صاحي فوق شاشة القفل — ناديه أو دوس عليه"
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
        // Foreground first: Android gives a short deadline after
        // startForegroundService; disk inits before it risk
        // ForegroundServiceDidNotStartInTimeException on slow storage.
        runCatching { startForegroundSafe() }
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
        KaeniDiagnostics.init(this)
        KaeniDiagnostics.log("service_create")
        MemoryStore.init(this)
        StructuredMemory.init(this)
        ActionLog.init(this)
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
        // A refused foreground start (mic permission revoked,
        // Android 14 type enforcement) must not crash onCreate;
        // onStartCommand decides what happens next per action.
        val foregroundOk = startForegroundSafe()
        KaeniStateHolder.update {
            it.copy(
                isServiceRunning = foregroundOk,
                hasMicPermission = hasMicPermission()
            )
        }
        syncWakeWordCpuLock()
        // Wake-engine construction reads template files from disk:
        // off the main thread, then publish counts + start listening.
        ensureWakeEngine {
            publishWakeCounts()
            maybeScheduleWakeWord()
            syncWakeWordCpuLock()
        }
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
        val action = intent?.action
        if (action == ACTION_STOP) {
            // Stop first, foreground second: the old order called
            // startForeground before even looking at ACTION_STOP and
            // could crash the stop itself when the mic permission
            // had been revoked. startForegroundSafe never throws,
            // and attempting it satisfies the startForegroundService
            // contract when this stop arrived that way.
            settingsRepo.update { it.copy(serviceEnabledByUser = false) }
            stopAllListening()
            startForegroundSafe()
            stopSelf()
            return START_NOT_STICKY
        }
        val foregroundOk = startForegroundSafe()
        if (!foregroundOk && !foregroundStarted) {
            // Never became foreground: Android will kill us anyway.
            // Deliver a reminder by notification, say why for the
            // rest, and stop instead of crashing or hanging.
            KaeniStateHolder.update {
                it.copy(
                    isServiceRunning = false,
                    hasMicPermission = hasMicPermission(),
                    errorMessage = "محتاج صلاحية الميكروفون عشان أشتغل في الخلفية."
                )
            }
            if (action == ACTION_REMINDER) {
                deliverReminderByNotification(
                    text = intent.getStringExtra(EXTRA_REMINDER_TEXT).orEmpty(),
                    reminderId = intent.getLongExtra(EXTRA_REMINDER_ID, -1L)
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }
        KaeniStateHolder.update {
            it.copy(isServiceRunning = true, hasMicPermission = hasMicPermission())
        }
        val enabledByUser = settingsRepo.settings.value.serviceEnabledByUser
        when (action) {
            ACTION_START, null -> {
                // Sticky restart / stale start after a deliberate
                // stop must not resurrect listening.
                if (enabledByUser) {
                    syncWakeWordCpuLock()
                    maybeScheduleWakeWord()
                } else {
                    maybeStopTransientService()
                }
            }
            ACTION_WAKE -> {
                if (enabledByUser) {
                    wakeAndListen()
                } else {
                    maybeStopTransientService()
                }
            }
            ACTION_SLEEP -> goToSleep(clearError = true)
            ACTION_TEST_TTS -> speakTestPhrase(
                intent.getStringExtra(EXTRA_VOICE_ENGINE)
                    ?.let { name -> VoiceEngine.entries.firstOrNull { it.name == name } }
            )
            ACTION_DOWNLOAD_OFFLINE_VOICE -> downloadOfflineVoice()
            ACTION_CANCEL_DOWNLOAD -> {
                offlineDownloadJob?.cancel()
                offlineBrainDownloadJob?.cancel()
            }
            ACTION_DELETE_OFFLINE_VOICE -> deleteOfflineVoice()
            ACTION_CLEAR_HISTORY -> {
                conversationHistory.clear()
                maybeStopTransientService()
            }
            ACTION_SYNC_SETTINGS -> {
                syncWakeWordCpuLock()
                KaeniStateHolder.update {
                    it.copy(hasMicPermission = hasMicPermission())
                }
                if (!hasMicPermission()) {
                    // Revoked while running: stop every mic user now.
                    stopAllListening()
                    KaeniStateHolder.update {
                        it.copy(
                            isWakeListening = false,
                            wakeEngineStatus =
                                "صلاحية الميكروفون اتسحبت، الصحيان واقف لحد ما ترجعها"
                        )
                    }
                }
                // Counts shown in Settings must come from the
                // templates actually stored on disk. Reloading reads
                // files: off the main thread so Settings never freezes.
                ensureWakeEngine { engine ->
                    templateReloadJob?.cancel()
                    templateReloadJob = serviceScope.launch(Dispatchers.IO) {
                        try {
                            engine.reloadTemplates()
                        } catch (_: Exception) {
                        }
                        mainHandler.post {
                            if (isDestroyed) return@post
                            publishWakeCounts()
                            maybeScheduleWakeWord()
                            maybeStopTransientService()
                        }
                    }
                }
            }
            ACTION_ENROLL_WAKE_WORD -> enrollWakeWordSample(phraseFromIntent(intent))
            ACTION_CLEAR_WAKE_TEMPLATES -> clearWakeTemplates(phraseFromIntent(intent))
            ACTION_ENROLL_NEGATIVE_WAKE -> enrollNegativeWakeSample()
            ACTION_CLEAR_NEGATIVE_WAKE -> clearNegativeWakeSamples()
            ACTION_REMINDER -> speakReminder(
                text = intent.getStringExtra(EXTRA_REMINDER_TEXT).orEmpty(),
                reminderId = intent.getLongExtra(EXTRA_REMINDER_ID, -1L)
            )
            ACTION_DOWNLOAD_OFFLINE_BRAIN -> downloadOfflineBrain()
            ACTION_DELETE_OFFLINE_BRAIN -> deleteOfflineBrain()
            ACTION_TEST_OFFLINE_BRAIN -> testOfflineBrain()
            ACTION_TEST_NO_KEY -> testNoKeyMode()
            else -> maybeStopTransientService()
        }
        return if (settingsRepo.settings.value.serviceEnabledByUser) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    /** Stop wake engine + recognizer + offline recording together. */
    private fun stopAllListening() {
        clearPendingContinuation()
        wakeEngine?.stop()
        stopRecognitionInternal()
        cancelOfflineListening()
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeRetryRunnable = null
        micRecheckRunnable?.let { mainHandler.removeCallbacks(it) }
        micRecheckRunnable = null
    }

    /**
     * Settings/test/download/reminder actions may create the
     * service while the user has deliberately stopped it. They run,
     * but the service must not then stay alive (or start listening)
     * as if the user had enabled it: once idle, stop.
     */
    private fun maybeStopTransientService() {
        if (isDestroyed) return
        if (settingsRepo.settings.value.serviceEnabledByUser) return
        transientStopRunnable?.let { mainHandler.removeCallbacks(it) }
        val check = Runnable {
            transientStopRunnable = null
            if (isDestroyed) return@Runnable
            if (settingsRepo.settings.value.serviceEnabledByUser) return@Runnable
            val state = KaeniStateHolder.uiState.value
            val busy = state.isEnrollingWakeWord ||
                state.offlineVoiceDownloading ||
                state.offlineBrainDownloading ||
                activeAiJob?.isActive == true ||
                activeTtsJob?.isActive == true ||
                offlineDownloadJob?.isActive == true ||
                offlineBrainDownloadJob?.isActive == true ||
                wakeOpsJob?.isActive == true ||
                templateReloadJob?.isActive == true ||
                state.robotState == RobotState.LISTENING ||
                state.robotState == RobotState.THINKING ||
                state.robotState == RobotState.SPEAKING
            if (busy) {
                // Re-check shortly: whoever is busy will finish and
                // the transient service then stops itself.
                maybeStopTransientService()
                return@Runnable
            }
            stopAllListening()
            syncWakeWordCpuLock()
            stopSelf()
        }
        transientStopRunnable = check
        mainHandler.postDelayed(check, 600L)
    }

    private fun clearTransientFlags() {
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = false,
                wakeEnrollingPhraseName = "",
                offlineVoiceDownloading = false,
                offlineVoiceProgress = 0f,
                offlineBrainDownloading = false,
                offlineBrainProgress = 0f,
                isWakeListening = false,
                rmsLevel = 0f
            )
        }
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
        enrollGeneration++
        speechGeneration++
        errorGeneration++
        wakeListenGeneration++
        wakeListenRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeListenRunnable = null
        cancelWakeNotification(this)
        try {
            audioManager.unregisterAudioRecordingCallback(recordingCallback)
        } catch (_: Exception) {
        }
        micRecheckRunnable?.let { mainHandler.removeCallbacks(it) }
        micRecheckRunnable = null
        deskRelaunchRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        deskRelaunchRetryRunnable = null
        focusRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        focusRetryRunnable = null
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        speechWatchdog = null
        errorWatchdog?.let { mainHandler.removeCallbacks(it) }
        errorWatchdog = null
        recognizerWatchdog?.let { mainHandler.removeCallbacks(it) }
        recognizerWatchdog = null
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
        cancelScheduledRunnables()
        morningGreetingRunnable?.let { mainHandler.removeCallbacks(it) }
        morningGreetingRunnable = null
        pendingAfterSpeech = null
        pendingFocusMessage = null
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        focusTickerJob?.cancel()
        offlineBrainDownloadJob?.cancel()
        offlineDownloadJob?.cancel()
        wakeOpsJob?.cancel()
        templateReloadJob?.cancel()
        transientStopRunnable?.let { mainHandler.removeCallbacks(it) }
        transientStopRunnable = null
        wakeEngineInitJob?.cancel()
        wakeEngineWaiters.clear()
        cancelWakeWatchdog()
        stopAllListening()
        // Close every engine, off the main thread: MasryBrain and
        // OfflineStt were never closed, and voice close() can block.
        Thread {
            runCatching { OfflineEgyptianVoice.close() }
            runCatching { OfflineBrain.close() }
            runCatching { MasryBrain.close() }
            runCatching { OfflineStt.close() }
        }.start()
        destroySpeechRecognizer()
        stopMediaPlayer()
        abandonAudioFocus()
        val engine = tts
        tts = null
        isTtsReady = false
        currentUtteranceId = null
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Exception) {
        }
        releaseAllWakeLocks()
        foregroundStarted = false
        serviceScope.cancel()
        // Enrollment/download flags must never outlive the service:
        // a stuck "downloading/enrolling" flag blocked the Settings
        // buttons forever after a kill.
        KaeniStateHolder.update {
            it.copy(
                isServiceRunning = false,
                isWakeListening = false,
                isEnrollingWakeWord = false,
                wakeEnrollingPhraseName = "",
                offlineVoiceDownloading = false,
                offlineVoiceProgress = 0f,
                offlineBrainDownloading = false,
                offlineBrainProgress = 0f,
                hasMicPermission = hasMicPermission(),
                robotState = RobotState.SLEEPING,
                robotMood = RobotMood.NEUTRAL,
                statusLabel = "نايم",
                rmsLevel = 0f
            )
        }
        super.onDestroy()
    }

    /**
     * Never throws. With the mic permission we claim the microphone
     * type; without it (revoked, or not yet granted) Android 14+
     * refuses that type, so fall back to a plain foreground start
     * and report failure honestly instead of crashing.
     */
    private fun startForegroundSafe(): Boolean {
        val notification = try {
            buildNotification(
                KaeniStateHolder.uiState.value.robotState,
                fullScreenWake = false
            )
        } catch (_: Exception) {
            return foregroundStarted
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                foregroundStarted = true
                return true
            } catch (_: Exception) {
                // Fall through to the plain attempt below.
            }
        }
        return try {
            startForeground(NOTIFICATION_ID, notification)
            foregroundStarted = true
            true
        } catch (_: Exception) {
            foregroundStarted
        }
    }

    private fun updateNotification(state: RobotState, fullScreenWake: Boolean = false) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(state, fullScreenWake))
        } catch (_: Exception) {
        }
    }

    /**
     * Separate transient notification for waking the face over the lock screen.
     * On Android 10–15 and MIUI/HyperOS, calling notify() on the existing ongoing
     * foreground service notification ID silently updates text without firing
     * the full-screen intent; a fresh ID with CATEGORY_ALARM actually triggers it.
     */
    private fun postWakeFullScreenNotification(contentText: String) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
            val openAppPending = PendingIntent.getActivity(
                this,
                404,
                openAppIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val wakeNotification = NotificationCompat.Builder(this, KaeniApp.WAKE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_kaeni)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(contentText)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setTimeoutAfter(12_000L)
                .setContentIntent(openAppPending)
                .setFullScreenIntent(openAppPending, true)
                .setColor(0xFFBBE0FF.toInt())
                .build()
            manager.notify(WAKE_NOTIFICATION_ID, wakeNotification)
        } catch (_: Exception) {
        }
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
                val ui = KaeniStateHolder.uiState.value
                val enrolledNames = buildList {
                    if (ui.wakeTemplateCount > 0) add("يا كائني")
                    if (ui.wakeCustomTemplateCount > 0) add(s.customWakePhraseName)
                }
                when {
                    s.wakeWordEnabled && enrolledNames.isNotEmpty() ->
                        "بيسمع " + enrolledNames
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
                val engineLabel = when {
                    s.useGeminiTts && AiClient.geminiApiKey(s).isNotEmpty() &&
                        (!s.geminiTtsChoiceExplicit ||
                            s.voiceEngine == VoiceEngine.GEMINI) ->
                        "Gemini TTS · ${s.geminiTtsModel} · ${s.geminiTtsVoice}"
                    s.voiceEngine == VoiceEngine.GEMINI ->
                        "Gemini TTS (محتاج مفتاح Gemini ونت، البديل الأوفلاين/الجهاز)"
                    else -> when (s.voiceEngine) {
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
                    VoiceEngine.GEMINI -> "Gemini TTS"
                    }
                }
                KaeniStateHolder.update { it.copy(activeVoiceEngineLabel = engineLabel) }
                wakeEngine?.setSensitivity(s.wakeSensitivity)
                wakeEngine?.setCustomPhraseName(s.customWakePhraseName)
                if (!s.serviceEnabledByUser) {
                    // Deliberate stop wins over every wake toggle.
                    stopAllListening()
                    KaeniStateHolder.update { it.copy(isWakeListening = false) }
                    syncWakeWordCpuLock()
                }
                val wakeEnabledNow = s.serviceEnabledByUser &&
                    (s.wakeWordEnabled || s.deskModeEnabled)
                if (wakeEnabledNow != lastWakeEnabled) {
                    lastWakeEnabled = wakeEnabledNow
                    syncWakeWordCpuLock()
                    if (KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING) {
                        maybeScheduleWakeWord()
                    }
                    updateNotification(KaeniStateHolder.uiState.value.robotState)
                } else if (wakeEnabledNow &&
                    KaeniStateHolder.uiState.value.robotState ==
                        RobotState.SLEEPING &&
                    wakeEngine?.isRunning != true &&
                    currentRecognitionMode != RecognitionMode.WAKE_WORD &&
                    wakeRetryRunnable == null &&
                    micRecheckRunnable == null
                ) {
                    // Sleeping and enabled but nothing is listening
                    // (engine died, a re-arm path was missed): any
                    // settings touch re-arms instead of staying deaf.
                    maybeScheduleWakeWord()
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
            // Always re-acquire: with referenceCounted=false this
            // renews the timeout, so a long conversation cannot lose
            // the lock mid-sentence because the first acquire aged out.
            interactionWakeLock?.acquire(120_000L)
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
        return s.serviceEnabledByUser && (s.wakeWordEnabled || s.deskModeEnabled)
    }

    private fun syncWakeWordCpuLock() {
        try {
            // Bounded and only when it is actually needed: screen
            // off, wake listening enabled by the user, mic granted,
            // and templates enrolled (the recognizer fallback cannot
            // hear with the screen off, so holding the CPU for it
            // was pure battery drain). The timeout is renewed by
            // screen events / scheduling calls while listening.
            val needed = isWakeListeningEnabled() && hasMicPermission() &&
                !powerManager.isInteractive &&
                (wakeEngine?.templateCount ?: 0) > 0 &&
                KaeniStateHolder.uiState.value.robotState == RobotState.SLEEPING
            if (needed) {
                wakeWordCpuLock?.acquire(WAKE_CPU_LOCK_TIMEOUT_MS)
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
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        val decision = WakeFaceGate.decide(
            wakeScreenOnCall = settingsRepo.settings.value.wakeScreenOnCall,
            screenInteractive = powerManager.isInteractive,
            keyguardLocked = keyguard?.isKeyguardLocked == true
        )
        if (decision != WakeFaceGate.Decision.LAUNCH_FACE) {
            // Unlocked phone in his hand: listen and reply, but never
            // throw the face over what he is doing. The old gate used
            // time since he last talked to Kaeni, which says nothing
            // about phone use, so false wakes still opened the app.
            if (decision == WakeFaceGate.Decision.LISTEN_ONLY) {
                KaeniDiagnostics.log("wake_face_gated_unlocked_use")
            }
            return
        }
        val launch = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        if (powerManager.isInteractive) {
            // Locked but screen on: show over the lock screen.
            try {
                startActivity(launch)
            } catch (_: Exception) {
                postWakeFullScreenNotification("كائني صاحي وبيسمعك — دوس هنا")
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
            screenWakeLock?.acquire(20_000L)
        } catch (_: Exception) {
        }
        var launched = false
        try {
            startActivity(launch)
            launched = true
        } catch (_: Exception) {
        }
        // Always post the dedicated high-priority full-screen notification
        // as a reliable path over the lock screen (especially on Android 14+ / HyperOS).
        postWakeFullScreenNotification("كائني صاحي فوق شاشة القفل وبيسمعك")
        if (!launched) {
            val canOverlay = try {
                Settings.canDrawOverlays(this)
            } catch (_: Exception) {
                false
            }
            val canFsi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
                } catch (_: Exception) {
                    false
                }
            } else {
                true
            }
            if (!canOverlay && !canFsi) {
                KaeniStateHolder.update {
                    it.copy(
                        wakeEngineStatus =
                            "عشان الوش يظهر فوق القفل فعّل «الظهور فوق التطبيقات» و«إشعارات بملء الشاشة» من الإعدادات"
                    )
                }
            }
        }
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
        if (isDestroyed) {
            // Init finished after teardown: shut this engine down
            // instead of leaking it as ready on a dead service.
            try {
                tts?.shutdown()
            } catch (_: Exception) {
            }
            tts = null
            isTtsReady = false
            ttsArabicAvailable = false
            ttsIsEgyptian = false
            return
        }
        if (status != TextToSpeech.SUCCESS) {
            isTtsReady = false
            ttsArabicAvailable = false
            ttsIsEgyptian = false
            KaeniDiagnostics.log("tts_init_failed", "status=$status")
            if (!ttsReinitTried) {
                ttsReinitTried = true
                mainHandler.postDelayed({ if (!isDestroyed) initTts() }, 3000L)
            }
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
            // Only the CURRENT utterance may move the face: a stale
            // onDone from a flushed/interrupted sentence used to
            // finish (and sleep through) the newer speech.
            private fun isCurrent(utteranceId: String?): Boolean =
                utteranceId != null && utteranceId == currentUtteranceId

            override fun onStart(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed || !isCurrent(utteranceId)) return@post
                    setState(RobotState.SPEAKING, "بيتكلم")
                }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed || !isCurrent(utteranceId)) return@post
                    currentUtteranceId = null
                    currentDeviceUtteranceText = null
                    currentDeviceUtteranceGen = -1L
                    finishSpeech()
                }
            }

            private fun handleError(utteranceId: String?) {
                mainHandler.post {
                    if (isDestroyed || !isCurrent(utteranceId)) return@post
                    val text = currentDeviceUtteranceText
                    val gen = currentDeviceUtteranceGen
                    currentUtteranceId = null
                    currentDeviceUtteranceText = null
                    currentDeviceUtteranceGen = -1L
                    KaeniDiagnostics.log("device_tts_utterance_error")
                    // A device-TTS error after speech started must
                    // not swallow the reply: say it with the offline
                    // Egyptian voice when available (one-way; the
                    // offline-failed generation guard prevents loops).
                    if (!text.isNullOrBlank() && gen == speechGeneration &&
                        offlineVoiceFailedGen != gen &&
                        OfflineEgyptianVoice.isDownloaded(this@KaeniService)
                    ) {
                        speak(
                            text,
                            engineOverride = VoiceEngine.OFFLINE_MALE,
                            afterSpeech = pendingAfterSpeech
                        )
                    } else {
                        finishSpeech()
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = handleError(utteranceId)

            override fun onError(utteranceId: String?, errorCode: Int) =
                handleError(utteranceId)
        })

        isTtsReady = true
        ttsArabicAvailable = chosen != null
        ttsIsEgyptian = chosen?.country == "EG"
        KaeniDiagnostics.log(
            "tts_ready",
            "arabic=${chosen != null} egyptian=$ttsIsEgyptian"
        )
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
        if (isDestroyed) return
        if (SpeechSequencePolicy.mustCancelPendingSleep(speechStarting = true)) {
            pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSleepRunnable = null
        }
        val settings = settingsRepo.settings.value
        val engine = engineOverride ?: settings.voiceEngine
        val gen = ++speechGeneration
        pendingAfterSpeech = afterSpeech

        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        stopMediaPlayer()
        currentUtteranceId = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        // Speaking and listening never share the mic: wake engine,
        // recognizer and offline recording all stop first, so Kaeni
        // cannot hear (and obey) his own voice or fight a call.
        stopAllListening()
        KaeniStateHolder.update { it.copy(isWakeListening = false) }
        acquireInteractionWakeLock()
        requestAudioFocus()
        scheduleSpeechWatchdog(gen, text)

        val offlineDownloaded = OfflineEgyptianVoice.isDownloaded(this)
        if ((engine == VoiceEngine.OFFLINE_MALE ||
                engine == VoiceEngine.OFFLINE_FEMALE) &&
            !offlineDownloaded && isTest
        ) {
            KaeniStateHolder.update {
                it.copy(
                    errorMessage =
                        "الصوت المصري الأوفلاين لسه ما اتحملش. " +
                            "حمّله من الإعدادات الأول (حوالي ٢٧ ميجا مرة واحدة)."
                )
            }
        }
        // Gemini TTS first (0.14.4): default when the toggle is
        // on, a Gemini key exists and there is network — unless
        // the user explicitly picked another engine. An explicit
        // test/override of GEMINI tries it even if the toggle is
        // off. Failure BEFORE any audio falls back to tiny-voca,
        // then device; never a voice switch mid-sentence.
        val geminiKey = AiClient.geminiApiKey(settings)
        val wantGemini = if (engineOverride == VoiceEngine.GEMINI) {
            geminiKey.isNotEmpty() && hasInternet() &&
                GeminiTts.cooldownRemainingMs() == 0L
        } else if (engineOverride != null) {
            false
        } else {
            GeminiTtsPolicy.shouldUseGemini(
                useGeminiTts = settings.useGeminiTts,
                choiceExplicit = settings.geminiTtsChoiceExplicit,
                requested = engine,
                hasGeminiKey = geminiKey.isNotEmpty(),
                hasNetwork = hasInternet(),
                cooldownActive = GeminiTts.cooldownRemainingMs() > 0L
            )
        }
        if (wantGemini) {
            scheduleSpeechWatchdog(gen, text, extraMs = 40_000L)
            speakWithGeminiTts(text, settings, engine, gen, isTest)
            return
        }
        if (engine == VoiceEngine.GEMINI && isTest) {
            KaeniStateHolder.update {
                it.copy(
                    errorMessage = when {
                        geminiKey.isEmpty() ->
                            "صوت Gemini محتاج مفتاح Gemini في الإعدادات، " +
                                "فقال العينة بالصوت البديل."
                        !hasInternet() ->
                            "مفيش نت دلوقتي، فقال العينة بالصوت البديل. " +
                                "Gemini هيشتغل أول ما النت يرجع."
                        else ->
                            "Gemini TTS في تبريد مؤقت (حد الاستخدام)، " +
                                "فقال العينة بالصوت البديل."
                    }
                )
            }
        }

        // Never silent when a usable voice exists, and Egyptian
        // first: SpeechEnginePolicy is the single tested decision
        // for offline-Egyptian vs device vs text-only. A downloaded
        // offline voice beats a device TTS that is not ready, has
        // no Arabic, or only has MSA (ar-SA) — MSA reading Egyptian
        // words is exactly «العربي بايظ في النطق».
        val speechEngine = SpeechEnginePolicy.decide(
            requested = engine,
            offlineDownloaded = offlineDownloaded,
            offlineFailedThisUtterance = offlineVoiceFailedGen == gen,
            deviceReady = isTtsReady && tts != null,
            deviceArabicAvailable = ttsArabicAvailable,
            deviceIsEgyptian = ttsIsEgyptian
        )
        when (speechEngine) {
            SpeechEnginePolicy.Engine.DEVICE -> {
                speakWithDeviceTts(text, gen)
                return
            }
            SpeechEnginePolicy.Engine.TEXT_ONLY -> {
                speakTextOnly(text, gen)
                return
            }
            SpeechEnginePolicy.Engine.GEMINI -> {
                // Unreachable: Gemini is decided before this policy.
                // Treat as offline fallback if it ever appears.
                if (engine != VoiceEngine.OFFLINE_FEMALE) {
                    speak(text, isTest, VoiceEngine.OFFLINE_MALE, afterSpeech)
                    return
                }
            }
            SpeechEnginePolicy.Engine.OFFLINE_EGYPTIAN -> {
                if (engine == VoiceEngine.DEVICE || engine == VoiceEngine.GEMINI) {
                    KaeniDiagnostics.log("speak_fallback_offline_voice")
                    speak(text, isTest, VoiceEngine.OFFLINE_MALE, afterSpeech)
                    return
                }
            }
        }

        val sentences = OfflineEgyptianVoice.splitSentences(text)
            .ifEmpty { listOf(text) }
        val isFemale = engine == VoiceEngine.OFFLINE_FEMALE

        setState(RobotState.THINKING, "بيجهز صوته…")
        activeTtsJob = serviceScope.launch {
            try {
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
                    val currentAudio = try {
                        nextDeferred.await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (isDestroyed || !isActive || gen != speechGeneration) return@launch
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
                    val played = if (currentAudio != null) {
                        KaeniStateHolder.update {
                            it.copy(activeVoiceEngineLabel = engine.label)
                        }
                        playSynthesizedChunkAndAwait(currentAudio, index = i, gen = gen)
                    } else {
                        false
                    }
                    if (isDestroyed || !isActive || gen != speechGeneration) return@launch
                    if (played) {
                        playedAny = true
                    } else {
                        // A failed sentence — first OR later — must
                        // not silently swallow the rest of the reply:
                        // the device voice says everything from here.
                        if (isTest && !playedAny && i == 0) {
                            KaeniStateHolder.update {
                                it.copy(
                                    errorMessage =
                                        "الصوت الأوفلاين معرفش ينطق الجملة دي، " +
                                            "فقالها بصوت الجهاز."
                                )
                            }
                        }
                        offlineVoiceFailedGen = gen
                        speakWithDeviceTts(
                            sentences.drop(i).joinToString(" "),
                            gen
                        )
                        return@launch
                    }
                }
                if (!isDestroyed && isActive && gen == speechGeneration) {
                    rmsAnimJob?.cancel()
                    KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
                    finishSpeech()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed && gen == speechGeneration) {
                    speakWithDeviceTts(text, gen)
                }
            }
        }
    }

    /**
     * Gemini TTS speech: synthesise sentence by sentence (next
     * sentence prefetched while the current plays), play through
     * the same MediaPlayer path as tiny-voca. Any failure before
     * the first audible sample falls back whole-reply to
     * tiny-voca/device; a failure after speech started stops
     * cleanly instead of switching voice mid-reply.
     */
    private fun speakWithGeminiTts(
        text: String,
        settings: KaeniSettings,
        requestedEngine: VoiceEngine,
        gen: Long,
        isTest: Boolean
    ) {
        val sentences = OfflineEgyptianVoice.splitSentences(text)
            .ifEmpty { listOf(text) }
        setState(RobotState.THINKING, "بيجهز صوته…")
        KaeniStateHolder.update {
            it.copy(
                activeVoiceEngineLabel =
                    "Gemini TTS · ${settings.geminiTtsModel} · ${settings.geminiTtsVoice}"
            )
        }
        activeTtsJob = serviceScope.launch {
            var playedAny = false
            try {
                var nextDeferred = async {
                    GeminiTts.synthesize(
                        apiKey = AiClient.geminiApiKey(settings),
                        model = settings.geminiTtsModel,
                        voice = settings.geminiTtsVoice,
                        style = settings.geminiTtsStyle,
                        text = sentences[0]
                    )
                }
                for (i in sentences.indices) {
                    val result = nextDeferred.await()
                    if (isDestroyed || !isActive || gen != speechGeneration) {
                        return@launch
                    }
                    if (i + 1 < sentences.size) {
                        val nextSentence = sentences[i + 1]
                        nextDeferred = async {
                            GeminiTts.synthesize(
                                apiKey = AiClient.geminiApiKey(settings),
                                model = settings.geminiTtsModel,
                                voice = settings.geminiTtsVoice,
                                style = settings.geminiTtsStyle,
                                text = nextSentence
                            )
                        }
                    }
                    val audio = result.getOrNull()
                    if (audio == null) {
                        KaeniDiagnostics.log(
                            "gemini_tts_fallback",
                            "sentence=$i playedAny=$playedAny " +
                                "err=${result.exceptionOrNull()?.message}"
                        )
                        if (!playedAny) {
                            if (isTest) {
                                KaeniStateHolder.update {
                                    it.copy(
                                        errorMessage =
                                            "Gemini TTS معرفش ينطق دلوقتي، " +
                                                "فقالها بالصوت البديل. " +
                                                GeminiTts.statusLabel()
                                    )
                                }
                            }
                            val fallback = GeminiTtsPolicy.fallbackEngine(
                                requestedEngine,
                                OfflineEgyptianVoice.isDownloaded(this@KaeniService)
                            )
                            speak(
                                text,
                                isTest = isTest,
                                engineOverride = fallback,
                                afterSpeech = pendingAfterSpeech
                            )
                        } else {
                            // Already speaking in Gemini's voice:
                            // stop, never switch mid-reply.
                            finishSpeech()
                        }
                        return@launch
                    }
                    var started = false
                    val played = playSynthesizedChunkAndAwait(
                        OfflineEgyptianVoice.SynthesizedAudio(
                            wavBytes = audio.wavBytes,
                            rmsEnvelope = GeminiTts.rmsEnvelope(
                                audio.wavBytes, audio.sampleRate
                            )
                        ),
                        index = 100 + i,
                        gen = gen,
                        onStarted = { started = true }
                    )
                    if (isDestroyed || !isActive || gen != speechGeneration) {
                        return@launch
                    }
                    if (played) {
                        playedAny = true
                    } else if (started || playedAny) {
                        finishSpeech()
                        return@launch
                    } else {
                        val fallback = GeminiTtsPolicy.fallbackEngine(
                            requestedEngine,
                            OfflineEgyptianVoice.isDownloaded(this@KaeniService)
                        )
                        speak(
                            text,
                            isTest = isTest,
                            engineOverride = fallback,
                            afterSpeech = pendingAfterSpeech
                        )
                        return@launch
                    }
                }
                if (!isDestroyed && isActive && gen == speechGeneration) {
                    rmsAnimJob?.cancel()
                    KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
                    finishSpeech()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed && gen == speechGeneration && !playedAny) {
                    val fallback = GeminiTtsPolicy.fallbackEngine(
                        requestedEngine,
                        OfflineEgyptianVoice.isDownloaded(this@KaeniService)
                    )
                    speak(
                        text,
                        isTest = isTest,
                        engineOverride = fallback,
                        afterSpeech = pendingAfterSpeech
                    )
                } else if (!isDestroyed && gen == speechGeneration) {
                    finishSpeech()
                }
            }
        }
    }

    /**
     * If neither TTS nor MediaPlayer ever reports completion (lost
     * callback, hung synthesis), force the speech lifecycle to
     * finish instead of leaving the face stuck forever.
     */
    private fun scheduleSpeechWatchdog(gen: Long, text: String, extraMs: Long = 0L) {
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        val estimateMs = (15_000L + extraMs + text.length * 300L).coerceIn(20_000L, 340_000L)
        val watchdog = Runnable {
            speechWatchdog = null
            if (isDestroyed || gen != speechGeneration) return@Runnable
            val state = KaeniStateHolder.uiState.value.robotState
            if (state == RobotState.SPEAKING || state == RobotState.THINKING) {
                activeTtsJob?.cancel()
                stopMediaPlayer()
                currentUtteranceId = null
                try {
                    tts?.stop()
                } catch (_: Exception) {
                }
                finishSpeech()
            }
        }
        speechWatchdog = watchdog
        mainHandler.postDelayed(watchdog, estimateMs)
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS ||
                            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                        ) {
                            // A call (or another assistant) took
                            // audio: stop talking over it.
                            mainHandler.post {
                                if (isDestroyed) return@post
                                val state = KaeniStateHolder.uiState.value.robotState
                                if (state == RobotState.SPEAKING ||
                                    state == RobotState.THINKING
                                ) {
                                    goToSleep(clearError = true)
                                }
                            }
                        }
                    }
                    .build()
                audioFocusRequest = request
                audioManager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
        audioFocusRequest = null
    }

    private suspend fun playSynthesizedChunkAndAwait(
        audio: OfflineEgyptianVoice.SynthesizedAudio,
        index: Int,
        gen: Long,
        onStarted: () -> Unit = {}
    ): Boolean = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        // Unique file per speech generation + sentence: the old
        // alternating kaeni_reply_0/1.wav let a new reply overwrite
        // the file a stale player was still preparing.
        val outFile = File(cacheDir, "kaeni_reply_${gen}_$index.wav")
        try {
            FileOutputStream(outFile).use { it.write(audio.wavBytes) }

            val player = MediaPlayer()
            fun finish(played: Boolean) {
                mainHandler.post {
                    // Only the current player may stop playback /
                    // cancel the lip-sync of a newer speech.
                    if (mediaPlayer === player) {
                        rmsAnimJob?.cancel()
                        stopMediaPlayer(onlyIf = player)
                    }
                    try {
                        if (outFile.exists()) outFile.delete()
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) cont.resumeWith(Result.success(played))
                }
            }
            player.apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setWakeMode(this@KaeniService, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(outFile.absolutePath)
                setOnPreparedListener { mp ->
                    if (isDestroyed || !cont.isActive || gen != speechGeneration ||
                        mediaPlayer !== player
                    ) {
                        finish(false)
                        return@setOnPreparedListener
                    }
                    setState(RobotState.SPEAKING, "بيتكلم")
                    startRmsEnvelope(audio.rmsEnvelope, audio.envelopeFrameMs)
                    try {
                        mp.start()
                        onStarted()
                    } catch (_: Exception) {
                        finish(false)
                    }
                }
                setOnCompletionListener { finish(true) }
                setOnErrorListener { _, _, _ ->
                    finish(false)
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
            cont.invokeOnCancellation {
                mainHandler.post {
                    if (mediaPlayer === player) {
                        rmsAnimJob?.cancel()
                        stopMediaPlayer(onlyIf = player)
                    }
                    try {
                        if (outFile.exists()) outFile.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            try {
                if (outFile.exists()) outFile.delete()
            } catch (_: Exception) {
            }
            if (cont.isActive) cont.resumeWith(Result.success(false))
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
            maybeStopTransientService()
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
            try {
                val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    OfflineEgyptianVoice.download(this@KaeniService) { progress ->
                        KaeniStateHolder.update {
                            it.copy(offlineVoiceProgress = progress)
                        }
                    }
                }
                if (isDestroyed) return@launch
                if (result.isSuccess && OfflineEgyptianVoice.isDownloaded(this@KaeniService)) {
                    val current = settingsRepo.settings.value
                    if (current.voiceEngine == VoiceEngine.DEVICE &&
                        !(current.useGeminiTts &&
                            AiClient.geminiApiKey(current).isNotEmpty())
                    ) {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isDestroyed) {
                    refreshOfflineVoiceStatus(
                        "التحميل فشل: ${e.localizedMessage ?: "مشكلة نت"}. " +
                            "كائني هيكلمك بصوت الجهاز لحد ما ينزل."
                    )
                }
            } finally {
                KaeniStateHolder.update {
                    it.copy(offlineVoiceDownloading = false, offlineVoiceProgress = 0f)
                }
                if (!isDestroyed) maybeStopTransientService()
            }
        }
    }

    private fun deleteOfflineVoice() {
        // Wait for any in-flight download to actually stop before
        // deleting, or the download resurrects the model (or the
        // delete races its rename) and "deleted" was a lie.
        val downloadJob = offlineDownloadJob
        downloadJob?.cancel()
        serviceScope.launch {
            try {
                downloadJob?.join()
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    OfflineEgyptianVoice.deleteModel(this@KaeniService)
                }
                if (isDestroyed) return@launch
                if (OfflineEgyptianVoice.isDownloaded(this@KaeniService)) {
                    refreshOfflineVoiceStatus(
                        "معرفتش أمسح الصوت الأوفلاين من الموبايل، جرب تاني."
                    )
                } else {
                    val currentEngine = settingsRepo.settings.value.voiceEngine
                    if (currentEngine == VoiceEngine.OFFLINE_MALE ||
                        currentEngine == VoiceEngine.OFFLINE_FEMALE
                    ) {
                        settingsRepo.update { it.copy(voiceEngine = VoiceEngine.DEVICE) }
                    }
                    refreshOfflineVoiceStatus("اتمسح الصوت الأوفلاين من الموبايل.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed) {
                    refreshOfflineVoiceStatus(
                        "معرفتش أمسح الصوت الأوفلاين من الموبايل، جرب تاني."
                    )
                }
            } finally {
                KaeniStateHolder.update {
                    it.copy(offlineVoiceDownloading = false, offlineVoiceProgress = 0f)
                }
                if (!isDestroyed) maybeStopTransientService()
            }
        }
    }

    /** Speech finished: run its follow-up (e.g. listen for the
     *  morning answer or execute pending action) or return to sleep. */
    private fun finishSpeech(extraDelayMs: Long = 0L) {
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        speechWatchdog = null
        rmsAnimJob?.cancel()
        KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
        abandonAudioFocus()
        val callback = pendingAfterSpeech
        pendingAfterSpeech = null
        if (callback != null) {
            val settleMs = if (extraDelayMs > 0L) extraDelayMs else 220L
            mainHandler.postDelayed({ if (!isDestroyed) callback() }, settleMs)
        } else {
            scheduleReturnToSleep(extraDelayMs = extraDelayMs)
        }
    }

    private fun stopMediaPlayer(onlyIf: MediaPlayer? = null) {
        val mp = mediaPlayer ?: return
        if (onlyIf != null && mp !== onlyIf) return
        mediaPlayer = null
        try {
            if (mp.isPlaying) mp.stop()
        } catch (_: Exception) {
        }
        try {
            mp.reset()
        } catch (_: Exception) {
        }
        try {
            mp.release()
        } catch (_: Exception) {
        }
    }

    /**
     * Last-resort text-only speech: SpeechEnginePolicy chose this
     * only when neither the offline Egyptian voice nor an Arabic
     * device voice is usable. Still show the reply, keep the face
     * in speaking state briefly, retry TTS init once, and run the
     * normal finish path so pending actions are not stranded.
     */
    private fun speakTextOnly(text: String, gen: Long) {
        KaeniDiagnostics.log("speak_text_only_no_usable_voice")
        if ((!isTtsReady || tts == null) && !ttsReinitTried) {
            ttsReinitTried = true
            initTts()
        }
        KaeniStateHolder.update {
            it.copy(
                lastReplyText = text,
                activeVoiceEngineLabel = "نص بس — مفيش صوت عربي متاح"
            )
        }
        setState(RobotState.SPEAKING, "بيتكلم")
        startDeviceTtsRmsPulse(text, gen)
        mainHandler.postDelayed({
            if (!isDestroyed && gen == speechGeneration) finishSpeech()
        }, 2600L)
    }

    private fun speakWithDeviceTts(text: String, gen: Long = speechGeneration) {
        KaeniStateHolder.update { it.copy(activeVoiceEngineLabel = "صوت الجهاز") }
        if ((!isTtsReady || tts == null || !ttsArabicAvailable) &&
            OfflineEgyptianVoice.isDownloaded(this) && gen == speechGeneration &&
            offlineVoiceFailedGen != gen
        ) {
            KaeniDiagnostics.log("device_tts_unavailable_fallback")
            speak(text, engineOverride = VoiceEngine.OFFLINE_MALE,
                afterSpeech = pendingAfterSpeech)
            return
        }
        if (!isTtsReady || tts == null) {
            if (!ttsReinitTried) {
                ttsReinitTried = true
                initTts()
            }
            KaeniStateHolder.update { it.copy(lastReplyText = text) }
            setState(RobotState.SPEAKING, "بيتكلم")
            startDeviceTtsRmsPulse(text, gen)
            // Delayed finish, but only if this speech is still the
            // current one when the delay expires.
            mainHandler.postDelayed({
                if (!isDestroyed && gen == speechGeneration) finishSpeech()
            }, 2600L)
            return
        }
        val utteranceId = "kaeni-$gen-" + UUID.randomUUID().toString()
        currentUtteranceId = utteranceId
        currentDeviceUtteranceText = text
        currentDeviceUtteranceGen = gen
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        setState(RobotState.SPEAKING, "بيتكلم")
        startDeviceTtsRmsPulse(text, gen)
        val result = try {
            tts?.speak(
                egyptianizeForDeviceVoice(text),
                TextToSpeech.QUEUE_FLUSH,
                params,
                utteranceId
            )
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (result == TextToSpeech.ERROR) {
            if (currentUtteranceId == utteranceId) {
                currentUtteranceId = null
                currentDeviceUtteranceText = null
                currentDeviceUtteranceGen = -1L
            }
            rmsAnimJob?.cancel()
            KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
            KaeniDiagnostics.log("device_tts_error")
            if (OfflineEgyptianVoice.isDownloaded(this) && gen == speechGeneration &&
                offlineVoiceFailedGen != gen
            ) {
                speak(text, engineOverride = VoiceEngine.OFFLINE_MALE,
                    afterSpeech = pendingAfterSpeech)
            } else {
                mainHandler.postDelayed({
                    if (!isDestroyed && gen == speechGeneration) finishSpeech()
                }, 2200L)
            }
        }
    }

    /** Gentle synthetic syllable pulse so the silk wave reacts naturally during device TTS. */
    private fun startDeviceTtsRmsPulse(text: String, gen: Long) {
        rmsAnimJob?.cancel()
        val durationMs = (1_400L + text.length * 75L).coerceIn(1_800L, 45_000L)
        rmsAnimJob = serviceScope.launch {
            var elapsed = 0L
            var step = 0
            while (isActive && !isDestroyed && gen == speechGeneration && elapsed < durationMs) {
                val base = 0.25f + 0.55f * kotlin.math.abs(
                    kotlin.math.sin(step * 0.55)
                ).toFloat()
                val mod = 0.65f + 0.35f * kotlin.math.sin(step * 0.23).toFloat()
                KaeniStateHolder.update { it.copy(rmsLevel = (base * mod).coerceIn(0.08f, 0.92f)) }
                delay(55L)
                elapsed += 55L
                step++
            }
            if (gen == speechGeneration) {
                KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
            }
        }
    }

    /**
     * The device Arabic voice is usually MSA; feeding it Egyptian words
     * makes it sound far closer to how Egyptians talk. Spoken text only,
     * captions keep the original reply.
     */
    private fun egyptianizeForDeviceVoice(text: String): String {
        var spoken = text.replace(Regex("(?<=^|\\s)سوف\\s+(?=[\\u0600-\\u06FF])"), "ه")
        val replacements = listOf(
            "الآن" to "دلوقتي",
            "ماذا" to "إيه",
            "لماذا" to "ليه",
            "كيف" to "إزاي",
            "أريد" to "عايز",
            "أرغب" to "عايز",
            "لقد" to "",
            "سوف" to "",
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
        // A session that finished while the process was dead still
        // deserves its completion announcement.
        if (FocusManager.hasPendingCompletion()) {
            val completion = FocusManager.checkAndConsumeCompletion()
            if (completion != null) {
                val (wasBreak, sessionsToday) = completion
                speakFocusCompletion(
                    if (wasBreak) "خلص وقت الراحة يا بطل! جاهز نرجع نركز تاني؟"
                    else "عاش يا بطل! خلصت جلسة التركيز رقم $sessionsToday النهاردة. خدلك راحة 5 دقايق."
                )
            }
        }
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
                    speakFocusCompletion(message)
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

    private fun speakFocusCompletion(message: String) {
        if (isDestroyed) return
        if (!settingsRepo.settings.value.serviceEnabledByUser) return
        if (isMicBusyForCallOrRecording()) {
            // Defer instead of talking over a call; retry shortly.
            pendingFocusMessage = message
            focusRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            val retry = Runnable {
                focusRetryRunnable = null
                val pending = pendingFocusMessage
                pendingFocusMessage = null
                if (pending != null) speakFocusCompletion(pending)
            }
            focusRetryRunnable = retry
            mainHandler.postDelayed(retry, 60_000L)
            KaeniStateHolder.update { it.copy(lastReplyText = message) }
            return
        }
        wakeEngine?.stop()
        stopRecognitionInternal()
        cancelOfflineListening()
        acquireInteractionWakeLock()
        KaeniStateHolder.update {
            it.copy(lastReplyText = message, isWakeListening = false)
        }
        speak(message, afterSpeech = {
            if (settingsRepo.settings.value.followUpListeningEnabled &&
                message.trim().endsWith("؟") &&
                !isMicBusyForCallOrRecording()
            ) {
                wakeAndListen()
            } else {
                scheduleReturnToSleep()
            }
        })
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
        if (!settingsRepo.settings.value.serviceEnabledByUser) return
        if (!AssistantPrefs.morningGreetingEnabled) return
        if (!powerManager.isInteractive) return
        // Atomic once-per-day claim, committed before speaking so a
        // process death cannot repeat the greeting.
        if (!AssistantPrefs.claimMorningGreeting(today)) return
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
    private fun speakReminder(text: String, reminderId: Long = -1L) {
        if (text.isBlank() || isDestroyed) return
        mainHandler.post {
            if (isDestroyed) return@post
            val now = System.currentTimeMillis()
            if (reminderId > 0L &&
                reminderId == lastDeliveredReminderId &&
                now - lastDeliveredReminderAtMs < REMINDER_DEDUPE_MS
            ) {
                return@post // same reminder fired twice; already delivered
            }
            if (reminderSpeechActive) {
                // Two reminders at once: queue, never cut the first
                // sentence with the second.
                if (reminderQueue.none { it.second == reminderId && reminderId > 0L }) {
                    reminderQueue.addLast(text to reminderId)
                }
                return@post
            }
            reminderSpeechActive = true
            if (reminderId > 0L) {
                val begun = try {
                    ReminderStore.beginDelivery(reminderId)
                } catch (_: Exception) {
                    null
                }
                if (begun == null) {
                    // Already delivered/gone, or the delivering mark
                    // could not be persisted. Do not speak a stale
                    // duplicate and do not delete anything here.
                    reminderSpeechActive = false
                    processNextReminder()
                    return@post
                }
            }
            // Stopped by the user, or a call/recording owns audio:
            // deliver by notification instead of speaking over it or
            // resurrecting listening. Only a confirmed notification
            // (or completed speech below) consumes the reminder.
            if (!settingsRepo.settings.value.serviceEnabledByUser ||
                isMicBusyForCallOrRecording()
            ) {
                val posted = deliverReminderByNotification(text, reminderId)
                if (!posted && reminderId > 0L) {
                    runCatching { ReminderStore.failDelivery(reminderId) }
                }
                reminderSpeechActive = false
                if (!processNextReminder()) maybeStopTransientService()
                return@post
            }
            cancelScheduledRunnables()
            pendingAfterSpeech = null
            activeAiJob?.cancel()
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
            try {
                speak(spoken, afterSpeech = {
                    // Ack ONLY after speech finishes. If speech is
                    // interrupted by a newer utterance this callback
                    // is replaced; the watchdog below then fails the
                    // delivery for retry instead of losing it.
                    markReminderDelivered(reminderId)
                    reminderSpeechActive = false
                    reminderSpeechWatchdog?.let { mainHandler.removeCallbacks(it) }
                    reminderSpeechWatchdog = null
                    if (!processNextReminder()) scheduleReturnToSleep()
                })
                scheduleReminderSpeechWatchdog(reminderId, speechGeneration)
            } catch (_: Exception) {
                val posted = deliverReminderByNotification(text, reminderId)
                if (!posted && reminderId > 0L) {
                    runCatching { ReminderStore.failDelivery(reminderId) }
                }
                reminderSpeechActive = false
                processNextReminder()
            }
        }
    }

    private fun processNextReminder(): Boolean {
        val next = reminderQueue.removeFirstOrNull() ?: return false
        speakReminder(next.first, next.second)
        return true
    }

    private fun scheduleReminderSpeechWatchdog(reminderId: Long, gen: Long) {
        reminderSpeechWatchdog?.let { mainHandler.removeCallbacks(it) }
        val watchdog = Runnable {
            reminderSpeechWatchdog = null
            if (isDestroyed || !reminderSpeechActive) return@Runnable
            if (gen == speechGeneration) {
                // Still the current speech (long synthesis/utterance):
                // check again rather than failing a live delivery.
                scheduleReminderSpeechWatchdog(reminderId, gen)
            } else {
                // Interrupted before completion: not delivered.
                if (reminderId > 0L) {
                    runCatching { ReminderStore.failDelivery(reminderId) }
                }
                reminderSpeechActive = false
                processNextReminder()
            }
        }
        reminderSpeechWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 90_000L)
    }

    private fun markReminderDelivered(reminderId: Long) {
        if (reminderId <= 0L) return
        lastDeliveredReminderId = reminderId
        lastDeliveredReminderAtMs = System.currentTimeMillis()
        try {
            ReminderStore.markDelivered(reminderId)
        } catch (_: Exception) {
        }
    }

    /** True when the reminder notification was actually posted. */
    private fun deliverReminderByNotification(text: String, reminderId: Long): Boolean {
        if (text.isBlank()) return false
        val posted = try {
            val manager = getSystemService(NotificationManager::class.java)
                ?: return false
            if (!manager.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    android.app.NotificationChannel(
                        KaeniApp.REMINDER_CHANNEL_ID,
                        "تذكيرات كائني",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "تذكيرات كائني الداخلية بمواعيدها"
                    }
                )
                if (manager.getNotificationChannel(KaeniApp.REMINDER_CHANNEL_ID)
                        ?.importance == NotificationManager.IMPORTANCE_NONE
                ) {
                    return false
                }
            }
            val openApp = PendingIntent.getActivity(
                this,
                77,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(
                this,
                KaeniApp.REMINDER_CHANNEL_ID
            )
                .setSmallIcon(R.drawable.ic_stat_kaeni)
                .setContentTitle("تذكير من كائني")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            manager.notify(
                if (reminderId > 0L) {
                    (reminderId % Int.MAX_VALUE).toInt()
                } else {
                    REMINDER_NOTIFICATION_ID
                },
                notification
            )
            true
        } catch (_: Exception) {
            false
        }
        if (posted) {
            markReminderDelivered(reminderId)
            KaeniStateHolder.update { it.copy(lastReplyText = "تذكير: $text") }
        }
        // Not posted: leave the reminder stored so the next
        // rescheduleAll fires it again instead of losing it.
        return posted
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
            maybeStopTransientService()
            return
        }
        if (!OfflineBrain.deviceCanRun(this)) {
            refreshOfflineBrainStatus(
                "الموبايل ده مش هيشغل المخ الأوفلاين بمعقولية، فمش هنزّل " +
                    "${OfflineBrain.MODEL_SIZE_LABEL} على الفاضي."
            )
            maybeStopTransientService()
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
            try {
                val result = OfflineBrain.download(this@KaeniService) { progress ->
                    KaeniStateHolder.update { it.copy(offlineBrainProgress = progress) }
                }
                if (isDestroyed) return@launch
                if (result.isSuccess && OfflineBrain.isDownloaded(this@KaeniService)) {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isDestroyed) {
                    refreshOfflineBrainStatus(
                        e.localizedMessage ?: "التحميل فشل، جرب تاني على واي فاي ثابت."
                    )
                }
            } finally {
                KaeniStateHolder.update {
                    it.copy(offlineBrainDownloading = false, offlineBrainProgress = 0f)
                }
                if (!isDestroyed) maybeStopTransientService()
            }
        }
    }

    private fun deleteOfflineBrain() {
        // Wait for the download to actually stop first, then verify
        // the model is really gone before claiming deletion.
        val downloadJob = offlineBrainDownloadJob
        downloadJob?.cancel()
        serviceScope.launch {
            try {
                downloadJob?.join()
                OfflineBrain.deleteModel(this@KaeniService)
                if (isDestroyed) return@launch
                if (OfflineBrain.isDownloaded(this@KaeniService)) {
                    refreshOfflineBrainStatus(
                        "معرفتش أمسح المخ الأوفلاين من الموبايل، جرب تاني."
                    )
                } else {
                    refreshOfflineBrainStatus(
                        "اتمسح المخ الأوفلاين من الموبايل، والكلام كله رجع للمفاتيح المجانية."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed) {
                    refreshOfflineBrainStatus(
                        "معرفتش أمسح المخ الأوفلاين من الموبايل، جرب تاني."
                    )
                }
            } finally {
                KaeniStateHolder.update {
                    it.copy(offlineBrainDownloading = false, offlineBrainProgress = 0f)
                }
                if (!isDestroyed) maybeStopTransientService()
            }
        }
    }

    private fun testOfflineBrain() {
        if (!OfflineBrain.isDownloaded(this)) {
            refreshOfflineBrainStatus(
                "المخ الأوفلاين لسه ما اتحملش. حمّله الأول (${OfflineBrain.MODEL_SIZE_LABEL})."
            )
            maybeStopTransientService()
            return
        }
        cancelScheduledRunnables()
        stopAllListening()
        acquireInteractionWakeLock()
        setState(RobotState.THINKING, "بيفكر على الموبايل")
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch {
            try {
                val reply = OfflineBrain.ask(
                    this@KaeniService,
                    emptyList(),
                    "قول صباح الفل بالعامية المصرية في جملة قصيرة وقولي إنت مين."
                )
                if (isDestroyed || !isActive) return@launch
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
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed) showError("المخ الأوفلاين معرفش يرد دلوقتي.")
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
        stopAllListening()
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
            try {
                val reply = askOfflineBrain(
                    emptyList(),
                    "قول صباح الفل بالعامية المصرية في جملة قصيرة وقولي إنت شغال من غير مفتاح.",
                    hasKey = false
                )
                if (isDestroyed || !isActive) return@launch
                if (reply == null) {
                    showError(
                        NoKeyRouting.spokenFailure(false, masry, small),
                        autoSleepMs = 6000L
                    )
                } else {
                    noteReplySource(reply.source)
                    KaeniStateHolder.update {
                        it.copy(
                            lastUserText = "تجربة من غير مفتاح",
                            lastReplyText = reply.text
                        )
                    }
                    speak(reply.text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isDestroyed) {
                    showError(
                        NoKeyRouting.spokenFailure(false, masry, small),
                        autoSleepMs = 6000L
                    )
                }
            }
        }
    }

    // ---- State Transitions ----


    fun wakeAndListen() {
        mainHandler.post {
            if (isDestroyed) return@post
            if (!settingsRepo.settings.value.serviceEnabledByUser) {
                // A wake that arrives after a deliberate stop (stale
                // detection, old notification tap) must not listen.
                stopAllListening()
                maybeStopTransientService()
                return@post
            }
            errorGeneration++
            if (!hasMicPermission()) {
                KaeniStateHolder.update { it.copy(hasMicPermission = false) }
                showError("محتاج صلاحية الميكروفون عشان أسمعك.")
                return@post
            }
            hearingAttempts = 0
            askedMissingPart = false
            peakCommandRmsDb = -2f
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
            speechGeneration++
            val wasWakeRunning = wakeEngine?.isRunning == true
            stopAllListening()
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            rmsAnimJob?.cancel()
            stopMediaPlayer()
            currentUtteranceId = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
            abandonAudioFocus()
            acquireInteractionWakeLock()
            wakeScreenIfLocked()
            playWakeChime()

            KaeniStateHolder.update {
                it.copy(
                    partialTranscript = "",
                    // A new listening session starts clean: the old
                    // question/reply must not stay written as if
                    // current («الرد القديم يفضل مكتوب»).
                    lastUserText = "",
                    lastReplyText = "",
                    errorMessage = "",
                    rmsLevel = 0.05f,
                    isWakeListening = false
                )
            }
            setState(RobotState.LISTENING, "بيسمعك")
            val listenGen = ++wakeListenGeneration
            // Short settle only: a long pause here clips the first
            // words of a command said right after «يا كائني». A
            // recognizer-busy race is recovered silently by the
            // hearing-retry path instead of pre-emptively waiting.
            val settleDelayMs = if (wasWakeRunning) 110L else 0L
            val startListeningTask = Runnable {
                wakeListenRunnable = null
                if (isDestroyed || listenGen != wakeListenGeneration) return@Runnable
                if (!settingsRepo.settings.value.serviceEnabledByUser) return@Runnable
                if (isMicBusyForCallOrRecording()) {
                    goToSleep(clearError = true)
                    return@Runnable
                }
                startHearing(
                    if (useOfflineStt) {
                        HearingRetryPolicy.Engine.MIDAD
                    } else {
                        HearingRetryPolicy.Engine.GOOGLE
                    }
                )
            }
            if (settleDelayMs > 0L) {
                wakeListenRunnable = startListeningTask
                mainHandler.postDelayed(startListeningTask, settleDelayMs)
            } else {
                startListeningTask.run()
            }
        }
    }

    /** Soft subtle cue so the user immediately knows Kaeni heard the wake call. */
    private fun playWakeChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 35)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 75)
            mainHandler.postDelayed({ runCatching { tone.release() } }, 180L)
        } catch (_: Exception) {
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
     * Midad offline hearing: record 16 kHz mono until ~2.6–3 s of
     * silence after real speech (max 20 s; a breath pause does not
     * end the turn), transcribe on-device, then run the normal
     * command pipeline. Any failure falls back to Google recognition
     * when online, or sleeps quietly when not.
     */
    private fun listenOfflineStt() {
        hearingAttempts++
        val gen = ++offlineListeningGeneration
        offlineListeningActive = true
        activeAiJob?.cancel()
        activeAiJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val pcm = recordPcmUntilSilence(gen)
                // Cancelled (sleep / new wake / call / destroy) while
                // recording or transcribing: discard, never process
                // stale speech and never fall back to a recognizer
                // session nobody asked for anymore.
                if (isDestroyed || !isActive || gen != offlineListeningGeneration) {
                    return@launch
                }
                val text = if (pcm != null) {
                    try {
                        OfflineStt.transcribe(this@KaeniService, pcm)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                if (isDestroyed || !isActive || gen != offlineListeningGeneration) {
                    return@launch
                }
                mainHandler.post {
                    if (isDestroyed || gen != offlineListeningGeneration) return@post
                    offlineListeningActive = false
                    val heldBase = pendingContinuationBase
                    when {
                        !text.isNullOrBlank() -> {
                            clearPendingContinuation()
                            processUserUtterance(
                                if (heldBase.isNullOrBlank()) {
                                    text
                                } else {
                                    EndpointPolicy.mergeContinuation(
                                        heldBase, text
                                    )
                                }
                            )
                        }
                        // Heard the first half earlier: answer that
                        // instead of demanding a repeat from zero.
                        !heldBase.isNullOrBlank() -> {
                            clearPendingContinuation()
                            processUserUtterance(heldBase)
                        }
                        else -> onHearingFailure(
                            engine = HearingRetryPolicy.Engine.MIDAD,
                            reason = HearingRetryPolicy.midadFailureReason(
                                heardSpeech = lastMidadHeardSpeech,
                                speechMs = lastMidadSpeechMs,
                                peakRms = lastMidadPeakRms,
                                speechGate = lastMidadSpeechGate,
                                transcribedBlank = pcm != null
                            ),
                            partial = ""
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mainHandler.post {
                    if (isDestroyed || gen != offlineListeningGeneration) return@post
                    offlineListeningActive = false
                    onHearingFailure(
                        HearingRetryPolicy.Engine.MIDAD,
                        "model_error", ""
                    )
                }
            } finally {
                if (gen == offlineListeningGeneration) {
                    offlineListeningActive = false
                }
            }
        }
    }

    /**
     * Really stop offline recording: bump the generation and stop
     * the recorder so its blocking read() returns. Cancelling the
     * coroutine alone left the mic recording (and fighting the wake
     * engine) until silence/timeout.
     */
    private fun cancelOfflineListening() {
        offlineListeningGeneration++
        offlineListeningActive = false
        val recorder = offlineRecorder
        offlineRecorder = null
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
    }

    private fun recordPcmUntilSilence(gen: Long): ShortArray? {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return null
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
            if (gen != offlineListeningGeneration || isDestroyed) return null
            offlineRecorder = recorder
            recorder.startRecording()
            val chunks = mutableListOf<ShortArray>()
            var total = 0
            var badReads = 0
            var noiseFloor = 220f
            val chunk = ShortArray(sampleRate / 10) // 100 ms
            // Patient endpointing (EndpointPolicy): ~2.6–3 s of
            // silence after real speech, breath pauses do not end
            // the turn, 20 s ceiling, 6.5 s to start speaking.
            val tracker = EndpointTracker()
            lastMidadHeardSpeech = false
            lastMidadSpeechMs = 0L
            lastMidadPeakRms = 0f
            var firstSpeechIndex = -1
            var lastSpeechEndIndex = 0
            var endpointDecision = EndpointTracker.Decision.CONTINUE
            while (!isDestroyed && gen == offlineListeningGeneration) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (gen != offlineListeningGeneration || isDestroyed) break
                    badReads++
                    if (badReads >= 10) break
                    try {
                        Thread.sleep(25L)
                    } catch (_: InterruptedException) {
                    }
                    continue
                }
                badReads = 0
                chunks += chunk.copyOf(read)
                val chunkStart = total
                total += read
                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = chunk[i].toDouble()
                    sumSq += v * v
                }
                val rms = kotlin.math.sqrt(sumSq / read).toFloat()
                // Live silk-wave feedback while listening through Midad offline STT.
                val visualLevel = ((rms - noiseFloor * 0.8f) / 3600f).coerceIn(0.03f, 1f)
                KaeniStateHolder.update { it.copy(rmsLevel = visualLevel) }

                // Lower gate than before (420 / 2.8x / cap 1800):
                // a quiet voice never crossed it, so Midad sat
                // through the whole sentence and reported
                // «مسمعتش». The endpoint tracker + SNR of the
                // transcript still guard against room noise.
                val speechGate = maxOf(300f, minOf(noiseFloor * 2.4f, 1500f))
                lastMidadSpeechGate = speechGate
                if (rms > lastMidadPeakRms) lastMidadPeakRms = rms
                val wasHeard = tracker.heardSpeech
                // Real chunk duration, not an assumed 100 ms: short
                // reads used to overcount silence and cut him off.
                endpointDecision = tracker.feed(
                    rms = rms,
                    speechGate = speechGate,
                    chunkMs = read * 1000L / sampleRate
                )
                if (rms >= speechGate) {
                    if (!wasHeard) {
                        firstSpeechIndex = chunkStart
                        KaeniStateHolder.update {
                            it.copy(statusLabel = "بيسمعك… خد وقتك")
                        }
                    }
                    lastSpeechEndIndex = total
                } else if (!tracker.heardSpeech) {
                    noiseFloor = (noiseFloor * 0.90f + rms * 0.10f)
                        .coerceIn(80f, 900f)
                }
                if (endpointDecision != EndpointTracker.Decision.CONTINUE) {
                    break
                }
            }
            KaeniStateHolder.update { it.copy(rmsLevel = 0f) }
            lastMidadHeardSpeech = tracker.heardSpeech
            lastMidadSpeechMs = tracker.speechMs
            if (gen != offlineListeningGeneration || isDestroyed) return null
            if (!tracker.heardSpeech || total == 0) return null
            KaeniDiagnostics.log(
                "midad_endpoint",
                "decision=$endpointDecision speech_ms=${tracker.speechMs} " +
                    "silence_ms=${tracker.silenceMs} total_ms=${tracker.totalMs}"
            )
            val full = ShortArray(total)
            var offset = 0
            for (c in chunks) {
                c.copyInto(full, offset)
                offset += c.size
            }
            // Trim the long patient silence (and any late start)
            // before transcription: seconds of trailing silence
            // slow Midad down and invite hallucinated words.
            // 600 ms lead: a quiet first word below the gate must
            // not be trimmed off the transcript («قص أول الكلام»).
            val from = maxOf(0, firstSpeechIndex - sampleRate * 6 / 10)
            val until = minOf(
                total, lastSpeechEndIndex + sampleRate * 4 / 10
            )
            if (until > from) full.copyOfRange(from, until) else full
        } catch (_: Exception) {
            null
        } finally {
            if (offlineRecorder === recorder) offlineRecorder = null
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
        }
    }

    fun goToSleep(clearError: Boolean = false) {
        mainHandler.post {
            if (isDestroyed) return@post
            errorGeneration++
            errorWatchdog?.let { mainHandler.removeCallbacks(it) }
            errorWatchdog = null
            speechGeneration++
            speechWatchdog?.let { mainHandler.removeCallbacks(it) }
            speechWatchdog = null
            wakeListenGeneration++
            wakeListenRunnable?.let { mainHandler.removeCallbacks(it) }
            wakeListenRunnable = null
            cancelWakeNotification(this)
            cancelScheduledRunnables()
            pendingAfterSpeech = null
            awaitingMorningAnswerUntilMs = 0L
            activeAiJob?.cancel()
            activeTtsJob?.cancel()
            rmsAnimJob?.cancel()
            stopMediaPlayer()
            currentUtteranceId = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
            abandonAudioFocus()
            clearPendingContinuation()
            stopRecognitionInternal()
            cancelOfflineListening()
            releaseInteractionWakeLock()
            releaseScreenWakeLock()
            KaeniStateHolder.update {
                it.copy(
                    partialTranscript = "",
                    lastUserText = "",
                    lastReplyText = "",
                    rmsLevel = 0f,
                    robotMood = if (FocusManager.isActive()) RobotMood.FOCUSED else RobotMood.NEUTRAL,
                    errorMessage = if (clearError) "" else it.errorMessage,
                    isWakeListening = false
                )
            }
            setState(RobotState.SLEEPING, "نايم")
            syncWakeWordCpuLock()
            maybeScheduleWakeWord()
            maybeStopTransientService()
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
        if (isDestroyed) return
        val gen = ++errorGeneration
        KaeniStateHolder.update {
            it.copy(
                errorMessage = message,
                partialTranscript = "",
                lastUserText = "",
                lastReplyText = "",
                rmsLevel = 0f
            )
        }
        setState(RobotState.ERROR, "فيه مشكلة")
        // Watchdog: if speaking the error hangs (lost TTS callback,
        // hung synthesis) the face must still return to sleep and
        // resume wake listening instead of sticking on ERROR.
        errorWatchdog?.let { mainHandler.removeCallbacks(it) }
        val watchdogMs = if (speakAloud) {
            val rate = settingsRepo.settings.value.speechRate
                .coerceIn(0.5f, 2.0f)
            val spokenEstimateMs =
                (autoSleepMs + 6_000L + (message.length * 220L / rate).toLong())
                    .coerceIn(10_000L, 60_000L)
            // Never sleep through the error sentence: the speech
            // watchdog owns hung speech and finishSpeech runs the
            // after-speech sleep below. This watchdog is only a
            // last resort after both estimates have expired.
            val speechWatchdogMs =
                (15_000L + message.length * 300L).coerceIn(20_000L, 300_000L)
            maxOf(spokenEstimateMs, speechWatchdogMs + 5_000L)
        } else {
            autoSleepMs + 2_000L
        }
        val watchdog = Runnable {
            errorWatchdog = null
            if (isDestroyed || gen != errorGeneration) return@Runnable
            val state = KaeniStateHolder.uiState.value.robotState
            if (state == RobotState.ERROR ||
                state == RobotState.SPEAKING ||
                state == RobotState.THINKING
            ) {
                goToSleep(clearError = true)
            }
        }
        errorWatchdog = watchdog
        mainHandler.postDelayed(watchdog, watchdogMs)
        // Never fail silently: the user may not be looking at the face.
        if (speakAloud) {
            speak(message, afterSpeech = {
                errorWatchdog?.let { mainHandler.removeCallbacks(it) }
                errorWatchdog = null
                if (!isDestroyed) scheduleReturnToSleep(extraDelayMs = autoSleepMs)
            })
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

    /**
     * Start one recognizer session. Returns false on any start
     * failure (no mic, no recognition service, create/start threw)
     * so callers can fall back or speak an error instead of the old
     * silent return that left the face "listening" to nothing.
     */
    private fun startRecognizer(
        mode: RecognitionMode,
        isContinuation: Boolean = false
    ): Boolean {
        stopRecognitionInternal()
        if (isDestroyed) return false
        if (!settingsRepo.settings.value.serviceEnabledByUser) return false
        if (!hasMicPermission()) {
            KaeniStateHolder.update { it.copy(hasMicPermission = false) }
            return false
        }
        if (isMicBusyForCallOrRecording()) return false
        val available = try {
            SpeechRecognizer.isRecognitionAvailable(this)
        } catch (_: Exception) {
            false
        }
        if (!available) return false

        val gen = ++recognitionGeneration
        currentRecognitionMode = mode
        lastRecognizerEventMs = System.currentTimeMillis()
        if (mode == RecognitionMode.COMMAND) {
            // Fresh endpoint bookkeeping per session; a continuation
            // session keeps only its held base transcript.
            lastCommandPartial = ""
            lastCommandSpeechAtMs = 0L
            commandSpeechStartedAtMs = 0L
            peakCommandRmsDb = -2f
            if (!isContinuation) {
                hearingAttempts++
                clearPendingContinuation()
            }
        }
        KaeniStateHolder.update { it.copy(isWakeListening = mode == RecognitionMode.WAKE_WORD) }

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (_: Exception) {
            null
        }
        if (recognizer == null) {
            currentRecognitionMode = RecognitionMode.NONE
            KaeniStateHolder.update { it.copy(isWakeListening = false) }
            return false
        }
        speechRecognizer = recognizer
        try {
            recognizer.setRecognitionListener(createRecognitionListener(mode, gen))
        } catch (_: Exception) {
            stopRecognitionInternal()
            return false
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // Patient endpointing: a breath pause is not the end
            // of the question («باخد نفسي بيجاوب»). These hints
            // plus the hold-for-continuation safeguard in
            // handleCommandResult enforce ~2.5–3 s of silence.
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == RecognitionMode.WAKE_WORD) {
                    EndpointPolicy.GOOGLE_WAKE_COMPLETE_SILENCE_MS
                } else {
                    EndpointPolicy.GOOGLE_COMPLETE_SILENCE_MS
                }
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == RecognitionMode.WAKE_WORD) {
                    EndpointPolicy.GOOGLE_WAKE_POSSIBLY_COMPLETE_SILENCE_MS
                } else {
                    EndpointPolicy.GOOGLE_POSSIBLY_COMPLETE_SILENCE_MS
                }
            )
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }

        return try {
            recognizer.startListening(intent)
            scheduleRecognizerWatchdog(mode, gen)
            true
        } catch (_: Exception) {
            stopRecognitionInternal()
            KaeniStateHolder.update { it.copy(isWakeListening = false) }
            false
        }
    }

    /**
     * Some recognizer services simply never call back (screen off,
     * MIUI killing the recognition process). A session with no
     * event for too long is treated as an error and recovered,
     * instead of listening forever to a dead session.
     */
    private fun scheduleRecognizerWatchdog(mode: RecognitionMode, gen: Long) {
        recognizerWatchdog?.let { mainHandler.removeCallbacks(it) }
        // Patient commands may run ~20 s; loud frames/partials
        // touch the activity clock, so this only fires on a
        // genuinely dead session.
        val timeoutMs = 25_000L
        val watchdog = Runnable {
            recognizerWatchdog = null
            if (isDestroyed || gen != recognitionGeneration ||
                currentRecognitionMode != mode
            ) {
                return@Runnable
            }
            val silentForMs = System.currentTimeMillis() - lastRecognizerEventMs
            if (silentForMs < timeoutMs) {
                scheduleRecognizerWatchdog(mode, gen)
                return@Runnable
            }
            stopRecognitionInternal()
            KaeniStateHolder.update { it.copy(isWakeListening = false) }
            if (mode == RecognitionMode.WAKE_WORD) {
                consecutiveWakeFailures = (consecutiveWakeFailures + 1).coerceAtMost(8)
                scheduleWakeWordRetry(wakeRetryBackoffMs())
            } else {
                onHearingFailure(
                    HearingRetryPolicy.Engine.GOOGLE,
                    "watchdog_timeout", lastCommandPartial
                )
            }
        }
        recognizerWatchdog = watchdog
        mainHandler.postDelayed(watchdog, timeoutMs)
    }

    /** Growing backoff so a no-templates recognizer loop cannot
     *  churn the mic every second forever. */
    private fun wakeRetryBackoffMs(): Long {
        val desk = settingsRepo.settings.value.deskModeEnabled
        val base = if (desk) 850L else 2_000L
        val cap = if (desk) 10_000L else 30_000L
        val shift = (consecutiveWakeFailures - 1).coerceIn(0, 5)
        return (base shl shift).coerceAtMost(cap)
    }

    private fun createRecognitionListener(
        mode: RecognitionMode,
        gen: Long
    ) = object : RecognitionListener {
        // Session generation: callbacks from a destroyed/replaced
        // session must never act on the current one.
        private fun isCurrent(): Boolean =
            !isDestroyed && gen == recognitionGeneration &&
                currentRecognitionMode == mode

        private fun touch() {
            if (isCurrent()) lastRecognizerEventMs = System.currentTimeMillis()
        }

        override fun onReadyForSpeech(params: Bundle?) {
            touch()
            if (!isCurrent()) return
            if (mode == RecognitionMode.COMMAND) {
                KaeniStateHolder.update { it.copy(statusLabel = "اتكلم…") }
            }
        }

        override fun onBeginningOfSpeech() {
            touch()
            if (!isCurrent()) return
            if (mode == RecognitionMode.COMMAND) {
                val now = System.currentTimeMillis()
                if (commandSpeechStartedAtMs == 0L) {
                    commandSpeechStartedAtMs = now
                }
                lastCommandSpeechAtMs = now
                // He resumed inside the continuation window: the
                // held transcript waits for this session's result.
                continuationWaitRunnable?.let {
                    mainHandler.removeCallbacks(it)
                }
                continuationWaitRunnable = null
                KaeniStateHolder.update {
                    it.copy(statusLabel = "بيسمعك… خد وقتك")
                }
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!isCurrent()) return
            if (mode == RecognitionMode.COMMAND) {
                if (rmsdB > peakCommandRmsDb) peakCommandRmsDb = rmsdB
                if (rmsdB > 1.5f) {
                    // Loud frame = he is still talking: endpoint
                    // silence is measured from here, and the
                    // watchdog must not kill a long utterance.
                    touch()
                    val now = System.currentTimeMillis()
                    if (commandSpeechStartedAtMs == 0L) {
                        commandSpeechStartedAtMs = now
                    }
                    lastCommandSpeechAtMs = now
                }
                val normalized = ((rmsdB + 2f) / 11f).coerceIn(0f, 1f)
                KaeniStateHolder.update { it.copy(rmsLevel = normalized) }
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            touch()
            if (!isCurrent()) return
            if (mode == RecognitionMode.COMMAND) {
                KaeniStateHolder.update { it.copy(rmsLevel = 0f, statusLabel = "بيفهم كلامك…") }
            }
        }

        override fun onError(error: Int) {
            if (!isCurrent()) return
            stopRecognitionInternal()

            if (mode == RecognitionMode.WAKE_WORD) {
                consecutiveWakeFailures = (consecutiveWakeFailures + 1).coerceAtMost(8)
                val backoff = when (error) {
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                        maxOf(2_200L, wakeRetryBackoffMs())
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        KaeniStateHolder.update { it.copy(hasMicPermission = false) }
                        30_000L
                    }
                    else -> wakeRetryBackoffMs()
                }
                KaeniStateHolder.update { it.copy(isWakeListening = false) }
                scheduleWakeWordRetry(backoff)
                return
            }

            // A continuation session that heard nothing new still
            // owes him an answer to the held first half.
            val heldBase = pendingContinuationBase
            if (heldBase != null) {
                clearPendingContinuation()
                processUserUtterance(
                    EndpointPolicy.mergeContinuation(
                        heldBase, lastCommandPartial
                    )
                )
                return
            }
            // He clearly spoke (partials arrived) but Google
            // no-matched the final: use what was heard instead of
            // discarding it and asking him to repeat.
            if ((error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                lastCommandPartial.isNotBlank()
            ) {
                handleCommandResult(lastCommandPartial)
                return
            }

            // A complete-sounding partial is a heard command even
            // when the final session errored (network drop etc.):
            // use it, never demand a repeat of what was heard.
            if (lastCommandPartial.isNotBlank() &&
                !EndpointPolicy.looksIncomplete(lastCommandPartial) &&
                error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            ) {
                handleCommandResult(lastCommandPartial)
                return
            }
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                KaeniStateHolder.update { it.copy(hasMicPermission = false) }
            }
            val speechMs = if (commandSpeechStartedAtMs > 0L &&
                lastCommandSpeechAtMs >= commandSpeechStartedAtMs
            ) {
                lastCommandSpeechAtMs - commandSpeechStartedAtMs
            } else {
                0L
            }
            onHearingFailure(
                engine = HearingRetryPolicy.Engine.GOOGLE,
                reason = HearingRetryPolicy.googleFailureReason(
                    errorCode = error,
                    partialLength = lastCommandPartial.length,
                    peakRmsDb = peakCommandRmsDb,
                    speechMs = speechMs
                ),
                partial = lastCommandPartial,
                fatal = error ==
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            )
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent()) return
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val bestText = matches.firstOrNull().orEmpty().trim()
            stopRecognitionInternal()

            if (mode == RecognitionMode.WAKE_WORD) {
                consecutiveWakeFailures = 0
                handleWakeWordCandidates(matches)
                return
            }

            val commandText = bestText.ifBlank { lastCommandPartial }
            if (commandText.isBlank()) {
                val held = pendingContinuationBase
                clearPendingContinuation()
                if (!held.isNullOrBlank()) {
                    processUserUtterance(held)
                } else {
                    onHearingFailure(
                        HearingRetryPolicy.Engine.GOOGLE,
                        HearingRetryPolicy.googleFailureReason(
                            errorCode = SpeechRecognizer.ERROR_NO_MATCH,
                            partialLength = 0,
                            peakRmsDb = peakCommandRmsDb,
                            speechMs = 0L
                        ),
                        partial = ""
                    )
                }
            } else {
                handleCommandResult(commandText)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            touch()
            if (!isCurrent()) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (mode == RecognitionMode.COMMAND && text.isNotEmpty()) {
                if (pendingContinuationBase != null) {
                    continuationWaitRunnable?.let {
                        mainHandler.removeCallbacks(it)
                    }
                    continuationWaitRunnable = null
                }
                if (text != lastCommandPartial) {
                    lastCommandPartial = text
                    val now = System.currentTimeMillis()
                    if (commandSpeechStartedAtMs == 0L) {
                        commandSpeechStartedAtMs = now
                    }
                    lastCommandSpeechAtMs = now
                }
                KaeniStateHolder.update { it.copy(partialTranscript = text) }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun stopRecognitionInternal() {
        recognitionGeneration++
        recognizerWatchdog?.let { mainHandler.removeCallbacks(it) }
        recognizerWatchdog = null
        currentRecognitionMode = RecognitionMode.NONE
        destroySpeechRecognizer()
    }

    private fun clearPendingContinuation() {
        pendingContinuationBase = null
        continuationWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        continuationWaitRunnable = null
    }

    /** Start one hearing attempt on [engine] (counted inside). */
    private fun startHearing(
        engine: HearingRetryPolicy.Engine,
        delayMs: Long = 0L,
        isContinuation: Boolean = false
    ) {
        val task = Runnable {
            if (isDestroyed) return@Runnable
            if (!settingsRepo.settings.value.serviceEnabledByUser) {
                return@Runnable
            }
            if (isMicBusyForCallOrRecording()) {
                KaeniDiagnostics.log(
                    "hearing_failed", "reason=mic_busy engine=$engine"
                )
                KaeniStateHolder.update {
                    it.copy(
                        wakeEngineStatus =
                            "الميكروفون مشغول بمكالمة أو تسجيل تاني، هيرجع يسمع لوحده"
                    )
                }
                goToSleep(clearError = true)
                return@Runnable
            }
            setState(RobotState.LISTENING, "بيسمعك… اتكلم على مهلك")
            when (engine) {
                HearingRetryPolicy.Engine.MIDAD -> listenOfflineStt()
                HearingRetryPolicy.Engine.GOOGLE -> {
                    if (!startRecognizer(
                            RecognitionMode.COMMAND,
                            isContinuation = isContinuation
                        )
                    ) {
                        onHearingFailure(
                            HearingRetryPolicy.Engine.GOOGLE,
                            "recognizer_start_failed", ""
                        )
                    }
                }
            }
        }
        if (delayMs > 0L) {
            mainHandler.postDelayed(task, delayMs)
        } else {
            task.run()
        }
    }

    /**
     * One hearing attempt failed. Recover inside the same wake
     * cycle per HearingRetryPolicy — ask only for the missing
     * part, or silently try the other engine — and only after
     * the attempt cap say so once, with a clear alternative.
     * Every failure logs its classified reason.
     */
    private fun onHearingFailure(
        engine: HearingRetryPolicy.Engine,
        reason: String,
        partial: String,
        fatal: Boolean = false
    ) {
        if (isDestroyed) return
        KaeniDiagnostics.log(
            "hearing_failed",
            "reason=$reason engine=$engine attempt=$hearingAttempts " +
                "partial_len=${partial.length} " +
                "peak_rms_db=${"%.1f".format(peakCommandRmsDb)}"
        )
        if (!settingsRepo.settings.value.serviceEnabledByUser) {
            maybeStopTransientService()
            return
        }
        val other = HearingRetryPolicy.otherEngine(engine)
        val otherAvailable = when (other) {
            HearingRetryPolicy.Engine.MIDAD ->
                OfflineStt.isDownloaded(this)
            HearingRetryPolicy.Engine.GOOGLE ->
                hasInternet() && try {
                    SpeechRecognizer.isRecognitionAvailable(this)
                } catch (_: Exception) {
                    false
                }
        }
        when (HearingRetryPolicy.decide(
            attemptsMade = hearingAttempts,
            failedEngine = engine,
            otherEngineAvailable = otherAvailable,
            partialTranscript = partial,
            askedMissingPartAlready = askedMissingPart,
            fatal = fatal
        )) {
            HearingRetryPolicy.Action.ASK_MISSING_PART -> {
                askedMissingPart = true
                // Ask only for the rest; what was heard is kept
                // and merged, never repeated from zero.
                speak("كمّل يا صاحبي، كنت بتقول إيه؟", afterSpeech = {
                    if (!isDestroyed) {
                        pendingContinuationBase = partial
                        startHearing(engine, isContinuation = true)
                    }
                })
            }
            HearingRetryPolicy.Action.RETRY_OTHER_ENGINE -> {
                KaeniDiagnostics.log(
                    "hearing_retry_other_engine", "to=$other"
                )
                setState(RobotState.LISTENING, "بيسمعك تاني… قولها على مهلك")
                startHearing(other, delayMs = 350L)
            }
            HearingRetryPolicy.Action.RETRY_SAME_ENGINE -> {
                KaeniDiagnostics.log(
                    "hearing_retry_same_engine", "engine=$engine"
                )
                setState(RobotState.LISTENING, "بيسمعك تاني… قولها على مهلك")
                startHearing(engine, delayMs = 700L)
            }
            HearingRetryPolicy.Action.GIVE_UP -> {
                showError(
                    when (reason) {
                        "permission" ->
                            "صلاحية الميكروفون مطلوبة عشان أسمعك يا صاحبي."
                        "low_volume", "low_volume_or_no_speech" ->
                            "الصوت واطي عليّا يا صاحبي. قرّب من الموبايل وقولها، أو دوس على وشي واتكلم."
                        "mic_busy", "recognizer_busy", "audio_error" ->
                            "الميكروفون مشغول لحظة يا صاحبي. استنى ثانية ودوس على وشي واتكلم."
                        "network" ->
                            "النت فصل وأنا بسمعك يا صاحبي. دوس على وشي وقولها تاني."
                        else ->
                            "مسمعتش كلام واضح يا صاحبي رغم كذا محاولة. قرّب من الموبايل وقولها على مهلك، أو دوس على وشي واتكلم."
                    }
                )
            }
        }
    }

    /**
     * A Google command result. If the recognizer endpointed before
     * enough silence had really passed (breath pause), hold the
     * transcript and reopen the mic for the continuation instead
     * of answering half a question; merge when he resumes, answer
     * the held text when the owed silence finally passes.
     */
    private fun handleCommandResult(text: String) {
        val held = pendingContinuationBase
        if (held != null) {
            clearPendingContinuation()
            KaeniDiagnostics.log("endpoint_continuation_merged")
            processUserUtterance(
                EndpointPolicy.mergeContinuation(held, text)
            )
            return
        }
        val now = System.currentTimeMillis()
        val silenceMs = if (lastCommandSpeechAtMs > 0L) {
            now - lastCommandSpeechAtMs
        } else {
            Long.MAX_VALUE / 2
        }
        val speechMs = if (commandSpeechStartedAtMs > 0L &&
            lastCommandSpeechAtMs >= commandSpeechStartedAtMs
        ) {
            lastCommandSpeechAtMs - commandSpeechStartedAtMs
        } else {
            0L
        }
        val canContinue =
            settingsRepo.settings.value.serviceEnabledByUser &&
                !isMicBusyForCallOrRecording() && hasMicPermission()
        if (!canContinue || !EndpointPolicy.shouldHoldForContinuation(
                transcript = text,
                silenceSinceSpeechMs = silenceMs,
                speechMs = speechMs,
                alreadyContinued = false
            )
        ) {
            processUserUtterance(text)
            return
        }
        pendingContinuationBase = text
        KaeniDiagnostics.log(
            "endpoint_hold_for_continuation",
            "silence_ms=$silenceMs speech_ms=$speechMs"
        )
        setState(RobotState.LISTENING, "بيسمعك… كمّل على مهلك")
        if (!startRecognizer(RecognitionMode.COMMAND, isContinuation = true)) {
            clearPendingContinuation()
            processUserUtterance(text)
            return
        }
        val waitMs = EndpointPolicy.continuationWaitMs(
            transcript = text,
            silenceSinceSpeechMs = silenceMs,
            speechMs = speechMs
        )
        val wait = Runnable {
            continuationWaitRunnable = null
            if (isDestroyed) return@Runnable
            val base = pendingContinuationBase ?: return@Runnable
            // Enough silence has now truly passed with no resume.
            clearPendingContinuation()
            stopRecognitionInternal()
            processUserUtterance(base)
        }
        continuationWaitRunnable = wait
        mainHandler.postDelayed(wait, waitMs)
    }

    private fun destroySpeechRecognizer() {
        val recognizer = speechRecognizer
        speechRecognizer = null
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
    }

    // ---- Wake word matching ----

    /**
     * Create the wake engine off the main thread (its constructor
     * reads template files from disk) and deliver it on the main
     * thread. Callers that only need counts/status must not force
     * synchronous creation on the main thread.
     */
    private fun ensureWakeEngine(onReady: (WakeWordEngine) -> Unit) {
        wakeEngine?.let {
            onReady(it)
            return
        }
        wakeEngineWaiters.add(onReady)
        if (wakeEngineInitJob?.isActive == true) return
        wakeEngineInitJob = serviceScope.launch(Dispatchers.IO) {
            val engine = try {
                WakeWordEngine(
                    context = this@KaeniService,
                    onDetected = {
                        mainHandler.post {
                            if (!isDestroyed &&
                                settingsRepo.settings.value.serviceEnabledByUser
                            ) {
                                wakeAndListen()
                            }
                        }
                    },
                    onStatus = { status ->
                        mainHandler.post {
                            if (isDestroyed) return@post
                            KaeniStateHolder.update {
                                it.copy(
                                    wakeEngineStatus = status,
                                    wakeTemplateCount = wakeEngine
                                        ?.templateCount(WakePhrase.KAENI)
                                        ?: it.wakeTemplateCount,
                                    wakeCustomTemplateCount = wakeEngine
                                        ?.templateCount(WakePhrase.CUSTOM)
                                        ?: it.wakeCustomTemplateCount,
                                    wakeNegativeTemplateCount = wakeEngine
                                        ?.negativeTemplateCount
                                        ?: it.wakeNegativeTemplateCount
                                )
                            }
                        }
                    }
                ).also { created ->
                    created.setSensitivity(
                        settingsRepo.settings.value.wakeSensitivity
                    )
                    created.setCustomPhraseName(
                        settingsRepo.settings.value.customWakePhraseName
                    )
                }
            } catch (_: Exception) {
                null
            }
            mainHandler.post {
                wakeEngineInitJob = null
                val waiters = wakeEngineWaiters.toList()
                wakeEngineWaiters.clear()
                if (engine == null || isDestroyed) {
                    engine?.stop()
                    if (!isDestroyed) {
                        KaeniStateHolder.update {
                            it.copy(
                                isWakeListening = false,
                                isEnrollingWakeWord = false,
                                wakeEnrollingPhraseName = "",
                                wakeEngineStatus =
                                    "محرك الصحيان معرفش يبدأ، اقفل كائني وافتحه تاني"
                            )
                        }
                        maybeStopTransientService()
                    }
                    return@post
                }
                wakeEngine = engine
                waiters.forEach { waiter ->
                    try {
                        waiter(engine)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun phraseFromIntent(intent: Intent?): WakePhrase =
        if (intent?.getStringExtra(EXTRA_WAKE_PHRASE) == WakePhrase.CUSTOM.name) {
            WakePhrase.CUSTOM
        } else {
            WakePhrase.KAENI
        }

    private fun publishWakeCounts() {
        val engine = wakeEngine ?: return
        KaeniStateHolder.update {
            it.copy(
                wakeTemplateCount = engine.templateCount(WakePhrase.KAENI),
                wakeCustomTemplateCount = engine.templateCount(WakePhrase.CUSTOM),
                wakeNegativeTemplateCount = engine.negativeTemplateCount
            )
        }
    }

    private fun beginEnrollmentUi(phraseName: String, prompt: String) {
        cancelScheduledRunnables()
        activeAiJob?.cancel()
        activeTtsJob?.cancel()
        rmsAnimJob?.cancel()
        stopMediaPlayer()
        currentUtteranceId = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        stopAllListening()
        setState(RobotState.SLEEPING, "نايم")
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = true,
                wakeEnrollingPhraseName = phraseName,
                wakeEnrollmentMessage = prompt,
                isWakeListening = false
            )
        }
    }

    private fun enrollNegativeWakeSample() {
        if (!hasMicPermission()) {
            KaeniStateHolder.update {
                it.copy(
                    hasMicPermission = false,
                    wakeEnrollmentMessage = "اسمح بصلاحية الميكروفون الأول"
                )
            }
            maybeStopTransientService()
            return
        }
        if (KaeniStateHolder.uiState.value.isEnrollingWakeWord) return
        val gen = ++enrollGeneration
        beginEnrollmentUi("عينة رفض", "قول الكلمة أو الصوت اللي بيصحيه غلط دلوقتي…")
        ensureWakeEngine { engine ->
            if (gen != enrollGeneration) return@ensureWakeEngine
            wakeOpsJob = serviceScope.launch(Dispatchers.IO) {
                val message = try {
                    engine.enrollNegative()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "التسجيل فشل، جرب تاني"
                }
                mainHandler.post {
                    if (isDestroyed || gen != enrollGeneration) return@post
                    KaeniStateHolder.update {
                        it.copy(
                            isEnrollingWakeWord = false,
                            wakeEnrollingPhraseName = "",
                            wakeEnrollmentMessage = message,
                            wakeNegativeTemplateCount = engine.negativeTemplateCount
                        )
                    }
                    maybeScheduleWakeWord()
                    maybeStopTransientService()
                }
            }
        }
    }

    private fun clearNegativeWakeSamples() {
        // Bump first: an enrollment still recording must not commit
        // after this clear, and its late completion must not
        // overwrite the clear result in the UI.
        val gen = ++enrollGeneration
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = true,
                wakeEnrollingPhraseName = "عينة رفض",
                wakeEnrollmentMessage = "بيمسح عينات الرفض…",
                isWakeListening = false
            )
        }
        ensureWakeEngine { engine ->
            if (gen != enrollGeneration) return@ensureWakeEngine
            // Stop immediately (interrupts any enrollment capture),
            // delete files off the main thread.
            engine.stop()
            wakeOpsJob = serviceScope.launch(Dispatchers.IO) {
                val message = try {
                    engine.clearNegativeTemplates()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "معرفتش أمسح عينات الرفض من الموبايل، جرب تاني"
                }
                mainHandler.post {
                    if (isDestroyed || gen != enrollGeneration) return@post
                    KaeniStateHolder.update {
                        it.copy(
                            isEnrollingWakeWord = false,
                            wakeEnrollingPhraseName = "",
                            wakeEnrollmentMessage = message,
                            wakeNegativeTemplateCount = engine.negativeTemplateCount
                        )
                    }
                    maybeScheduleWakeWord()
                    maybeStopTransientService()
                }
            }
        }
    }

    private fun enrollWakeWordSample(phrase: WakePhrase) {
        if (!hasMicPermission()) {
            KaeniStateHolder.update {
                it.copy(
                    hasMicPermission = false,
                    wakeEnrollmentMessage = "اسمح بصلاحية الميكروفون الأول"
                )
            }
            maybeStopTransientService()
            return
        }
        if (KaeniStateHolder.uiState.value.isEnrollingWakeWord) return
        val gen = ++enrollGeneration
        val phraseName = if (phrase == WakePhrase.CUSTOM) {
            settingsRepo.settings.value.customWakePhraseName
        } else {
            phrase.defaultName
        }
        beginEnrollmentUi(
            phraseName,
            "قول «$phraseName» دلوقتي بصوتك الطبيعي…"
        )
        ensureWakeEngine { engine ->
            if (gen != enrollGeneration) return@ensureWakeEngine
            engine.setCustomPhraseName(
                settingsRepo.settings.value.customWakePhraseName
            )
            wakeOpsJob = serviceScope.launch(Dispatchers.IO) {
                val message = try {
                    engine.enrollOne(phrase)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "التسجيل فشل، جرب تاني"
                }
                mainHandler.post {
                    if (isDestroyed || gen != enrollGeneration) return@post
                    KaeniStateHolder.update {
                        it.copy(
                            isEnrollingWakeWord = false,
                            wakeEnrollingPhraseName = "",
                            wakeEnrollmentMessage = message,
                            wakeTemplateCount = engine.templateCount(WakePhrase.KAENI),
                            wakeCustomTemplateCount = engine.templateCount(WakePhrase.CUSTOM),
                            wakeNegativeTemplateCount = engine.negativeTemplateCount
                        )
                    }
                    updateNotification(KaeniStateHolder.uiState.value.robotState)
                    syncWakeWordCpuLock()
                    maybeScheduleWakeWord()
                    maybeStopTransientService()
                }
            }
        }
    }

    private fun clearWakeTemplates(phrase: WakePhrase) {
        val gen = ++enrollGeneration
        val phraseName = if (phrase == WakePhrase.CUSTOM) {
            settingsRepo.settings.value.customWakePhraseName
        } else {
            phrase.defaultName
        }
        KaeniStateHolder.update {
            it.copy(
                isEnrollingWakeWord = true,
                wakeEnrollingPhraseName = phraseName,
                wakeEnrollmentMessage = "بيمسح عينات «$phraseName»…",
                isWakeListening = false
            )
        }
        ensureWakeEngine { engine ->
            if (gen != enrollGeneration) return@ensureWakeEngine
            engine.stop()
            wakeOpsJob = serviceScope.launch(Dispatchers.IO) {
                val message = try {
                    engine.clearTemplates(phrase)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "معرفتش أمسح العينات من الموبايل، جرب تاني"
                }
                mainHandler.post {
                    if (isDestroyed || gen != enrollGeneration) return@post
                    KaeniStateHolder.update {
                        it.copy(
                            isEnrollingWakeWord = false,
                            wakeEnrollingPhraseName = "",
                            wakeEnrollmentMessage = message,
                            wakeTemplateCount = engine.templateCount(WakePhrase.KAENI),
                            wakeCustomTemplateCount = engine.templateCount(WakePhrase.CUSTOM),
                            wakeNegativeTemplateCount = engine.negativeTemplateCount,
                            isWakeListening = false
                        )
                    }
                    updateNotification(KaeniStateHolder.uiState.value.robotState)
                    syncWakeWordCpuLock()
                    maybeScheduleWakeWord()
                    maybeStopTransientService()
                }
            }
        }
    }

    /**
     * The single re-arm entry point, called after every cycle:
     * sleep, error, speech end, screen on/off, mic freeing,
     * enrollment, settings change and the watchdog below. The
     * decision itself is WakeRearmPolicy (unit-tested); here we
     * only apply it and log the reason whenever Kaeni is NOT
     * listening for his name, so «مش بيرد» always has a written
     * cause in KaeniDiagnostics instead of silence.
     */
    private fun maybeScheduleWakeWord() {
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeRetryRunnable = null
        if (isDestroyed) return
        val settings = settingsRepo.settings.value
        val engine = wakeEngine
        val recognizerAvailable = try {
            SpeechRecognizer.isRecognitionAvailable(this)
        } catch (_: Exception) {
            false
        }
        val action = WakeRearmPolicy.decide(
            enabledByUser = settings.serviceEnabledByUser,
            wakeEnabled = isWakeListeningEnabled(),
            sleeping = KaeniStateHolder.uiState.value.robotState ==
                RobotState.SLEEPING,
            micPermission = hasMicPermission(),
            micBusy = isMicBusyForCallOrRecording(),
            enrolling = KaeniStateHolder.uiState.value.isEnrollingWakeWord,
            templateCount = engine?.templateCount ?: -1,
            screenInteractive = powerManager.isInteractive,
            deskMode = settings.deskModeEnabled,
            recognizerAvailable = recognizerAvailable
        )
        logWakeArming(action, engine?.templateCount ?: -1)
        when (action) {
            WakeRearmPolicy.Action.BLOCKED_DISABLED_BY_USER -> {
                // Deliberate stop wins: no wake engine, no
                // recognizer, no CPU lock, whatever the toggles say.
                stopAllListening()
                cancelWakeWatchdog()
                KaeniStateHolder.update { it.copy(isWakeListening = false) }
                syncWakeWordCpuLock()
            }
            WakeRearmPolicy.Action.WAIT_MIC_BUSY -> {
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
                syncWakeWordCpuLock()
                scheduleWakeWatchdog()
            }
            WakeRearmPolicy.Action.NEED_ENGINE -> {
                ensureWakeEngine {
                    publishWakeCounts()
                    maybeScheduleWakeWord()
                }
                scheduleWakeWatchdog()
            }
            WakeRearmPolicy.Action.ARM_ENGINE -> {
                if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                    stopRecognitionInternal()
                }
                engine?.start()
                val running = engine?.isRunning == true
                KaeniStateHolder.update { it.copy(isWakeListening = running) }
                syncWakeWordCpuLock()
                // Engine claimed to start but is not running (dead
                // thread race): re-check soon instead of sleeping
                // deaf until some unrelated event.
                scheduleWakeWatchdog(
                    if (running) WAKE_WATCHDOG_MS else WAKE_REARM_FAST_MS
                )
            }
            WakeRearmPolicy.Action.ARM_RECOGNIZER -> {
                engine?.stop()
                syncWakeWordCpuLock()
                scheduleWakeWordRetry(850L)
                scheduleWakeWatchdog()
            }
            WakeRearmPolicy.Action.BLOCKED_NO_TEMPLATES_SCREEN_OFF,
            WakeRearmPolicy.Action.BLOCKED_NO_RECOGNIZER -> {
                engine?.stop()
                KaeniStateHolder.update {
                    it.copy(
                        isWakeListening = false,
                        wakeEngineStatus = "سجل «يا كائني» أو كلمتك ٣ مرات من الإعدادات عشان يصحى والموبايل مفتوح أو مقفول"
                    )
                }
                if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                    stopRecognitionInternal()
                }
                syncWakeWordCpuLock()
                scheduleWakeWatchdog()
            }
            else -> {
                // Wake off / not sleeping / no permission / enrolling:
                // interaction paths re-arm via goToSleep when done.
                wakeEngine?.stop()
                KaeniStateHolder.update {
                    it.copy(
                        isWakeListening = false,
                        hasMicPermission = hasMicPermission()
                    )
                }
                if (currentRecognitionMode == RecognitionMode.WAKE_WORD) {
                    stopRecognitionInternal()
                }
                syncWakeWordCpuLock()
                if (action == WakeRearmPolicy.Action.BLOCKED_NOT_SLEEPING ||
                    action == WakeRearmPolicy.Action.BLOCKED_ENROLLING
                ) {
                    cancelWakeWatchdog()
                } else {
                    scheduleWakeWatchdog()
                }
            }
        }
    }

    /** Deduped arming log: one line per reason change, with the
     *  facts that explain a missed call (templates, battery
     *  optimization — MIUI killing the service shows up here). */
    private fun logWakeArming(
        action: WakeRearmPolicy.Action,
        templateCount: Int
    ) {
        val reason = action.name
        if (reason == lastWakeBlockReason) return
        lastWakeBlockReason = reason
        val batteryOptimized = try {
            !powerManager.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            false
        }
        if (WakeRearmPolicy.isArmed(action)) {
            KaeniDiagnostics.log(
                "wake_armed",
                "via=$reason templates=$templateCount " +
                    "battery_optimized=$batteryOptimized " +
                    "screen_on=${powerManager.isInteractive}"
            )
        } else {
            KaeniDiagnostics.log(
                "wake_not_armed",
                "reason=$reason templates=$templateCount " +
                    "battery_optimized=$batteryOptimized " +
                    "screen_on=${powerManager.isInteractive}"
            )
        }
    }

    private fun cancelWakeWatchdog() {
        wakeWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeWatchdogRunnable = null
    }

    /**
     * Guaranteed re-arm heartbeat while Kaeni should be listening
     * for his name: renews the CPU lock (its 12 h timeout used to
     * expire silently on a phone left locked, after which the
     * detection thread stalled with the CPU) and restarts wake
     * listening if the engine/recognizer died without an event.
     * Pauses during interaction; goToSleep re-arms it.
     */
    private fun scheduleWakeWatchdog(delayMs: Long = WAKE_WATCHDOG_MS) {
        cancelWakeWatchdog()
        val watchdog = Runnable {
            wakeWatchdogRunnable = null
            if (isDestroyed) return@Runnable
            val settings = settingsRepo.settings.value
            if (!settings.serviceEnabledByUser ||
                !isWakeListeningEnabled() ||
                KaeniStateHolder.uiState.value.robotState !=
                    RobotState.SLEEPING ||
                KaeniStateHolder.uiState.value.isEnrollingWakeWord
            ) {
                return@Runnable
            }
            val armed = wakeEngine?.isRunning == true ||
                currentRecognitionMode == RecognitionMode.WAKE_WORD ||
                wakeRetryRunnable != null ||
                micRecheckRunnable != null
            if (!armed) {
                KaeniDiagnostics.log("wake_watchdog_rearm")
                lastWakeBlockReason = null // force a fresh reason line
                maybeScheduleWakeWord()
            } else {
                syncWakeWordCpuLock()
                scheduleWakeWatchdog()
            }
        }
        wakeWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, delayMs)
    }

    private fun scheduleWakeWordRetry(delayMs: Long) {
        wakeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            wakeRetryRunnable = null
            if (isDestroyed) return@Runnable
            if (!isWakeListeningEnabled()) return@Runnable
            if (!hasMicPermission() || isMicBusyForCallOrRecording()) {
                maybeScheduleWakeWord()
                return@Runnable
            }
            val engine = wakeEngine
            if (engine == null) {
                ensureWakeEngine { maybeScheduleWakeWord() }
                return@Runnable
            }
            if (engine.templateCount > 0) {
                maybeScheduleWakeWord()
                return@Runnable
            }
            if (!powerManager.isInteractive &&
                !settingsRepo.settings.value.deskModeEnabled
            ) {
                scheduleWakeWordRetry(30_000L)
                return@Runnable
            }
            if (KaeniStateHolder.uiState.value.robotState != RobotState.SLEEPING ||
                KaeniStateHolder.uiState.value.isEnrollingWakeWord
            ) {
                scheduleWakeWordRetry(5_000L)
                return@Runnable
            }
            if (!startRecognizer(RecognitionMode.WAKE_WORD)) {
                consecutiveWakeFailures =
                    (consecutiveWakeFailures + 1).coerceAtMost(8)
                KaeniStateHolder.update {
                    it.copy(
                        isWakeListening = false,
                        wakeEngineStatus =
                            "سجل «يا كائني» أو كلمتك ٣ مرات من الإعدادات عشان يصحى بثقة والموبايل مفتوح أو مقفول"
                    )
                }
                scheduleWakeWordRetry(wakeRetryBackoffMs())
            }
        }
        wakeRetryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun handleWakeWordCandidates(matches: List<String>) {
        // Only real call phrases may wake him through the recognizer
        // fallback, and only at the START of the utterance (optionally
        // after «اصحى»): the old contains() match woke him when the
        // phrase was merely mentioned mid-sentence by TV/conversation.
        // Generic words («اصحى» alone, «كائني» alone) never wake.
        val generic = setOf("اصحي", "كايني", "كائني")
        val wakeWords = (settingsRepo.settings.value.wakeWords
            .split(",", "،") +
            listOf("يا كائني", settingsRepo.settings.value.customWakePhraseName))
            .map { normalizeArabic(it) }
            .filter { it.isNotBlank() && it !in generic && it.replace(" ", "").length >= 4 }
            .distinct()

        for (candidate in matches) {
            val rawTokens = candidate.trim().split(Regex("\\s+"))
                .filter { it.isNotBlank() }
            val normTokens = rawTokens.map { normalizeArabic(it) }
            val remainder = WakeCandidateMatcher.remainderAfterWakePhrase(
                rawTokens = rawTokens,
                normalizedTokens = normTokens,
                normalizedWakePhrases = wakeWords
            ) ?: continue
            if (remainder.length >= 4) {
                acquireInteractionWakeLock()
                wakeScreenIfLocked()
                processUserUtterance(remainder)
            } else {
                wakeAndListen()
            }
            return
        }
        KaeniStateHolder.update { it.copy(isWakeListening = false) }
        scheduleWakeWordRetry(800L)
    }

    private fun normalizeArabic(text: String): String = ArabicText.normalize(text)

    // ---- AI processing ----

    /**
     * Daily-talk offline brain: MasryGPT when chosen and downloaded,
     * else the small Qwen; each falls back to the other on failure.
     * Never keeps both engines alive (RAM): MasryBrain.close() /
     * OfflineBrain release happen inside their ask paths on switch.
     */
    private data class OfflineReply(
        val text: String,
        val source: NoKeyRouting.ReplySource
    )

    private suspend fun askOfflineBrain(
        history: List<ChatMessage>,
        userText: String,
        hasKey: Boolean
    ): OfflineReply? {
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
            if (!reply.isNullOrBlank()) {
                return OfflineReply(
                    reply,
                    if (brain == NoKeyRouting.Brain.MASRY) {
                        NoKeyRouting.ReplySource.OFFLINE_MASRY
                    } else {
                        NoKeyRouting.ReplySource.OFFLINE_SMALL
                    }
                )
            }
        }
        return null
    }

    /**
     * Offline brain with a hard total budget and a spoken "thinking"
     * cue: a slow 1.5B load+generation used to look exactly like
     * death for minutes, wake engine stopped the whole time.
     */
    private suspend fun askOfflineBrainTimed(
        history: List<ChatMessage>,
        userText: String,
        hasKey: Boolean
    ): OfflineReply? {
        val startedAt = System.currentTimeMillis()
        val cueJob = serviceScope.launch {
            delay(7_000L)
            if (!isDestroyed &&
                KaeniStateHolder.uiState.value.robotState == RobotState.THINKING
            ) {
                mainHandler.post {
                    KaeniStateHolder.update {
                        it.copy(statusLabel = "بيفكر، ثواني يا صاحبي…")
                    }
                }
            }
        }
        return try {
            val reply = kotlinx.coroutines.withTimeoutOrNull(50_000L) {
                askOfflineBrain(history, userText, hasKey)
            }
            KaeniDiagnostics.log(
                "offline_brain_done",
                "ms=${System.currentTimeMillis() - startedAt} ok=${reply != null}"
            )
            reply
        } finally {
            cueJob.cancel()
        }
    }


    /** Executes a multi-step plan through the local command engine. */
    private fun runPlanSteps(steps: List<TaskPlanner.PlanStep>, settings: KaeniSettings) {
        val (batteryPercent, isCharging) = batteryState()
        val spokenParts = mutableListOf<String>()
        var lastAction: PhoneAction? = null
        for ((index, step) in steps.withIndex()) {
            val local = try {
                LocalReplies.tryLocalReply(step.text, batteryPercent, isCharging)
            } catch (_: Exception) {
                null
            }
            if (local == null) {
                spokenParts += "الخطوة ${index + 1} «${step.text}» مش عارف أنفذها محلياً يا صاحبي"
            } else if (local.action != null) {
                // Capture failure instead of speaking it now and
                // cutting it with the plan summary. The summary is
                // the single spoken result and must tell the truth.
                val failure = executeActionCapturingFailure(local.action)
                spokenParts += (failure ?: local.reply).trimEnd('.', '。')
                lastAction = local.action
            } else {
                spokenParts += local.reply.trimEnd('.', '。')
            }
            ActionLog.log("PLAN_STEP", step.text)
        }
        val summary = ConversationFlow.shortenForVoice(
            spokenParts.joinToString(". ") + ".", maxChars = 420
        )
        noteReplySource(NoKeyRouting.ReplySource.PLAN)
        KaeniStateHolder.update {
            it.copy(lastReplyText = summary, robotMood = RobotMood.HAPPY)
        }
        speak(summary)
    }

    /** Record where every spoken reply came from (diagnostics +
     *  Settings «آخر رد منين»), never the reply text itself. */
    @Volatile
    private var lastReplySourceLabel: String = ""

    private fun noteReplySource(
        source: NoKeyRouting.ReplySource,
        provider: String = "",
        model: String = ""
    ) {
        lastReplySourceLabel = NoKeyRouting.sourceLabel(source, provider, model)
        KaeniStateHolder.update {
            it.copy(lastReplySourceLabel = lastReplySourceLabel)
        }
        KaeniDiagnostics.log("reply_source", lastReplySourceLabel)
    }

    private fun processUserUtterance(userText: String) {
        if (isDestroyed) return
        if (!settingsRepo.settings.value.serviceEnabledByUser) {
            stopAllListening()
            maybeStopTransientService()
            return
        }
        errorGeneration++
        acquireInteractionWakeLock()
        stopAllListening()
        val now = System.currentTimeMillis()
        val normalizedNow = normalizeArabic(userText)
        val isShortReply = normalizedNow.length <= 6 &&
            normalizedNow in setOf("تمام", "ايوه", "ايوا", "اه", "لا", "لأ", "شكرا", "ماشي", "حاضر")
        if (normalizedNow.isNotBlank() &&
            !isShortReply &&
            normalizedNow == lastUtteranceNorm &&
            now - lastUtteranceAtMs < DUPLICATE_UTTERANCE_MS
        ) {
            KaeniDiagnostics.log("duplicate_utterance")
            speak("أيوه يا صاحبي، سامعك. قول طلبك على مهلك.")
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
                lastReplyText = "",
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
                noteReplySource(NoKeyRouting.ReplySource.LOCAL)
                KaeniStateHolder.update {
                    it.copy(lastReplyText = reply, robotMood = RobotMood.HAPPY)
                }
                speak(reply)
                return
            }
        }

        val (batteryPercent, isCharging) = batteryState()
        // 0.14.0 multi-step planner: «اعمل كذا وبعدين كذا» runs step by
        // step through the local command engine; consequential steps
        // (send/delete/pay/buy/call) wait for explicit confirmation.
        val pendingPlan = pendingPlanSteps
        if (pendingPlan != null) {
            pendingPlanSteps = null
            if (System.currentTimeMillis() <= pendingPlanExpiresMs) {
                when {
                    TaskPlanner.isConfirmationReply(userText) -> {
                        runPlanSteps(pendingPlan, settings)
                        return
                    }
                    TaskPlanner.isRejectionReply(userText) -> {
                        speak("تمام يا صاحبي، لغيت الخطة ومش هنفذ حاجة.")
                        return
                    }
                }
            }
        }
        // Planner narrowed (0.14.4 study): only an EXPLICIT
        // sequencing word («وبعدين»…) enters it, every step must
        // be locally understood (else the whole sentence goes to
        // local replies / the brain instead of a spoken plan
        // failure), and every plan is read back for confirmation.
        val planSteps = TaskPlanner.plan(userText)
        if (planSteps.size >= 2 && TaskPlanner.hasExplicitConnector(userText)) {
            val allLocallyUnderstood = planSteps.all { step ->
                try {
                    LocalReplies.tryLocalReply(
                        step.text, batteryPercent, isCharging
                    ) != null
                } catch (_: Exception) {
                    false
                }
            }
            if (allLocallyUnderstood) {
                pendingPlanSteps = planSteps
                pendingPlanExpiresMs = System.currentTimeMillis() + 60_000L
                val prompt = TaskPlanner.explicitConfirmationPrompt(planSteps)
                noteReplySource(NoKeyRouting.ReplySource.PLAN)
                KaeniStateHolder.update {
                    it.copy(lastReplyText = prompt, robotMood = RobotMood.CURIOUS)
                }
                speak(prompt)
                return
            }
            KaeniDiagnostics.log("plan_step_not_local_fallthrough")
        }
        val local = try {
            LocalReplies.tryLocalReply(userText, batteryPercent, isCharging)
        } catch (e: Exception) {
            KaeniDiagnostics.logError("local_reply_failed", e)
            null
        }
        if (local != null) {
            noteReplySource(NoKeyRouting.ReplySource.LOCAL)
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
        // Habit answering is OFF by default (0.14.4): a saved old
        // answer must not shadow the brain. Opt-in in Settings.
        val readyReply = if (!AssistantPrefs.habitReplyEnabled) {
            null
        } else {
            try {
                HabitStore.readyReply(userText, now)
            } catch (e: Exception) {
                KaeniDiagnostics.logError("habit_reply_failed", e)
                null
            }
        }
        if (readyReply != null) {
            noteReplySource(NoKeyRouting.ReplySource.HABIT)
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
          try {
            var reply: String? = null
            var action: PhoneAction? = null
            var mood: RobotMood? = null
            var replySource: NoKeyRouting.ReplySource? = null
            var replyProvider = ""
            var replyModel = ""

            if (route == NoKeyRouting.Route.OFFLINE_FIRST) {
                val offline = askOfflineBrainTimed(
                    historySnapshot, userText, hasKey
                )
                if (offline != null) {
                    reply = offline.text
                    replySource = offline.source
                    mood = RobotMood.HAPPY
                }
            }
            if (reply == null && hasKey) {
                when (
                    val result = AiClient.ask(
                        settings = settings,
                        history = historySnapshot,
                        userPrompt = userText,
                        batteryPercent = batteryPercent,
                        isCharging = isCharging
                    )
                ) {
                    is AiResult.Success -> {
                        reply = result.reply
                        action = result.action
                        mood = result.mood
                        replySource = NoKeyRouting.ReplySource.ONLINE
                        replyProvider = result.providerName
                        replyModel = result.modelName
                    }
                    is AiResult.Error -> {
                        // Online failed / no network: offline is
                        // the fallback (MasryGPT; Qwen only when
                        // it is the sole brain — see NoKeyRouting).
                        val offline = askOfflineBrainTimed(
                            historySnapshot, userText, hasKey
                        )
                        if (offline != null) {
                            reply = offline.text
                            replySource = offline.source
                        }
                        if (reply == null) {
                            val message = when {
                                result.userMessage.contains("429") ||
                                    result.userMessage.contains("حد") ||
                                    result.userMessage.contains("خلصت طاقتي") ->
                                    "أنا تعبت شوية وخلصت طاقتي النهاردة يا صاحبي، جربني بعد شوية."
                                result.userMessage.contains("إنترنت") ||
                                    result.userMessage.contains("مفيش نت") ->
                                    "مفيش نت دلوقتي يا صاحبي، وكلمني في الأوامر المحلية."
                                result.userMessage.contains("401") ||
                                    result.userMessage.contains("403") ||
                                    result.userMessage.contains("404") ||
                                    result.userMessage.contains("مفتاح") ||
                                    result.userMessage.contains("نموذج") ->
                                    "مفتاح الذكاء الاصطناعي أو اسم النموذج محتاج مراجعة في الإعدادات يا صاحبي."
                                else ->
                                    NoKeyRouting.spokenFailure(
                                        hasKey, masryDownloaded, smallDownloaded
                                    )
                            }
                            noteReplySource(NoKeyRouting.ReplySource.FAILURE)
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
            // 0.14.0: apologies/empty replies never become context.
            if (ReplyQuality.shouldSaveToContext(finalReply)) {
                conversationHistory.addLast(ChatMessage("user", userText))
                conversationHistory.addLast(ChatMessage("assistant", finalReply))
            }
            while (conversationHistory.size > MAX_HISTORY_MESSAGES) {
                conversationHistory.removeFirst()
            }
            replySource?.let { noteReplySource(it, replyProvider, replyModel) }
            HabitStore.recordReply(userText, finalReply)
            KaeniStateHolder.update {
                it.copy(
                    lastReplyText = finalReply,
                    robotMood = mood ?: RobotMood.NEUTRAL
                )
            }
            if (isDestroyed || !isActive) return@launch
            speakAndAct(
                reply = finalReply,
                action = action,
                phoneActionsEnabled = settings.phoneActionsEnabled,
                allowFollowUp = settings.followUpListeningEnabled
            )
          } catch (e: CancellationException) {
              throw e
          } catch (_: Exception) {
              if (!isDestroyed && isActive) {
                  showError(
                      "حصلت مشكلة وأنا بفكر يا صاحبي، ناديني وجرب تاني.",
                      autoSleepMs = 4500L
                  )
              }
          }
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
        // The toggle gates external phone control (open apps, call,
        // maps) only. Internal/async skills (weather, prayer,
        // vision, memory, notes, reminders, focus, flashlight,
        // volume, read screen) must never die silently behind it
        // after Kaeni already promised them out loud.
        val internalTypes = ASYNC_ACTION_TYPES + PhoneActionGate.INTERNAL_TYPES
        val executableAction = when {
            action == null -> null
            phoneActionsEnabled -> action
            action.type in internalTypes -> action
            else -> null
        }
        val blockedAction = if (action != null && executableAction == null) {
            KaeniDiagnostics.log("phone_action_blocked", action.type)
            action
        } else {
            null
        }
        val isInstantInternal = executableAction != null &&
            executableAction.type in setOf("FLASHLIGHT", "VOLUME", "REMEMBER", "ADD_NOTE", "ADD_REMINDER", "START_FOCUS", "STOP_FOCUS")
        // SpeechSequencePolicy is the single tested ordering rule:
        // UI-launching and async actions wait until the reply has
        // been spoken in full, so Kaeni is never cut mid-sentence
        // («مش مو»); instant internal actions may run immediately
        // because they take neither screen nor audio focus.
        val sequence = SpeechSequencePolicy.decide(
            hasAction = executableAction != null,
            actionIsInstantInternal = isInstantInternal
        )
        var spokenReply = if (blockedAction != null) {
            // Never silent, never a false promise: the full reason
            // is spoken instead of dropping the action quietly.
            reply.trimEnd('.', '。') + ". " +
                PhoneActionGate.blockedReason(blockedAction.type)
        } else {
            reply
        }
        if (sequence == SpeechSequencePolicy.Next.ACT_ONLY) {
            val failure = executableAction?.let {
                executeActionCapturingFailure(it)
            }
            if (failure != null) spokenReply = failure
        }
        val shouldFollowUp = blockedAction == null &&
            sequence == SpeechSequencePolicy.Next.SPEAK_ONLY &&
            allowFollowUp &&
            reply.trim().endsWith("؟") &&
            (System.currentTimeMillis() - lastAutoFollowUpAtMs > AUTO_FOLLOW_UP_COOLDOWN_MS)

        val after: (() -> Unit)? = when {
            sequence == SpeechSequencePolicy.Next.SPEAK_THEN_ACT &&
                executableAction != null -> {
                {
                    if (executableAction.type in ASYNC_ACTION_TYPES) {
                        // Async skills: acknowledgement was spoken;
                        // fetch now, then speak the result.
                        if (!isDestroyed) executeAsyncAction(executableAction)
                    } else {
                        val spokeFailure = !isDestroyed &&
                            executePendingAction(executableAction)
                        if (!spokeFailure) scheduleReturnToSleep()
                    }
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
        speak(spokenReply, afterSpeech = after)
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
                            settings.provider != AiProvider.GEMINI ->
                                "الكاميرا محتاجة مزوّد Gemini يا صاحبي، بدّل المزوّد من الإعدادات أو حط مفتاح Gemini."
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
            if (isDestroyed || !isActive) return@launch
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

    /**
     * Execute an action and return its failure reason, or null on
     * success. Does NOT speak the failure: callers that already
     * have a spoken reply/summary queued must fold the reason into
     * that single utterance instead of starting failure speech and
     * cutting it with the next sentence.
     */
    private fun executeActionCapturingFailure(action: PhoneAction): String? {
        return when (val res = PhoneActionExecutor.execute(this, action)) {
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
                        if (!isDestroyed) KaeniAccessibilityService.clickWhatsAppSend(
                                expectedTitle = action.json.optString("name").ifBlank { null },
                                expectedDraft = action.json.optString("text").ifBlank { null }
                            )
                    }, 1800L)
                }
                null
            }
            is ActionResult.Failed -> {
                KaeniStateHolder.update {
                    it.copy(lastReplyText = res.reason, errorMessage = res.reason)
                }
                res.reason
            }
        }
    }

    /** True when a failure was spoken (caller must not sleep over it). */
    private fun executePendingAction(action: PhoneAction): Boolean {
        val failure = executeActionCapturingFailure(action) ?: return false
        // A failed action must be heard, not only shown: the
        // reply already promised it in present tense.
        if (!isDestroyed) {
            speak(failure, afterSpeech = {
                if (!isDestroyed) scheduleReturnToSleep()
            })
            return true
        }
        return false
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
        const val ACTION_CANCEL_DOWNLOAD =
            "com.kaeni.assistant.action.CANCEL_DOWNLOAD"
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
        const val EXTRA_REMINDER_ID = "com.kaeni.assistant.extra.REMINDER_ID"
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
        private const val WAKE_NOTIFICATION_ID = 1002
        private const val DESK_RELAUNCH_DELAY_MS = 600L
        private const val DESK_RELAUNCH_ESCAPE_WINDOW_MS = 4_000L
        private const val DESK_RELAUNCH_SUPPRESS_MS = 5 * 60_000L
        private const val MAX_HISTORY_MESSAGES = 4
        private const val DUPLICATE_UTTERANCE_MS = 3_000L
        private const val MIC_BUSY_RECHECK_MS = 5_000L
        private const val WAKE_WATCHDOG_MS = 45_000L
        private const val WAKE_REARM_FAST_MS = 3_000L
        private const val CONVERSATION_RESET_MS = 3 * 60 * 1000L
        private const val MORNING_GREETING_DELAY_MS = 1_200L
        private const val MORNING_ANSWER_WINDOW_MS = 2 * 60 * 1000L
        private const val FIRST_UNLOCK_MIN_GAP_MS = 45 * 60 * 1000L
        private const val AUTO_FOLLOW_UP_COOLDOWN_MS = 12_000L
        private const val WAKE_CPU_LOCK_TIMEOUT_MS = 12 * 60 * 60_000L
        private const val REMINDER_DEDUPE_MS = 10 * 60_000L
        private const val REMINDER_NOTIFICATION_ID = 4201

        fun cancelWakeNotification(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(WAKE_NOTIFICATION_ID)
            } catch (_: Exception) {
            }
        }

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

/**
 * Pure recognizer-fallback wake matching (unit-testable): the wake
 * phrase must START the utterance (optionally after «اصحى»), never
 * merely appear inside a sentence. Returns the command remainder
 * after the phrase (possibly empty), or null for no wake.
 */
internal object WakeCandidateMatcher {
    private val PREFIX_TOKENS = setOf("اصحي", "اصحى")

    fun remainderAfterWakePhrase(
        rawTokens: List<String>,
        normalizedTokens: List<String>,
        normalizedWakePhrases: List<String>
    ): String? {
        if (rawTokens.isEmpty() || normalizedTokens.isEmpty()) return null
        val starts = if (normalizedTokens.first() in PREFIX_TOKENS) {
            listOf(0, 1)
        } else {
            listOf(0)
        }
        for (start in starts) {
            for (phrase in normalizedWakePhrases) {
                val phraseTokens = phrase.split(Regex("\\s+"))
                    .filter { it.isNotBlank() }
                if (phraseTokens.isEmpty()) continue
                if (start + phraseTokens.size > normalizedTokens.size) continue
                var matched = true
                for (i in phraseTokens.indices) {
                    if (normalizedTokens[start + i] != phraseTokens[i]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    return rawTokens
                        .drop(start + phraseTokens.size)
                        .joinToString(" ")
                        .trim()
                }
            }
        }
        return null
    }
}
