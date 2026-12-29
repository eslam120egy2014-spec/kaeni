package com.kaeni.assistant.home

import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.util.ArabicText
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Minimal Home Assistant REST client (no libraries): the OPTIONAL
 * path to full voice control of the Roborock vacuum and other home
 * devices. The user has no Home Assistant today — he only has the
 * Roborock app — so nothing here runs until he installs Home
 * Assistant on a computer/Raspberry Pi at home, connects the
 * Roborock to it, and pastes its address + a long-lived token into
 * Kaeni's settings. There is no reliable direct Roborock control
 * from a third-party Android app without that bridge, and this
 * client does not pretend otherwise.
 *
 * All calls are blocking: always invoke from a background thread.
 *
 * Device resolution never guesses: if several entities could match
 * («النور» with three lights and no room named), the result is an
 * explicit ambiguity failure naming the candidates, not the first
 * entity in the list. Network, auth and not-found failures are
 * reported distinctly.
 *
 * NOTE (manifest, outside this file): a local `http://192.168.x.x`
 * Home Assistant needs cleartext allowed for that host —
 * `android:usesCleartextTraffic="true"` or, better, a
 * networkSecurityConfig permitting cleartext only to the LAN
 * address — otherwise Android blocks every request before it
 * leaves the phone. HTTPS addresses need no such change.
 */
object HomeAssistantClient {

    sealed class Result {
        data class Ok(val message: String) : Result()
        data class Failed(val message: String) : Result()
    }

    /** GET /api/ — proves address + token work. */
    fun testConnection(baseUrl: String, token: String): Result {
        val url = normalizeBase(baseUrl) ?: return Result.Failed("العنوان مش مظبوط.")
        if (token.isBlank()) return Result.Failed("حط التوكن الأول.")
        return try {
            val (code, _) = request("GET", "$url/api/", token, null)
            when (code) {
                200 -> Result.Ok("تمام، Home Assistant بيرد والتوكن شغال.")
                401, 403 -> Result.Failed("التوكن مرفوض، اعمل توكن جديد من بروفايل Home Assistant.")
                in 300..399 -> Result.Failed("العنوان بيحوّل لمكان تاني (كود $code)، اكتب العنوان النهائي نفسه.")
                else -> Result.Failed("Home Assistant رد بكود $code.")
            }
        } catch (e: Exception) {
            Result.Failed(networkMessage(e))
        }
    }

    /**
     * Vacuum commands: "start", "stop", "dock" (return to base).
     * Uses the configured entity id, or resolves vacuum.* entities:
     * a single vacuum, or a unique Roborock/Qrevo match. Several
     * vacuums with no unique match is an explicit failure.
     */
    fun vacuum(command: String): Result {
        val service = when (command) {
            "start" -> "start"
            "stop" -> "stop"
            "dock" -> "return_to_base"
            else -> return Result.Failed("أمر مكنسة مش معروف.")
        }
        val configured = AssistantPrefs.haVacuumEntity.trim()
        val entity = if (configured.isNotBlank()) {
            if (!configured.startsWith("vacuum.")) {
                return Result.Failed("اسم كيان المكنسة في الإعدادات لازم يبدأ بـ vacuum.")
            }
            configured
        } else {
            when (val found = findEntity("vacuum", listOf("roborock", "qrevo", "مكنسه"), emptyList())) {
                is EntityLookup.Found -> found.entityId
                is EntityLookup.Ambiguous -> return Result.Failed(
                    "لقيت أكتر من مكنسة في Home Assistant: ${found.names.joinToString("، ")}. " +
                        "اكتب اسم الكيان الصح في الإعدادات."
                )
                EntityLookup.NotFound -> return Result.Failed(
                    "Home Assistant شغال بس ملقتش مكنسة عنده. وصّل Roborock بـ Home Assistant الأول، أو اكتب اسم الكيان في الإعدادات."
                )
                is EntityLookup.Error -> return Result.Failed(found.message)
            }
        }
        return callService("vacuum", service, entity, vacuumDoneMessage(command), expectedState = null)
    }

    /**
     * Generic device on/off: target is an Arabic phrase like «النور»,
     * «لمبة الصالة» or «التكييف». Matching is on normalized text, so
     * ة/ه spelling («لمبة» vs «لمبه») cannot pick the wrong domain.
     * Extra words (the room) narrow the match; a tie is reported,
     * never resolved by list order.
     */
    fun device(target: String, turnOn: Boolean): Result {
        val norm = ArabicText.normalize(target)
        val (domain, keywords, domainWords) = when {
            ArabicText.hasAnyPhrase(norm, "نور", "النور", "لمبه", "اللمبه", "اضاءه", "الاضاءه") ||
                norm.contains("لمبه") || norm.contains("نور") ->
                Triple("light", listOf("نور", "لمبه", "lamp", "light"), setOf("نور", "النور", "لمبه", "اللمبه", "اضاءه", "الاضاءه"))
            norm.contains("تكييف") || norm.contains("مكيف") ->
                Triple("climate", listOf("تكييف", "مكيف", "ac", "air"), setOf("تكييف", "التكييف", "مكيف", "المكيف"))
            norm.contains("مروحه") ->
                Triple("fan", listOf("مروحه", "fan"), setOf("مروحه", "المروحه"))
            norm.contains("تلفزيون") || norm.contains("تي في") ->
                Triple("media_player", listOf("تلفزيون", "television", "tv"), setOf("تلفزيون", "التلفزيون", "تي", "في"))
            else -> Triple("switch", emptyList(), emptySet())
        }
        val extraWords = norm.split(" ")
            .filter { it.isNotBlank() && it !in domainWords }
            .map { it.removePrefix("ال") }
            .filter { it.length >= 2 }
        val entity = when (val found = findEntity(domain, keywords, extraWords)) {
            is EntityLookup.Found -> found.entityId
            is EntityLookup.Ambiguous -> return Result.Failed(
                "لقيت أكتر من جهاز ينفع «$target»: ${found.names.joinToString("، ")}. " +
                    "قولي اسم الأوضة أو الجهاز بالظبط."
            )
            EntityLookup.NotFound -> return Result.Failed("ملقتش جهاز «$target» في Home Assistant.")
            is EntityLookup.Error -> return Result.Failed(found.message)
        }
        val service = if (turnOn) "turn_on" else "turn_off"
        val done = if (turnOn) "شغلت $target يا صاحبي." else "طفيت $target يا صاحبي."
        val sent = if (turnOn) "بعت أمر تشغيل $target لـ Home Assistant يا صاحبي."
        else "بعت أمر إطفاء $target لـ Home Assistant يا صاحبي."
        // Only light/fan/switch report a plain on/off state to verify.
        val expected = if (domain in setOf("light", "fan", "switch")) {
            if (turnOn) "on" else "off"
        } else {
            null
        }
        return callService(domain, service, entity, done, expected, sent)
    }

    private fun vacuumDoneMessage(command: String): String = when (command) {
        "start" -> "المكنسة بدأت تنضف يا صاحبي."
        "stop" -> "وقفت المكنسة يا صاحبي."
        else -> "المكنسة راجعة مكانها يا صاحبي."
    }

    private fun callService(
        domain: String,
        service: String,
        entityId: String,
        doneMessage: String,
        expectedState: String?,
        sentMessage: String = doneMessage
    ): Result {
        val base = normalizeBase(AssistantPrefs.haBaseUrl)
            ?: return Result.Failed("عنوان Home Assistant مش مظبوط في الإعدادات.")
        val token = AssistantPrefs.haToken
        if (token.isBlank()) return Result.Failed("توكن Home Assistant مش محطوط في الإعدادات.")
        return try {
            val body = JSONObject().put("entity_id", entityId).toString()
            val (code, responseBody) =
                request("POST", "$base/api/services/$domain/$service", token, body)
            when (code) {
                200, 201 -> {
                    // HA returns the states that changed. Claim success
                    // only when the entity's reported state matches;
                    // an empty/unreadable reply means "command sent",
                    // not "device confirmed on/off".
                    val state = stateOfEntity(responseBody, entityId)
                    when {
                        expectedState == null -> Result.Ok(doneMessage)
                        state == expectedState -> Result.Ok(doneMessage)
                        state != null -> Result.Failed(
                            "بعت الأمر بس الجهاز لسه حالته «$state»، فمش متأكد إنه اتنفذ."
                        )
                        else -> Result.Ok(sentMessage)
                    }
                }
                401, 403 -> Result.Failed("توكن Home Assistant مرفوض، راجعه في الإعدادات.")
                404 -> Result.Failed("Home Assistant ملقاش الجهاز أو الخدمة دي، راجع اسم الكيان.")
                in 300..399 -> Result.Failed("عنوان Home Assistant بيحوّل لمكان تاني (كود $code)، اكتب العنوان النهائي.")
                else -> Result.Failed("Home Assistant رد بكود $code.")
            }
        } catch (e: Exception) {
            Result.Failed(networkMessage(e))
        }
    }

    private fun stateOfEntity(responseBody: String, entityId: String): String? =
        try {
            val states = JSONArray(responseBody)
            var found: String? = null
            for (i in 0 until states.length()) {
                val obj = states.optJSONObject(i) ?: continue
                if (obj.optString("entity_id") == entityId) {
                    found = obj.optString("state").ifBlank { null }
                }
            }
            found
        } catch (_: Exception) {
            null
        }

    private sealed class EntityLookup {
        data class Found(val entityId: String) : EntityLookup()
        data class Ambiguous(val names: List<String>) : EntityLookup()
        object NotFound : EntityLookup()
        data class Error(val message: String) : EntityLookup()
    }

    /**
     * Resolve one entity of [domain]. The domain word itself is never
     * a keyword (every light.* id contains "light"), and there is no
     * first-entity fallback: a unique keyword/room match wins, a
     * single entity of the domain wins, anything else is ambiguous.
     */
    private fun findEntity(
        domain: String,
        keywords: List<String>,
        extraWords: List<String>
    ): EntityLookup {
        val base = normalizeBase(AssistantPrefs.haBaseUrl)
            ?: return EntityLookup.Error("عنوان Home Assistant مش مظبوط في الإعدادات.")
        val token = AssistantPrefs.haToken
        if (token.isBlank()) {
            return EntityLookup.Error("توكن Home Assistant مش محطوط في الإعدادات.")
        }
        val (code, body) = try {
            request("GET", "$base/api/states", token, null)
        } catch (e: Exception) {
            return EntityLookup.Error(networkMessage(e))
        }
        when (code) {
            200 -> Unit
            401, 403 -> return EntityLookup.Error("توكن Home Assistant مرفوض، راجعه في الإعدادات.")
            in 300..399 -> return EntityLookup.Error(
                "عنوان Home Assistant بيحوّل لمكان تاني (كود $code)، اكتب العنوان النهائي."
            )
            else -> return EntityLookup.Error("Home Assistant رد بكود $code وأنا بدور على الجهاز.")
        }
        val states = try {
            JSONArray(body)
        } catch (_: Exception) {
            return EntityLookup.Error("رد Home Assistant مش مفهوم وأنا بدور على الجهاز.")
        }

        data class Entity(val id: String, val friendly: String, val score: Int)

        val entities = mutableListOf<Entity>()
        for (i in 0 until states.length()) {
            val obj = states.optJSONObject(i) ?: continue
            val entityId = obj.optString("entity_id")
            if (!entityId.startsWith("$domain.")) continue
            val friendly = obj.optJSONObject("attributes")
                ?.optString("friendly_name").orEmpty()
            // Match against the object id (domain prefix stripped, so
            // "light" in light.kitchen is not evidence) + friendly name,
            // both normalized the same way as the spoken target.
            val objectId = entityId.removePrefix("$domain.").replace('_', ' ')
            val haystack = ArabicText.normalize("$objectId $friendly")
            var score = 0
            for (word in extraWords) {
                if (haystack.contains(word)) score += 3
            }
            for (keyword in keywords) {
                val kw = ArabicText.normalize(keyword)
                val hit = if (kw.length <= 2) {
                    ArabicText.hasPhrase(haystack, kw)
                } else {
                    haystack.contains(kw)
                }
                if (kw.isNotBlank() && hit) score += 1
            }
            entities += Entity(entityId, friendly.ifBlank { entityId }, score)
        }
        if (entities.isEmpty()) return EntityLookup.NotFound

        val bestScore = entities.maxOf { it.score }
        if (bestScore > 0) {
            val best = entities.filter { it.score == bestScore }
            return if (best.size == 1) {
                EntityLookup.Found(best.first().id)
            } else {
                EntityLookup.Ambiguous(best.map { it.friendly }.take(4))
            }
        }
        // No name evidence at all: only unambiguous when there is
        // exactly one device of this kind in the house.
        return if (entities.size == 1) {
            EntityLookup.Found(entities.first().id)
        } else {
            EntityLookup.Ambiguous(entities.map { it.friendly }.take(4))
        }
    }

    /** Distinct, honest network failures instead of one vague message. */
    private fun networkMessage(e: Exception): String {
        val detail = e.localizedMessage.orEmpty()
        return when {
            detail.contains("Cleartext", ignoreCase = true) ->
                "أندرويد مانع الاتصال المحلي غير المشفر (HTTP) بـ Home Assistant. " +
                    "محتاج تفعيل cleartext لعنوان البيت في إعدادات التطبيق (المانيفست) أو عنوان HTTPS."
            e is UnknownHostException ->
                "معرفتش أوصل لعنوان Home Assistant، الاسم أو الرقم مش بيتحل. اتأكد من العنوان وإن الموبايل على شبكة البيت."
            e is ConnectException ->
                "Home Assistant رفض الاتصال أو مش شغال على العنوان ده. اتأكد إنه شغال والبورت صح (غالباً 8123)."
            e is SocketTimeoutException ->
                "Home Assistant مبيردش، الاتصال خد وقت طويل. اتأكد إن الموبايل على نفس شبكة البيت."
            e is SSLException ->
                "مشكلة شهادة HTTPS مع Home Assistant: ${detail.ifBlank { "الشهادة مش موثوقة" }}."
            e is IOException ->
                "معرفتش أوصل لـ Home Assistant: ${detail.ifBlank { "خطأ شبكة" }}. اتأكد إن الموبايل على نفس شبكة البيت والعنوان صح."
            else ->
                "معرفتش أكلم Home Assistant: ${detail.ifBlank { "خطأ غير معروف" }}."
        }
    }

    private fun normalizeBase(raw: String): String? {
        var url = raw.trim().trimEnd('/')
        if (url.isBlank() || url.any { it.isWhitespace() }) return null
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            url = "http://$url"
        }
        // Users often paste the API root; strip it back to the base.
        if (url.endsWith("/api", ignoreCase = true)) {
            url = url.dropLast(4).trimEnd('/')
        }
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        if (uri.host.isNullOrBlank()) return null
        // No embedded credentials: the token travels in the header.
        if (!uri.userInfo.isNullOrBlank()) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        // Cleartext is only for the home LAN: the token must never
        // travel over plain HTTP to a public address.
        if (uri.scheme?.lowercase() == "http" && !isLocalHost(uri.host)) return null
        return url
    }

    private fun isLocalHost(host: String?): Boolean {
        val h = host?.lowercase()?.trim('[', ']') ?: return false
        if (h == "localhost" || h.endsWith(".local") || !h.contains('.')) return true
        val parts = h.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 || parts[0] == 127 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168)
    }

    private fun request(
        method: String,
        url: String,
        token: String,
        jsonBody: String?
    ): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 8_000
            // Never follow a redirect with the Authorization header.
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            if (jsonBody != null) doOutput = true
        }
        try {
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                // Cap the read: /api/states on a big house is large,
                // but never unbounded.
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < MAX_BODY_CHARS) {
                    val read = reader.read(buf)
                    if (read < 0) break
                    sb.append(buf, 0, minOf(read, MAX_BODY_CHARS - sb.length))
                }
                sb.toString()
            }.orEmpty()
            return code to body
        } finally {
            conn.disconnect()
        }
    }

    private const val MAX_BODY_CHARS = 2_000_000
}
