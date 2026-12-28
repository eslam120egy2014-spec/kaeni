package com.kaeni.assistant.home

import com.kaeni.assistant.data.AssistantPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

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
                else -> Result.Failed("Home Assistant رد بكود $code.")
            }
        } catch (e: Exception) {
            Result.Failed("معرفتش أوصل لـ Home Assistant: ${e.localizedMessage ?: "خطأ شبكة"}. اتأكد إن الموبايل على نفس شبكة البيت والعنوان صح.")
        }
    }

    /**
     * Vacuum commands: "start", "stop", "dock" (return to base).
     * Uses the configured entity id, or finds the first vacuum.*
     * entity Home Assistant knows about.
     */
    fun vacuum(command: String): Result {
        val service = when (command) {
            "start" -> "start"
            "stop" -> "stop"
            "dock" -> "return_to_base"
            else -> return Result.Failed("أمر مكنسة مش معروف.")
        }
        val entity = AssistantPrefs.haVacuumEntity.ifBlank {
            findEntity(domain = "vacuum", keywords = listOf("roborock", "qrevo", "مكنسة", "vacuum"))
        } ?: return Result.Failed(
            "Home Assistant شغال بس ملقتش مكنسة عنده. وصّل Roborock بـ Home Assistant الأول، أو اكتب اسم الكيان في الإعدادات."
        )
        return callService("vacuum", service, entity, vacuumDoneMessage(command))
    }

    /**
     * Generic device on/off: target is an Arabic word like «النور»
     * or «التكييف». Resolves against light/switch/climate/fan
     * entities by friendly name, falling back to the first entity
     * of the matching domain.
     */
    fun device(target: String, turnOn: Boolean): Result {
        val (domain, keywords) = when {
            target.contains("نور") || target.contains("لمبة") || target.contains("إضاءة") ->
                "light" to listOf("light", "نور", "لمبة", "living", "room")
            target.contains("تكييف") || target.contains("مكيف") ->
                "climate" to listOf("climate", "تكييف", "ac", "air")
            target.contains("مروحة") ->
                "fan" to listOf("fan", "مروحة")
            target.contains("تلفزيون") || target.contains("تي في") ->
                "media_player" to listOf("tv", "تلفزيون", "television")
            else -> "switch" to listOf(target)
        }
        val entity = findEntity(domain, keywords)
            ?: return Result.Failed("ملقتش جهاز «$target» في Home Assistant.")
        val service = if (turnOn) "turn_on" else "turn_off"
        val done = if (turnOn) "شغلت $target يا صاحبي." else "طفيت $target يا صاحبي."
        return callService(domain, service, entity, done)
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
        doneMessage: String
    ): Result {
        val base = normalizeBase(AssistantPrefs.haBaseUrl)
            ?: return Result.Failed("عنوان Home Assistant مش مظبوط في الإعدادات.")
        val token = AssistantPrefs.haToken
        if (token.isBlank()) return Result.Failed("توكن Home Assistant مش محطوط في الإعدادات.")
        return try {
            val body = JSONObject().put("entity_id", entityId).toString()
            val (code, _) = request("POST", "$base/api/services/$domain/$service", token, body)
            when (code) {
                200, 201 -> Result.Ok(doneMessage)
                401, 403 -> Result.Failed("توكن Home Assistant مرفوض، راجعه في الإعدادات.")
                404 -> Result.Failed("Home Assistant ملقاش الجهاز ده، راجع اسم الكيان.")
                else -> Result.Failed("Home Assistant رد بكود $code.")
            }
        } catch (e: Exception) {
            Result.Failed("معرفتش أوصل لـ Home Assistant: ${e.localizedMessage ?: "خطأ شبكة"}.")
        }
    }

    /** First entity of [domain] whose id/friendly name matches a keyword, else first of domain. */
    private fun findEntity(domain: String, keywords: List<String>): String? {
        val base = normalizeBase(AssistantPrefs.haBaseUrl) ?: return null
        val token = AssistantPrefs.haToken
        if (token.isBlank()) return null
        return try {
            val (code, body) = request("GET", "$base/api/states", token, null)
            if (code != 200) return null
            val states = JSONArray(body)
            var firstOfDomain: String? = null
            for (i in 0 until states.length()) {
                val obj = states.optJSONObject(i) ?: continue
                val entityId = obj.optString("entity_id")
                if (!entityId.startsWith("$domain.")) continue
                if (firstOfDomain == null) firstOfDomain = entityId
                val friendly = obj.optJSONObject("attributes")
                    ?.optString("friendly_name").orEmpty()
                val haystack = (entityId + " " + friendly).lowercase()
                if (keywords.any { it.isNotBlank() && haystack.contains(it.lowercase()) }) {
                    return entityId
                }
            }
            firstOfDomain
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeBase(raw: String): String? {
        var url = raw.trim().trimEnd('/')
        if (url.isBlank()) return null
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "http://$url"
        }
        return url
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
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            if (jsonBody != null) doOutput = true
        }
        try {
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return code to body
        } finally {
            conn.disconnect()
        }
    }
}
