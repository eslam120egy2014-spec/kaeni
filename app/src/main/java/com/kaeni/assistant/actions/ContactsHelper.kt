package com.kaeni.assistant.actions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.kaeni.assistant.util.ArabicText

/**
 * Looks up a phone number by spoken name («ابعت واتساب لفلان») in the
 * phone's contacts. Needs READ_CONTACTS, which the user grants from
 * Kaeni's settings; without it this returns null and the caller says
 * so honestly instead of guessing a number.
 *
 * Safety rules (a wrong WhatsApp recipient is worse than no send):
 * - Matching is on whole words only: «علي» never matches «علياء».
 * - If two different people tie at the top score, the result is
 *   [Lookup.Ambiguous] — the caller must ask, never pick the first.
 * - For one person with several numbers, a mobile (then the primary
 *   number) is preferred over a landline.
 */
object ContactsHelper {

    data class ContactMatch(val displayName: String, val phone: String)

    sealed class Lookup {
        data class Found(val match: ContactMatch) : Lookup()
        data class Ambiguous(val names: List<String>) : Lookup()
        object NotFound : Lookup()
        object NoPermission : Lookup()
        object Error : Lookup()
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED

    /** Back-compatible: the match, or null when absent/ambiguous/error. */
    fun findByName(context: Context, spokenName: String): ContactMatch? =
        (findByNameDetailed(context, spokenName) as? Lookup.Found)?.match

    fun findByNameDetailed(context: Context, spokenName: String): Lookup {
        if (!hasPermission(context)) return Lookup.NoPermission
        val query = normalize(spokenName)
        if (query.isBlank()) return Lookup.NotFound
        val queryWords = query.split(" ").filter { it.length >= 2 }
        if (queryWords.isEmpty()) return Lookup.NotFound

        return try {
            // Fast path: let SQLite filter by the first spoken word
            // (with ة/ه and ي/ى spelling variants) instead of walking
            // every phone row on the calling thread. Only trusted
            // when it yields a strong (exact/prefix) match; otherwise
            // fall through to the capped full scan so a spelling the
            // LIKE missed cannot hide a better candidate.
            val filtered = queryCandidates(context, likeSelection(queryWords.first()))
            val filteredResult = rank(query, queryWords, filtered)
            if (filteredResult.lookup is Lookup.Found && filteredResult.score >= 85) {
                return filteredResult.lookup
            }
            val all = queryCandidates(context, null)
            rank(query, queryWords, all).lookup
        } catch (_: Exception) {
            // Not swallowed into "not found": the caller can say the
            // contacts could not be read instead of claiming absence.
            Lookup.Error
        }
    }

    private data class Candidate(
        val displayName: String,
        val phone: String,
        val isMobile: Boolean,
        val isPrimary: Boolean
    )

    private data class Ranked(val lookup: Lookup, val score: Int)

    private fun queryCandidates(
        context: Context,
        selection: Pair<String, Array<String>>?
    ): List<Candidate> {
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
        )
        val out = mutableListOf<Candidate>()
        context.contentResolver.query(
            uri,
            projection,
            selection?.first,
            selection?.second,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(projection[0])
            val numberIdx = cursor.getColumnIndex(projection[1])
            val typeIdx = cursor.getColumnIndex(projection[2])
            val primaryIdx = cursor.getColumnIndex(projection[3])
            var scanned = 0
            while (cursor.moveToNext() && scanned < MAX_SCAN_ROWS) {
                scanned++
                val name = cursor.getString(nameIdx).orEmpty()
                val number = cursor.getString(numberIdx).orEmpty()
                if (name.isBlank() || !isPlausiblePhone(number)) continue
                val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                out += Candidate(
                    displayName = name,
                    phone = number,
                    isMobile = type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE ||
                        type == ContactsContract.CommonDataKinds.Phone.TYPE_WORK_MOBILE,
                    isPrimary = primaryIdx >= 0 && cursor.getInt(primaryIdx) != 0
                )
            }
        }
        return out
    }

    /** LIKE patterns for the first word with common spelling variants. */
    private fun likeSelection(firstWord: String): Pair<String, Array<String>> {
        val variants = linkedSetOf(firstWord)
        variants += firstWord.replace('ه', 'ة')
        variants += firstWord.replace('ي', 'ى')
        variants += firstWord.replace('ه', 'ة').replace('ي', 'ى')
        // Alef/hamza spellings («أسماء» vs «اسماء»): a pattern without
        // the leading alef still filters, and scoring re-checks words.
        if (firstWord.startsWith("ا") && firstWord.length > 3) {
            variants += firstWord.drop(1)
        }
        val escaped = variants.map {
            "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        }
        val clause = escaped.joinToString(" OR ") {
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? ESCAPE '\\'"
        }
        return clause to escaped.toTypedArray()
    }

    private fun rank(
        query: String,
        queryWords: List<String>,
        candidates: List<Candidate>
    ): Ranked {
        // Best number per distinct person (normalized name): mobile
        // first, then primary, so a landline never wins by row order.
        val byPerson = LinkedHashMap<String, Candidate>()
        for (cand in candidates) {
            val key = normalize(cand.displayName)
            if (key.isBlank()) continue
            val existing = byPerson[key]
            if (existing == null || numberRank(cand) > numberRank(existing)) {
                byPerson[key] = cand
            }
        }

        val scored = byPerson.values.mapNotNull { cand ->
            val score = scoreName(query, queryWords, normalize(cand.displayName))
            if (score >= 50) cand to score else null
        }.sortedWith(
            compareByDescending<Pair<Candidate, Int>> { it.second }
                .thenBy { normalize(it.first.displayName) }
        )
        if (scored.isEmpty()) return Ranked(Lookup.NotFound, 0)

        val topScore = scored.first().second
        val tied = scored.filter { it.second == topScore }
            .map { it.first.displayName }
            .distinct()
        return if (tied.size > 1) {
            // Equal candidates: asking beats messaging the wrong person.
            Ranked(Lookup.Ambiguous(tied.take(4)), topScore)
        } else {
            val winner = scored.first().first
            Ranked(
                Lookup.Found(ContactMatch(winner.displayName, winner.phone)),
                topScore
            )
        }
    }

    private fun numberRank(cand: Candidate): Int =
        (if (cand.isMobile) 2 else 0) + (if (cand.isPrimary) 1 else 0)

    /**
     * Whole-word scoring only. 100 exact name, 85 spoken words are the
     * leading words of the name, 70 all spoken words appear as whole
     * words, 50 first-name-only match for a single spoken word.
     */
    internal fun scoreName(query: String, queryWords: List<String>, normName: String): Int {
        if (normName.isBlank() || queryWords.isEmpty()) return 0
        val nameWords = normName.split(" ").filter { it.isNotBlank() }
        return when {
            normName == query -> 100
            // A single spoken word matching a first name is only
            // the weak 50 below, however many names share it.
            queryWords.size >= 2 && nameWords.size > queryWords.size &&
                nameWords.subList(0, queryWords.size) == queryWords -> 85
            queryWords.size >= 2 && queryWords.all { it in nameWords } -> 70
            queryWords.size == 1 && nameWords.firstOrNull() == queryWords.first() -> 50
            else -> 0
        }
    }

    private fun isPlausiblePhone(number: String): Boolean {
        val digits = number.count { it.isDigit() }
        return digits in 7..15
    }

    private fun normalize(text: String): String = ArabicText.normalizeName(text)

    /** Bound on rows walked in the fallback scan. */
    private const val MAX_SCAN_ROWS = 10_000
}
