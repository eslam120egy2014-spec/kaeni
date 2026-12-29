package com.kaeni.assistant.service

import com.kaeni.assistant.model.VoiceEngine

/**
 * Pure acceptance-gate policies for the behaviours the user rejected
 * on a real phone. Kept free of Android types so every combination is
 * unit/fuzz tested; KaeniService only supplies the observed facts.
 */
internal object WakeFaceGate {
    enum class Decision { LAUNCH_FACE, LISTEN_ONLY, NO_LAUNCH }

    /**
     * The face may take the screen only when the phone is locked or
     * the screen is off. On an unlocked, interactive phone Kaeni
     * listens and replies without launching over whatever the user is
     * doing — a false wake must never look like the app opened itself
     * in his hand. An explicit tap is already on the face, so it
     * needs no launch either.
     */
    fun decide(
        wakeScreenOnCall: Boolean,
        screenInteractive: Boolean,
        keyguardLocked: Boolean,
        explicitUserTap: Boolean = false
    ): Decision = when {
        explicitUserTap -> Decision.NO_LAUNCH
        !wakeScreenOnCall -> Decision.NO_LAUNCH
        !screenInteractive -> Decision.LAUNCH_FACE
        keyguardLocked -> Decision.LAUNCH_FACE
        else -> Decision.LISTEN_ONLY
    }
}

internal object SpeechEnginePolicy {
    enum class Engine { OFFLINE_EGYPTIAN, DEVICE, TEXT_ONLY }

    /**
     * Egyptian first. A downloaded offline Egyptian voice beats a
     * device voice that is not ready, has no Arabic, or only speaks
     * MSA — MSA reading Egyptian words is «العربي بايظ في النطق».
     * The fallback is one-way per utterance: once the offline voice
     * has failed for this generation, the device voice finishes the
     * text and never bounces back, so speech cannot loop or be cut
     * by alternating engines.
     */
    fun decide(
        requested: VoiceEngine,
        offlineDownloaded: Boolean,
        offlineFailedThisUtterance: Boolean,
        deviceReady: Boolean,
        deviceArabicAvailable: Boolean,
        deviceIsEgyptian: Boolean
    ): Engine {
        val offlineUsable = offlineDownloaded && !offlineFailedThisUtterance
        return when (requested) {
            VoiceEngine.OFFLINE_MALE, VoiceEngine.OFFLINE_FEMALE -> when {
                offlineUsable -> Engine.OFFLINE_EGYPTIAN
                deviceReady && deviceArabicAvailable -> Engine.DEVICE
                else -> Engine.TEXT_ONLY
            }
            VoiceEngine.DEVICE -> when {
                offlineUsable &&
                    (!deviceReady || !deviceArabicAvailable || !deviceIsEgyptian) ->
                    Engine.OFFLINE_EGYPTIAN
                deviceReady && deviceArabicAvailable -> Engine.DEVICE
                offlineUsable -> Engine.OFFLINE_EGYPTIAN
                else -> Engine.TEXT_ONLY
            }
        }
    }
}

internal object SpeechSequencePolicy {
    enum class Next { SPEAK_THEN_ACT, ACT_ONLY, SPEAK_ONLY }

    /**
     * UI-launching actions run only after the reply has been spoken
     * in full. Instant internal actions (flashlight, memory, notes)
     * may run immediately because they do not take the screen or the
     * audio focus away from the sentence being spoken.
     */
    fun decide(hasAction: Boolean, actionIsInstantInternal: Boolean): Next = when {
        !hasAction -> Next.SPEAK_ONLY
        actionIsInstantInternal -> Next.ACT_ONLY
        else -> Next.SPEAK_THEN_ACT
    }

    /**
     * A scheduled return-to-sleep must never interrupt speech: any
     * new utterance cancels it, and sleep is rescheduled only after
     * speech finishes. Returns true when a pending sleep has to be
     * cancelled because speech is starting.
     */
    fun mustCancelPendingSleep(speechStarting: Boolean): Boolean = speechStarting
}
