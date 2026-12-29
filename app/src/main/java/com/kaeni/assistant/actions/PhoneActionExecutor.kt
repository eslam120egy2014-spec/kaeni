package com.kaeni.assistant.actions

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import com.kaeni.assistant.ai.FocusManager
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.KaeniStateHolder
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.home.HomeAssistantClient
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.util.ArabicText
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Structured phone action requested by Kaeni AI alongside its spoken Arabic reply.
 */
data class PhoneAction(
    val type: String,
    val json: JSONObject
)

data class ParsedAiTags(
    val cleanText: String,
    val action: PhoneAction?,
    val mood: RobotMood?
)

sealed class ActionResult {
    data class Executed(val description: String) : ActionResult()
    data class Failed(val reason: String) : ActionResult()
}

/**
 * Executes safe Level-1 Android actions via official Intents & APIs (no Accessibility service required):
 * - Open any installed app (Arabic & English fuzzy matching + Egypt popular app aliases)
 * - Open Google Maps to a specific address / start navigation
 * - Open Uber (with optional dropoff destination deep link)
 * - Set alarms and countdown timers
 * - Search YouTube or Google
 * - Open Dialer or WhatsApp chat (by number or spoken contact name)
 * - Hardware controls: flashlight torch & media/alarm volume
 * - Kaeni smart actions: remember facts, internal reminders, quick shopping notes, focus sessions
 */
object PhoneActionExecutor {

    /**
     * Extracts optional [[ACTION:{...}]] and [[MOOD:...]] tags from an AI reply
     * using safe string scanning (no catastrophic regex backtracking).
     */
    fun parseTags(rawReply: String): ParsedAiTags {
        var text = rawReply
        var mood: RobotMood? = null

        // Extract [[MOOD:...]]
        val moodStart = "[[MOOD:"
        val mIdx = text.indexOf(moodStart, ignoreCase = true)
        if (mIdx >= 0) {
            val endIdx = text.indexOf("]]", startIndex = mIdx + moodStart.length)
            if (endIdx >= 0) {
                val rawMood = text.substring(mIdx + moodStart.length, endIdx)
                mood = RobotMood.fromTag(rawMood)
                text = text.substring(0, mIdx) + " " + text.substring(endIdx + 2)
            } else {
                text = text.substring(0, mIdx)
            }
        }

        // Extract [[ACTION:{...}]]
        val startMarker = "[[ACTION:"
        val endMarker = "]]"
        val startIdx = text.indexOf(startMarker)
        var action: PhoneAction? = null
        if (startIdx >= 0) {
            val jsonStart = startIdx + startMarker.length
            val endIdx = text.indexOf(endMarker, startIndex = jsonStart)
            if (endIdx < 0) {
                text = text.substring(0, startIdx)
            } else {
                val jsonStr = text.substring(jsonStart, endIdx).trim()
                text = text.substring(0, startIdx) + " " + text.substring(endIdx + endMarker.length)
                action = try {
                    val obj = JSONObject(jsonStr)
                    val type = obj.optString("type").trim().uppercase(Locale.US)
                    if (type.isNotBlank()) PhoneAction(type, obj) else null
                } catch (_: Exception) {
                    null
                }
            }
        }

        return ParsedAiTags(
            cleanText = text.replace(Regex("\\s+"), " ").trim(),
            action = action,
            mood = mood
        )
    }

    /**
     * Backward-compatible helper returning clean spoken text + optional PhoneAction.
     */
    fun parseFromReply(rawReply: String): Pair<String, PhoneAction?> {
        val parsed = parseTags(rawReply)
        return parsed.cleanText to parsed.action
    }

    fun execute(context: Context, action: PhoneAction): ActionResult {
        return try {
            when (action.type) {
                "OPEN_APP" -> openApp(context, action.json.optString("app"))
                "OPEN_MAP" -> openMap(
                    context,
                    query = action.json.optString("query"),
                    navigate = action.json.optBoolean("navigate", false)
                )
                "OPEN_UBER" -> openUber(context, action.json.optString("destination"))
                "SET_ALARM" -> setAlarm(
                    context,
                    hour = action.json.optInt("hour", -1),
                    minute = action.json.optInt("minute", 0),
                    label = action.json.optString("label")
                )
                "SET_TIMER" -> setTimer(
                    context,
                    seconds = action.json.optInt("seconds", -1),
                    label = action.json.optString("label")
                )
                "YOUTUBE_SEARCH" -> youtubeSearch(context, action.json.optString("query"))
                "WEB_SEARCH" -> webSearch(context, action.json.optString("query"))
                "DIAL_NUMBER" -> dialNumber(context, action.json.optString("phone"))
                "OPEN_WHATSAPP" -> openWhatsApp(
                    context,
                    phone = action.json.optString("phone"),
                    text = action.json.optString("text")
                )
                "WHATSAPP_TO_NAME" -> whatsAppToName(
                    context,
                    name = action.json.optString("name"),
                    text = action.json.optString("text")
                )
                "VACUUM" -> vacuum(context, action.json.optString("command"))
                "HOME_ASSISTANT" -> homeAssistantDevice(
                    target = action.json.optString("target"),
                    turnOn = action.json.optBoolean("on", true)
                )
                "FLASHLIGHT" -> toggleFlashlight(context, action.json.optBoolean("on", true))
                "VOLUME" -> adjustVolume(context, action.json.optString("action"))
                "REMEMBER" -> {
                    val fact = action.json.optString("text").trim()
                    if (fact.isNotBlank() && MemoryStore.remember(fact)) {
                        ActionResult.Executed("اتحفظت في الذاكرة")
                    } else {
                        ActionResult.Executed("موجودة في الذاكرة أصلاً")
                    }
                }
                "ADD_NOTE" -> {
                    val raw = action.json.optString("text").ifBlank { action.json.optString("items") }
                    val items = QuickNotesStore.splitSpokenList(raw)
                    val added = QuickNotesStore.addItems(items)
                    if (added.isNotEmpty()) {
                        ActionResult.Executed("اتضافت للقائمة: ${added.joinToString("، ")}")
                    } else {
                        ActionResult.Executed("موجودة في القائمة أصلاً")
                    }
                }
                "ADD_REMINDER" -> addAiReminder(action.json)
                "START_FOCUS" -> {
                    val mins = action.json.optInt("minutes", 25).coerceIn(1, 180)
                    val isBreak = action.json.optBoolean("isBreak", false)
                    FocusManager.start(minutes = mins, isBreak = isBreak)
                    ActionResult.Executed(if (isBreak) "بدأت راحة $mins دقيقة" else "بدأت جلسة تركيز $mins دقيقة")
                }
                "STOP_FOCUS" -> {
                    FocusManager.stop()
                    ActionResult.Executed("اتوقفت جلسة التركيز")
                }
                else -> ActionResult.Failed("الأمر ده غير مدعوم حالياً.")
            }
        } catch (e: Exception) {
            ActionResult.Failed("معرفتش أنفذ الأمر: ${e.localizedMessage ?: "خطأ"}")
        }
    }

    private fun toggleFlashlight(context: Context, on: Boolean): ActionResult {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ActionResult.Failed("الموبايل ده مفيهوش فلاش.")
            cm.setTorchMode(cameraId, on)
            ActionResult.Executed(if (on) "الكشاف اشتغل" else "الكشاف اتطفى")
        } catch (_: Exception) {
            ActionResult.Failed("معرفتش أتحكم في الكشاف دلوقتي.")
        }
    }

    private fun adjustVolume(context: Context, mode: String): ActionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return when (mode.lowercase(Locale.US)) {
            "up", "higher", "louder" -> {
                repeat(2) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                }
                ActionResult.Executed("عليت الصوت")
            }
            "down", "lower", "quieter" -> {
                repeat(2) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                }
                ActionResult.Executed("وطيت الصوت")
            }
            "mute", "silent" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                ActionResult.Executed("كتمت الصوت")
            }
            "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                ActionResult.Executed("رجعت الصوت")
            }
            else -> ActionResult.Failed("أمر صوت مش مفهوم.")
        }
    }

    private fun addAiReminder(json: JSONObject): ActionResult {
        val text = json.optString("text").trim()
        if (text.isBlank()) return ActionResult.Failed("نص التذكير فاضي.")
        val triggerAt = when {
            json.has("delayMinutes") && json.optInt("delayMinutes", 0) > 0 ->
                System.currentTimeMillis() + json.optInt("delayMinutes") * 60_000L
            json.has("hour") -> {
                val cal = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_YEAR, json.optInt("dayOffset", 0).coerceIn(0, 365))
                    set(Calendar.HOUR_OF_DAY, json.optInt("hour").coerceIn(0, 23))
                    set(Calendar.MINUTE, json.optInt("minute", 0).coerceIn(0, 59))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
                cal.timeInMillis
            }
            else -> return ActionResult.Failed("وقت التذكير مش واضح.")
        }
        val saved = ReminderStore.add(text, triggerAt)
        return if (saved != null) {
            ActionResult.Executed("اتحفظ تذكير: $text")
        } else {
            ActionResult.Failed("معرفتش أحفظ التذكير.")
        }
    }

    private fun openMap(context: Context, query: String, navigate: Boolean): ActionResult {
        val q = query.trim()
        val pm = context.packageManager
        if (q.isEmpty()) {
            return openApp(context, "maps")
        }
        val encoded = Uri.encode(q)
        val candidates = buildList {
            if (navigate) {
                add(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded")).setPackage("com.google.android.apps.maps"))
            }
            add(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).setPackage("com.google.android.apps.maps"))
            add(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")))
            add(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=$encoded")))
        }
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(pm) != null) {
                context.startActivity(intent)
                return ActionResult.Executed("فتح الخريطة على $q")
            }
        }
        return ActionResult.Failed("مفيش تطبيق خرايط متاح.")
    }

    private fun openUber(context: Context, destination: String): ActionResult {
        val dest = destination.trim()
        val pm = context.packageManager
        if (dest.isNotEmpty()) {
            val encoded = Uri.encode(dest)
            val deepUri = Uri.parse(
                "uber://?action=setPickup&pickup=my_location&dropoff[formatted_address]=$encoded"
            )
            val uberDeep = Intent(Intent.ACTION_VIEW, deepUri).apply {
                setPackage("com.ubercab")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (uberDeep.resolveActivity(pm) != null) {
                context.startActivity(uberDeep)
                return ActionResult.Executed("فتح أوبر على $dest")
            }
        }
        // Fallback: open installed Uber app directly
        val launch = pm.getLaunchIntentForPackage("com.ubercab")
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            return ActionResult.Executed("فتح أوبر")
        }
        // Fallback: Uber mobile web
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://m.uber.com/")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (web.resolveActivity(pm) != null) {
            context.startActivity(web)
            return ActionResult.Executed("فتح أوبر (الويب)")
        }
        return ActionResult.Failed("تطبيق أوبر مش مثبّت على الموبايل.")
    }

    private fun setAlarm(context: Context, hour: Int, minute: Int, label: String): ActionResult {
        if (hour !in 0..23 || minute !in 0..59) {
            return ActionResult.Failed("وقت المنبّه مش واضح.")
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
            ActionResult.Executed("ضبط المنبّه الساعة $hour:${minute.toString().padStart(2, '0')}")
        } else {
            ActionResult.Failed("مفيش تطبيق ساعة يدعم المنبّه.")
        }
    }

    private fun setTimer(context: Context, seconds: Int, label: String): ActionResult {
        if (seconds <= 0) {
            return ActionResult.Failed("مدة التايمر مش واضحة.")
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
            ActionResult.Executed("ضبط تايمر")
        } else {
            ActionResult.Failed("مفيش تطبيق ساعة يدعم التايمر.")
        }
    }

    private fun youtubeSearch(context: Context, query: String): ActionResult {
        val q = query.trim()
        if (q.isEmpty()) return openApp(context, "youtube")
        val pm = context.packageManager
        val appSearch = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", q)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (appSearch.resolveActivity(pm) != null) {
            context.startActivity(appSearch)
            return ActionResult.Executed("بحث في يوتيوب عن $q")
        }
        val web = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (web.resolveActivity(pm) != null) {
            context.startActivity(web)
            return ActionResult.Executed("بحث في يوتيوب عن $q")
        }
        return ActionResult.Failed("معرفتش أفتح يوتيوب.")
    }

    private fun webSearch(context: Context, query: String): ActionResult {
        val q = query.trim()
        if (q.isEmpty()) return ActionResult.Failed("كلمة البحث فاضية.")
        val web = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.google.com/search?q=${Uri.encode(q)}")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return if (web.resolveActivity(context.packageManager) != null) {
            context.startActivity(web)
            ActionResult.Executed("بحث في جوجل عن $q")
        } else {
            ActionResult.Failed("مفيش متصفح متاح.")
        }
    }

    private fun dialNumber(context: Context, phone: String): ActionResult {
        val digits = phone.replace(Regex("[^+0-9]"), "")
        if (digits.isBlank()) return ActionResult.Failed("رقم التليفون مش واضح.")
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
            ActionResult.Executed("فتح الاتصال بالرقم $digits")
        } else {
            ActionResult.Failed("مفيش تطبيق اتصال متاح.")
        }
    }

    private fun openWhatsApp(context: Context, phone: String, text: String): ActionResult {
        val digits = phone.replace(Regex("[^0-9]"), "")
        val normalizedPhone = when {
            digits.startsWith("01") && digits.length == 11 -> "2$digits" // Egypt local mobile -> +20
            else -> digits
        }
        if (normalizedPhone.isBlank()) return openApp(context, "whatsapp")
        val url = buildString {
            append("https://wa.me/$normalizedPhone")
            if (text.isNotBlank()) append("?text=${Uri.encode(text.trim())}")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        if (intent.resolveActivity(pm) != null) {
            context.startActivity(intent)
            return ActionResult.Executed("فتح محادثة واتساب")
        }
        val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (fallback.resolveActivity(pm) != null) {
            context.startActivity(fallback)
            return ActionResult.Executed("فتح واتساب")
        }
        return ActionResult.Failed("واتساب مش مثبّت.")
    }

    /**
     * «ابعت واتساب لفلان وقوله كذا»: resolve the spoken name in the
     * phone contacts, then open that WhatsApp chat with the text
     * ready. The user presses send himself — Android offers no
     * silent-send path without an accessibility service.
     */
    private fun whatsAppToName(context: Context, name: String, text: String): ActionResult {
        val spokenName = name.trim()
        if (spokenName.isBlank()) return ActionResult.Failed("اسم مين يا صاحبي؟")
        if (!ContactsHelper.hasPermission(context)) {
            return ActionResult.Failed(
                "محتاج إذن جهات الاتصال عشان أوصل لرقم $spokenName. فعّله من إعدادات كائني، قسم واتساب."
            )
        }
        val match = ContactsHelper.findByName(context, spokenName)
            ?: return ActionResult.Failed("ملقتش اسم «$spokenName» في جهات اتصالك يا صاحبي.")
        val result = openWhatsApp(context, match.phone, text)
        return if (result is ActionResult.Executed) {
            ActionResult.Executed("فتح واتساب على ${match.displayName}، دوس إرسال بنفسك")
        } else {
            result
        }
    }

    /**
     * Roborock vacuum. With Home Assistant connected this really
     * starts/stops/docks it by voice (background thread, result
     * shown on the face). Without it — the user's situation today,
     * he only has the Roborock app — it opens the Roborock app for
     * one tap. No fake direct connection is claimed.
     */
    private fun vacuum(context: Context, command: String): ActionResult {
        if (AssistantPrefs.homeAssistantConfigured) {
            Thread {
                val message = when (val res = HomeAssistantClient.vacuum(command)) {
                    is HomeAssistantClient.Result.Ok -> res.message
                    is HomeAssistantClient.Result.Failed -> res.message
                }
                KaeniStateHolder.update {
                    it.copy(lastReplyText = message, statusLabel = message)
                }
            }.start()
            return ActionResult.Executed("بيكلم Home Assistant عشان المكنسة")
        }
        val pm = context.packageManager
        for (pkg in listOf("com.roborock.smart", "com.xiaomi.smarthome")) {
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return ActionResult.Executed("فتح تطبيق المكنسة")
            }
        }
        return ActionResult.Failed("تطبيق Roborock مش مثبّت على الموبايل.")
    }

    /** Lights/AC/etc. via Home Assistant; honest failure without it. */
    private fun homeAssistantDevice(target: String, turnOn: Boolean): ActionResult {
        if (!AssistantPrefs.homeAssistantConfigured) {
            return ActionResult.Failed(
                "Home Assistant مش متوصل، فمش هقدر أتحكم في $target بصوتي."
            )
        }
        Thread {
            val message = when (val res = HomeAssistantClient.device(target, turnOn)) {
                is HomeAssistantClient.Result.Ok -> res.message
                is HomeAssistantClient.Result.Failed -> res.message
            }
            KaeniStateHolder.update {
                it.copy(lastReplyText = message, statusLabel = message)
            }
        }.start()
        return ActionResult.Executed("بيكلم Home Assistant")
    }

    private fun openApp(context: Context, rawName: String): ActionResult {
        val query = normalize(rawName)
        if (query.isBlank()) return ActionResult.Failed("اسم التطبيق مش واضح.")
        val pm = context.packageManager

        // Special system intents
        when {
            query in setOf("camera", "كاميرا", "الكاميرا", "تصوير") -> {
                val cam = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (cam.resolveActivity(pm) != null) {
                    context.startActivity(cam)
                    return ActionResult.Executed("فتح الكاميرا")
                }
            }
            query in setOf("settings", "اعدادات", "الاعدادات", "الضبط", "ضبط") -> {
                val st = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(st)
                return ActionResult.Executed("فتح الإعدادات")
            }
            query in setOf("alarm", "clock", "منبه", "المنبه", "ساعه", "الساعه") -> {
                val al = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (al.resolveActivity(pm) != null) {
                    context.startActivity(al)
                    return ActionResult.Executed("فتح المنبّه")
                }
            }
            query in setOf("phone", "dialer", "تليفون", "التليفون", "اتصال", "الهاتف") -> {
                val dial = Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                if (dial.resolveActivity(pm) != null) {
                    context.startActivity(dial)
                    return ActionResult.Executed("فتح الهاتف")
                }
            }
            query in setOf("sms", "messages", "رسايل", "الرسايل", "الرسائل") -> {
                val smsPkg = Telephony.Sms.getDefaultSmsPackage(context)
                val smsIntent = smsPkg?.let { pm.getLaunchIntentForPackage(it) }
                if (smsIntent != null) {
                    smsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(smsIntent)
                    return ActionResult.Executed("فتح الرسائل")
                }
            }
        }

        // Known popular packages & Arabic aliases (Egypt-first)
        val matchedPkg = APP_ALIASES.entries.firstOrNull { (alias, _) ->
            val na = normalize(alias)
            query == na || query.contains(na) || na.contains(query)
        }?.value

        if (matchedPkg != null) {
            val launch = pm.getLaunchIntentForPackage(matchedPkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return ActionResult.Executed("فتح $rawName")
            }
        }

        // Fuzzy search across all installed launchable apps
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_DEFAULT_ONLY)
        var bestPkg: String? = null
        var bestLabel: String? = null
        var bestScore = 0

        for (ri in apps) {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            val normLabel = normalize(label)
            val normPkg = pkg.lowercase(Locale.US)
            val score = when {
                normLabel == query -> 100
                normLabel.startsWith(query) -> 80
                normLabel.contains(query) -> 60
                query.length >= 3 && normPkg.contains(query) -> 45
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestPkg = pkg
                bestLabel = label
            }
        }

        if (bestPkg != null) {
            val launch = pm.getLaunchIntentForPackage(bestPkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return ActionResult.Executed("فتح ${bestLabel ?: rawName}")
            }
        }

        return ActionResult.Failed("ملقتش تطبيق باسم «$rawName» على الموبايل.")
    }

    private fun normalize(text: String): String = ArabicText.normalizeName(text)

    private val APP_ALIASES: Map<String, String> = mapOf(
        "اوبر" to "com.ubercab",
        "uber" to "com.ubercab",
        "كريم" to "com.careem.acma",
        "careem" to "com.careem.acma",
        "ان درايف" to "sinet.startup.inDriver",
        "اندرايف" to "sinet.startup.inDriver",
        "indrive" to "sinet.startup.inDriver",
        "طلبات" to "com.talabat",
        "talabat" to "com.talabat",
        "واتساب" to "com.whatsapp",
        "واتس" to "com.whatsapp",
        "whatsapp" to "com.whatsapp",
        "واتساب بيزنس" to "com.whatsapp.w4b",
        "يوتيوب" to "com.google.android.youtube",
        "youtube" to "com.google.android.youtube",
        "خرايط" to "com.google.android.apps.maps",
        "خريطه" to "com.google.android.apps.maps",
        "مابس" to "com.google.android.apps.maps",
        "maps" to "com.google.android.apps.maps",
        "فيسبوك" to "com.facebook.katana",
        "فيس" to "com.facebook.katana",
        "facebook" to "com.facebook.katana",
        "ماسنجر" to "com.facebook.orca",
        "messenger" to "com.facebook.orca",
        "انستجرام" to "com.instagram.android",
        "انستا" to "com.instagram.android",
        "instagram" to "com.instagram.android",
        "تيك توك" to "com.zhiliaoapp.musically",
        "tiktok" to "com.zhiliaoapp.musically",
        "تليجرام" to "org.telegram.messenger",
        "telegram" to "org.telegram.messenger",
        "سبوتيفاي" to "com.spotify.music",
        "spotify" to "com.spotify.music",
        "انغامي" to "com.anghami",
        "anghami" to "com.anghami",
        "كروم" to "com.android.chrome",
        "chrome" to "com.android.chrome",
        "جيميل" to "com.google.android.gm",
        "gmail" to "com.google.android.gm",
        "انستاباي" to "com.egyptianbanks.instapay",
        "instapay" to "com.egyptianbanks.instapay",
        "نون" to "com.noon.buyerapp",
        "noon" to "com.noon.buyerapp",
        "امازون" to "com.amazon.mShop.android.shopping",
        "amazon" to "com.amazon.mShop.android.shopping"
    )
}
