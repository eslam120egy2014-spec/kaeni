package com.kaeni.assistant.ai

import kotlinx.coroutines.sync.Mutex

/**
 * Pure routing for "zero keys" mode, unit-tested.
 *
 * Kaeni must answer with no API key at all once a brain is downloaded:
 * local replies first (handled by the caller), then the Egyptian brain
 * if downloaded, else the small brain. Manual settings toggles
 * (brain choice / offline enabled) must never silently disable the
 * only brain the user has when there is no key.
 */
object NoKeyRouting {

    /**
     * Serialises the two on-device engines. Both brains hold this
     * gate for the whole ask and close the other engine before
     * loading their own, so the 1.5B and the MediaPipe engine are
     * never alive at the same time on a 6–8 GB phone — not even
     * when two asks race (each used to close an other that had not
     * loaded yet, then both loaded).
     */
    internal val engineGate = Mutex()

    enum class Brain { MASRY, SMALL }

    enum class Route {
        /** No key, no downloaded brain: local replies + spoken guidance. */
        LOCAL_ONLY,

        /** Answer from a downloaded on-device brain, in [brainOrder]. */
        OFFLINE_FIRST,

        /** Hard question with a key: online first, offline as fallback. */
        ONLINE_FIRST
    }

    /**
     * Order to try downloaded brains. With no key the Egyptian brain
     * always leads (it is the strong-Egyptian one he downloaded);
     * with a key his saved choice leads.
     */
    fun brainOrder(
        hasKey: Boolean,
        choice: String,
        masryDownloaded: Boolean,
        smallDownloaded: Boolean
    ): List<Brain> {
        val available = mutableListOf<Brain>()
        val preferMasry = !hasKey || choice == "masry"
        if (preferMasry) {
            if (masryDownloaded) available += Brain.MASRY
            if (smallDownloaded) available += Brain.SMALL
        } else {
            if (smallDownloaded) available += Brain.SMALL
            if (masryDownloaded) available += Brain.MASRY
        }
        return available
    }

    fun route(
        hasKey: Boolean,
        offlineEnabledToggle: Boolean,
        masryDownloaded: Boolean,
        smallDownloaded: Boolean,
        hardQuestion: Boolean
    ): Route {
        val anyBrain = masryDownloaded || smallDownloaded
        if (!hasKey) {
            // Zero-key mode ignores the manual toggle: a downloaded
            // brain is the only brain, so it answers, hard or not.
            return if (anyBrain) Route.OFFLINE_FIRST else Route.LOCAL_ONLY
        }
        if (!anyBrain || !offlineEnabledToggle) return Route.ONLINE_FIRST
        return if (hardQuestion) Route.ONLINE_FIRST else Route.OFFLINE_FIRST
    }

    /** Spoken Egyptian reason when nothing could answer. Never silent. */
    fun spokenFailure(
        hasKey: Boolean,
        masryDownloaded: Boolean,
        smallDownloaded: Boolean
    ): String = when {
        !hasKey && !masryDownloaded && !smallDownloaded ->
            "أنا شغال من غير مفتاح في الأوامر المحلية زي الساعة وملخص اليوم، " +
                "بس الكلام العام محتاج مخ على الموبايل. حمّل المخ المصري من الإعدادات " +
                "وهرد عليك من غير أي مفتاح."
        !hasKey ->
            "المخ اللي على الموبايل معرفش يرد المرة دي يا صاحبي. " +
                "جرب تقولها تاني، أو قولي أمر محلي زي الساعة كام."
        else ->
            "دماغي مش راضية تشتغل دلوقتي يا صاحبي، جربني كمان شوية."
    }
}
