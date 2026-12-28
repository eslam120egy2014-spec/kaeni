package com.kaeni.assistant.actions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Looks up a phone number by spoken name («ابعت واتساب لفلان») in the
 * phone's contacts. Needs READ_CONTACTS, which the user grants from
 * Kaeni's settings; without it this returns null and the caller says
 * so honestly instead of guessing a number.
 */
object ContactsHelper {

    data class ContactMatch(val displayName: String, val phone: String)

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Best fuzzy match for [spokenName]: exact normalized name first,
     * then name containing the spoken words, then first-name match.
     * Returns null when nothing plausible is found.
     */
    fun findByName(context: Context, spokenName: String): ContactMatch? {
        if (!hasPermission(context)) return null
        val query = normalize(spokenName)
        if (query.isBlank()) return null
        val queryWords = query.split(" ").filter { it.length >= 2 }

        var best: ContactMatch? = null
        var bestScore = 0
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(projection[0])
                val numberIdx = cursor.getColumnIndex(projection[1])
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx).orEmpty()
                    val number = cursor.getString(numberIdx).orEmpty()
                    if (name.isBlank() || number.isBlank()) continue
                    val normName = normalize(name)
                    val score = when {
                        normName == query -> 100
                        normName.startsWith(query) -> 85
                        normName.contains(query) -> 70
                        queryWords.isNotEmpty() &&
                            queryWords.all { normName.contains(it) } -> 60
                        queryWords.firstOrNull()?.let {
                            normName.split(" ").firstOrNull() == it
                        } == true -> 50
                        else -> 0
                    }
                    if (score > bestScore) {
                        bestScore = score
                        best = ContactMatch(name, number)
                        if (score == 100) break
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return if (bestScore >= 50) best else null
    }

    private fun normalize(text: String): String {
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
}
