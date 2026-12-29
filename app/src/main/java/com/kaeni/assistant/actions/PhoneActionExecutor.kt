package com.kaeni.assistant.actions

import android.content.ComponentName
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
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.QuickNotesStore
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.data.ActionLog
import com.kaeni.assistant.data.StructuredMemory
import com.kaeni.assistant.ai.BrainCore
import com.kaeni.assistant.service.KaeniAccessibilityService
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
    val json: JSONObject,
    /**
     * Set ONLY by local code after the user explicitly confirmed a
     * dangerous accessibility click in his own words. Brain/action
     * JSON is untrusted and parseTags never sets this, so a model
     * cannot forge confirmation with {"confirmed":true}.
     */
    val userConfirmedDangerousClick: Boolean = false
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
        var action: PhoneAction? = null

        // Extract EVERY [[MOOD:...]] tag (any case): a second tag
        // must never be spoken aloud. First mood wins.
        while (true) {
            val mIdx = text.indexOf("[[MOOD:", ignoreCase = true)
            if (mIdx < 0) break
            val endIdx = text.indexOf("]]", startIndex = mIdx + 7)
            if (endIdx < 0) {
                text = text.substring(0, mIdx)
                break
            }
            if (mood == null) {
                mood = RobotMood.fromTag(text.substring(mIdx + 7, endIdx))
            }
            text = text.substring(0, mIdx) + " " + text.substring(endIdx + 2)
        }

        // Extract EVERY [[ACTION:{...}]] tag (any case). The JSON is
        // scanned with brace/string awareness, so a "]]" inside a
        // JSON string value (e.g. message text) does not truncate
        // it. First valid action wins; malformed tags are stripped,
        // never spoken.
        while (true) {
            val startIdx = text.indexOf("[[ACTION:", ignoreCase = true)
            if (startIdx < 0) break
            val jsonStart = startIdx + "[[ACTION:".length
            val jsonEnd = scanJsonObjectEnd(text, jsonStart)
            if (jsonEnd < 0) {
                val tagEnd = text.indexOf("]]", startIndex = jsonStart)
                text = if (tagEnd < 0) {
                    text.substring(0, startIdx)
                } else {
                    text.substring(0, startIdx) + " " + text.substring(tagEnd + 2)
                }
                continue
            }
            val jsonStr = text.substring(jsonStart, jsonEnd).trim()
            var after = jsonEnd
            if (text.startsWith("]]", after)) after += 2
            text = text.substring(0, startIdx) + " " + text.substring(after)
            if (action == null) {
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

    /** Index just past the closing brace of the JSON object starting
     *  at/after [from], honouring strings and escapes; -1 if none. */
    private fun scanJsonObjectEnd(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != '{') return -1
        var depth = 0
        var inString = false
        var escaped = false
        while (i < text.length) {
            val c = text[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == '{' -> depth++
                !inString && c == '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return -1
    }

    /** Strict integer field: 5.5 or "5" is not silently truncated
     *  to 5 the way JSONObject.optInt would. */
    private fun optIntStrict(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key) as? Number ?: return null
        val d = value.toDouble()
        if (d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    /** Required boolean field; absent means "unclear", never a
     *  guessed default like turn-on. */
    private fun optBooleanStrict(json: JSONObject, key: String): Boolean? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.opt(key) as? Boolean
    }

    /**
     * Backward-compatible helper returning clean spoken text + optional PhoneAction.
     */
    fun parseFromReply(rawReply: String): Pair<String, PhoneAction?> {
        val parsed = parseTags(rawReply)
        return parsed.cleanText to parsed.action
    }

    fun execute(context: Context, action: PhoneAction): ActionResult {
        // Local action log: type only, never screen content or secrets.
        runCatching { ActionLog.init(context); ActionLog.log(action.type) }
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
                    hour = optIntStrict(action.json, "hour") ?: -1,
                    minute = if (action.json.has("minute")) {
                        optIntStrict(action.json, "minute") ?: -1
                    } else {
                        0
                    },
                    label = action.json.optString("label")
                )
                "SET_TIMER" -> setTimer(
                    context,
                    seconds = optIntStrict(action.json, "seconds") ?: -1,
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
                "HOME_ASSISTANT" -> {
                    val on = optBooleanStrict(action.json, "on")
                        ?: return ActionResult.Failed("مش واضح أشغل ولا أطفي الجهاز.")
                    homeAssistantDevice(
                        target = action.json.optString("target"),
                        turnOn = on
                    )
                }
                "FLASHLIGHT" -> {
                    val on = optBooleanStrict(action.json, "on")
                        ?: return ActionResult.Failed("مش واضح أشغل الكشاف ولا أطفيه.")
                    toggleFlashlight(context, on)
                }
                "VOLUME" -> adjustVolume(context, action.json.optString("action"))
                "REMEMBER" -> {
                    val fact = action.json.optString("text").trim()
                    when {
                        fact.isBlank() -> ActionResult.Failed("مفيش حاجة أحفظها.")
                        BrainCore.isSensitiveToRemember(fact) ->
                            ActionResult.Failed("دي معلومة حساسة يا صاحبي، مش هحفظها عندي عشان أمانك.")
                        else -> {
                            StructuredMemory.init(context)
                            StructuredMemory.remember(fact)
                            if (MemoryStore.remember(fact)) {
                                ActionResult.Executed("اتحفظت في الذاكرة")
                            } else {
                                ActionResult.Executed("موجودة في الذاكرة أصلاً")
                            }
                        }
                    }
                }
                "FORGET_STRUCTURED" -> {
                    StructuredMemory.init(context)
                    val q = action.json.optString("text").trim()
                    val n = if (q.isBlank()) 0 else {
                        StructuredMemory.forgetMatching(q) +
                            MemoryStore.forgetMatching(q)
                    }
                    if (n > 0) ActionResult.Executed("نسيت $n حاجة من ذاكرتي")
                    else ActionResult.Failed("ملقتش حاجة مطابقة أنساها يا صاحبي.")
                }
                "CONTROL_BACK", "CONTROL_HOME", "CONTROL_RECENTS",
                "CONTROL_SCROLL_DOWN", "CONTROL_SCROLL_UP",
                "CONTROL_CLICK_TEXT", "CONTROL_TYPE_TEXT" -> {
                    if (!KaeniAccessibilityService.isEnabled()) {
                        ActionResult.Failed("خدمة التحكم الأعمق مش مفعّلة يا صاحبي. فعّلها من إعدادات كائني قسم التحكم الأعمق.")
                    } else {
                        val ok = when (action.type) {
                            "CONTROL_BACK" -> KaeniAccessibilityService.pressBack()
                            "CONTROL_HOME" -> KaeniAccessibilityService.pressHome()
                            "CONTROL_RECENTS" -> KaeniAccessibilityService.pressRecents()
                            "CONTROL_SCROLL_DOWN" -> KaeniAccessibilityService.scrollForward()
                            "CONTROL_SCROLL_UP" -> KaeniAccessibilityService.scrollBackward()
                            "CONTROL_CLICK_TEXT" -> KaeniAccessibilityService.clickByText(
                                action.json.optString("text"),
                                allowDangerous = action.userConfirmedDangerousClick
                            )
                            else -> KaeniAccessibilityService.typeIntoFocused(
                                action.json.optString("text")
                            )
                        }
                        if (ok) ActionResult.Executed("اتنفذ التحكم: ${action.type}")
                        else ActionResult.Failed("معرفتش أنفذها على الشاشة دي يا صاحبي، يمكن العنصر مش ظاهر أو الشاشة حساسة.")
                    }
                }
                "SET_USER_NAME" -> {
                    val name = action.json.optString("name").trim()
                    if (name.isBlank()) {
                        ActionResult.Failed("الاسم فاضي.")
                    } else {
                        MemoryStore.setUserName(name)
                        ActionResult.Executed("اتحفظ الاسم: $name")
                    }
                }
                "CLEAR_MEMORY" -> {
                    StructuredMemory.init(context)
                    MemoryStore.clearAll()
                    StructuredMemory.clearAll()
                    ActionResult.Executed("اتمسحت الذاكرة")
                }
                "CLEAR_NOTES" -> {
                    QuickNotesStore.clearAll()
                    ActionResult.Executed("اتمسحت قائمة الطلبات")
                }
                "REMOVE_NOTE" -> {
                    val target = action.json.optString("text").trim()
                    val removed = if (target.isBlank()) {
                        null
                    } else {
                        QuickNotesStore.removeByText(target)
                    }
                    if (removed != null) {
                        ActionResult.Executed("اتشالت من القائمة: $removed")
                    } else {
                        ActionResult.Failed("ملقتش «$target» في القائمة.")
                    }
                }
                "CLEAR_REMINDERS" -> {
                    ReminderStore.clearAll()
                    ActionResult.Executed("اتمسحت التذكيرات")
                }
                "CLEAR_NOTIFICATIONS" -> {
                    NotificationInbox.clear()
                    ActionResult.Executed("اتمسحت الإشعارات المحفوظة")
                }
                "ADD_NOTE" -> {
                    val raw = action.json.optString("text").ifBlank { action.json.optString("items") }
                    val items = QuickNotesStore.splitSpokenList(raw)
                    if (items.isEmpty()) {
                        ActionResult.Failed("مفيش حاجة أضيفها للقائمة.")
                    } else {
                        val added = QuickNotesStore.addItems(items)
                        if (added.isNotEmpty()) {
                            ActionResult.Executed("اتضافت للقائمة: ${added.joinToString("، ")}")
                        } else {
                            ActionResult.Executed("موجودة في القائمة أصلاً")
                        }
                    }
                }
                "ADD_REMINDER" -> addAiReminder(action.json)
                "START_FOCUS" -> {
                    val mins = if (action.json.has("minutes")) {
                        optIntStrict(action.json, "minutes")
                            ?.takeIf { it in 1..180 }
                            ?: return ActionResult.Failed("مدة التركيز مش واضحة.")
                    } else {
                        25
                    }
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
            val withFlash = cm.cameraIdList.filter { id ->
                runCatching {
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }.getOrDefault(false)
            }
            val cameraId = withFlash.firstOrNull { id ->
                runCatching {
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                }.getOrDefault(false)
            } ?: withFlash.firstOrNull()
                ?: return ActionResult.Failed("الموبايل ده مفيهوش فلاش.")
            cm.setTorchMode(cameraId, on)
            ActionResult.Executed(if (on) "الكشاف اشتغل" else "الكشاف اتطفى")
        } catch (_: Exception) {
            ActionResult.Failed("معرفتش أتحكم في الكشاف دلوقتي.")
        }
    }

    private fun adjustVolume(context: Context, mode: String): ActionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val current = am.getStreamVolume(stream)
        val max = am.getStreamMaxVolume(stream)
        val min = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            am.getStreamMinVolume(stream)
        } else {
            0
        }
        return when (mode.lowercase(Locale.US)) {
            "up", "higher", "louder" -> {
                if (current >= max) {
                    ActionResult.Failed("الصوت على آخره أصلاً يا صاحبي.")
                } else {
                    repeat(2) {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    }
                    ActionResult.Executed("عليت الصوت")
                }
            }
            "down", "lower", "quieter" -> {
                if (current <= min) {
                    ActionResult.Failed("الصوت على أوطى حاجة أصلاً يا صاحبي.")
                } else {
                    repeat(2) {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    }
                    ActionResult.Executed("وطيت الصوت")
                }
            }
            "mute", "silent" -> {
                if (am.isStreamMute(stream)) {
                    ActionResult.Failed("الصوت مكتوم أصلاً يا صاحبي.")
                } else {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    ActionResult.Executed("كتمت الصوت")
                }
            }
            "unmute" -> {
                if (!am.isStreamMute(stream)) {
                    ActionResult.Failed("الصوت مش مكتوم أصلاً يا صاحبي.")
                } else {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    ActionResult.Executed("رجعت الصوت")
                }
            }
            else -> ActionResult.Failed("أمر صوت مش مفهوم.")
        }
    }

    private fun addAiReminder(json: JSONObject): ActionResult {
        val text = json.optString("text").trim()
        if (text.isBlank()) return ActionResult.Failed("نص التذكير فاضي.")
        val now = System.currentTimeMillis()
        val triggerAt: Long = when {
            json.has("triggerAtMs") -> {
                val at = (json.opt("triggerAtMs") as? Number)?.toLong()
                    ?: return ActionResult.Failed("وقت التذكير مش واضح.")
                if (at <= now || at > now + 366L * 86_400_000L) {
                    return ActionResult.Failed("وقت التذكير مش في المستقبل.")
                }
                at
            }
            json.has("delayMinutes") -> {
                val delay = optIntStrict(json, "delayMinutes")
                    ?: return ActionResult.Failed("وقت التذكير مش واضح.")
                if (delay <= 0 || delay > 366 * 24 * 60) {
                    return ActionResult.Failed("مدة التذكير مش واضحة.")
                }
                now + delay * 60_000L
            }
            json.has("hour") -> {
                val hour = optIntStrict(json, "hour")
                    ?.takeIf { it in 0..23 }
                    ?: return ActionResult.Failed("ساعة التذكير مش واضحة.")
                val minute = if (json.has("minute")) {
                    optIntStrict(json, "minute")?.takeIf { it in 0..59 }
                        ?: return ActionResult.Failed("دقايق التذكير مش واضحة.")
                } else {
                    0
                }
                val dayOffset = if (json.has("dayOffset")) {
                    optIntStrict(json, "dayOffset")?.takeIf { it in 0..365 }
                        ?: return ActionResult.Failed("يوم التذكير مش واضح.")
                } else {
                    0
                }
                val cal = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_YEAR, dayOffset)
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= now) {
                    // An explicitly named day is never silently
                    // shifted; only a bare clock time rolls to tomorrow.
                    if (json.has("dayOffset")) {
                        return ActionResult.Failed("الوقت ده عدى خلاص يا صاحبي.")
                    }
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
                cal.timeInMillis
            }
            else -> return ActionResult.Failed("وقت التذكير مش واضح.")
        }
        val saved = ReminderStore.add(text, triggerAt)
            ?: return ActionResult.Failed("معرفتش أحفظ التذكير.")
        // Optional paired memory fact (appointment commands), saved
        // only after the reminder itself succeeded.
        json.optString("rememberText").trim().takeIf { it.isNotBlank() }
            ?.let { MemoryStore.remember(it) }
        return ActionResult.Executed("اتحفظ تذكير: ${saved.text}")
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
            // SKIP_UI is off: the clock app shows its confirmation
            // screen, so claim only that it was opened.
            ActionResult.Executed("فتحت شاشة ضبط المنبّه الساعة $hour:${minute.toString().padStart(2, '0')}، أكد من هناك")
        } else {
            ActionResult.Failed("مفيش تطبيق ساعة يدعم المنبّه.")
        }
    }

    private fun setTimer(context: Context, seconds: Int, label: String): ActionResult {
        if (seconds <= 0 || seconds > 7 * 24 * 3600) {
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
            ActionResult.Executed("فتحت شاشة ضبط التايمر، أكد من هناك")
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
        val cleaned = ArabicText.toWesternDigits(phone).trim()
        val digits = (if (cleaned.startsWith("+")) "+" else "") +
            cleaned.replace(Regex("[^0-9]"), "")
        val digitCount = digits.count { it.isDigit() }
        if (digitCount !in 7..15) {
            return ActionResult.Failed("رقم التليفون مش واضح.")
        }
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
        val digits = ArabicText.toWesternDigits(phone).replace(Regex("[^0-9]"), "")
        if (digits.isBlank()) {
            // Opening WhatsApp itself is fine; silently dropping a
            // prepared message because the number was missing is not.
            return if (text.isBlank()) {
                openApp(context, "whatsapp")
            } else {
                ActionResult.Failed("رقم واتساب مش واضح، فمبعتش حاجة.")
            }
        }
        val normalizedPhone = when {
            digits.startsWith("0020") && digits.length == 14 -> digits.drop(2)
            digits.startsWith("20") && digits.length == 12 -> digits
            digits.startsWith("01") && digits.length == 11 -> "2$digits" // Egypt local mobile -> +20
            digits.startsWith("0") -> return ActionResult.Failed(
                "الرقم ده شكله أرضي أو ناقص، واتساب محتاج رقم موبايل بكود الدولة."
            )
            digits.length in 10..15 -> digits
            else -> return ActionResult.Failed("رقم واتساب مش واضح.")
        }
        val url = buildString {
            append("https://wa.me/$normalizedPhone")
            if (text.isNotBlank()) append("?text=${Uri.encode(text.trim())}")
        }
        val pm = context.packageManager
        // Regular WhatsApp first, then WhatsApp Business: a phone
        // with only Business installed must still open the chat.
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(pm) != null) {
                context.startActivity(intent)
                return ActionResult.Executed("فتح محادثة واتساب، راجع ودوس إرسال بنفسك")
            }
        }
        // No package-pinned handler: let Android offer a handler,
        // but say plainly that WhatsApp itself was not found.
        val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (fallback.resolveActivity(pm) != null) {
            context.startActivity(fallback)
            return ActionResult.Executed("فتح رابط واتساب في المتصفح لأن التطبيق مش ظاهر")
        }
        return ActionResult.Failed("واتساب مش مثبّت.")
    }

    /**
     * «ابعت واتساب لفلان وقوله كذا»: resolve the spoken name in the
     * phone contacts, then open that WhatsApp chat with the text
     * ready. Ambiguous names fail with the candidates named — the
     * first contact in the list is never messaged on a tie.
     */
    private fun whatsAppToName(context: Context, name: String, text: String): ActionResult {
        val spokenName = name.trim()
        if (spokenName.isBlank()) return ActionResult.Failed("اسم مين يا صاحبي؟")
        return when (val lookup = ContactsHelper.findByNameDetailed(context, spokenName)) {
            is ContactsHelper.Lookup.Found -> {
                val result = openWhatsApp(context, lookup.match.phone, text)
                if (result is ActionResult.Executed) {
                    ActionResult.Executed(
                        "فتح واتساب على ${lookup.match.displayName}، راجع الاسم ودوس إرسال بنفسك"
                    )
                } else {
                    result
                }
            }
            is ContactsHelper.Lookup.Ambiguous -> ActionResult.Failed(
                "في أكتر من «$spokenName» في جهات اتصالك: " +
                    lookup.names.joinToString("، ") +
                    ". قولي الاسم كامل عشان مبعتش لحد غلط."
            )
            ContactsHelper.Lookup.NotFound ->
                ActionResult.Failed("ملقتش اسم «$spokenName» في جهات اتصالك يا صاحبي.")
            ContactsHelper.Lookup.NoPermission -> ActionResult.Failed(
                "محتاج إذن جهات الاتصال عشان أوصل لرقم $spokenName. فعّله من إعدادات كائني، قسم واتساب."
            )
            ContactsHelper.Lookup.Error ->
                ActionResult.Failed("معرفتش أقرا جهات الاتصال دلوقتي يا صاحبي.")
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
        if (command !in setOf("start", "stop", "dock")) {
            return ActionResult.Failed("أمر مكنسة مش معروف.")
        }
        if (AssistantPrefs.homeAssistantConfigured) {
            Thread {
                val (message, failed) = when (val res = HomeAssistantClient.vacuum(command)) {
                    is HomeAssistantClient.Result.Ok -> res.message to false
                    is HomeAssistantClient.Result.Failed -> res.message to true
                }
                KaeniStateHolder.update {
                    it.copy(
                        lastReplyText = message,
                        statusLabel = message,
                        errorMessage = if (failed) message else it.errorMessage
                    )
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
        if (target.isBlank()) return ActionResult.Failed("جهاز إيه يا صاحبي؟")
        if (!AssistantPrefs.homeAssistantConfigured) {
            return ActionResult.Failed(
                "Home Assistant مش متوصل، فمش هقدر أتحكم في $target بصوتي."
            )
        }
        Thread {
            val (message, failed) = when (val res = HomeAssistantClient.device(target, turnOn)) {
                is HomeAssistantClient.Result.Ok -> res.message to false
                is HomeAssistantClient.Result.Failed -> res.message to true
            }
            KaeniStateHolder.update {
                it.copy(
                    lastReplyText = message,
                    statusLabel = message,
                    errorMessage = if (failed) message else it.errorMessage
                )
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

        // Production nickname resolution is the same tested table
        // used by acceptance goldens. It handles «الديدي»,
        // «شغلي الديدي», diacritics and English names; a dotted
        // result is a package, otherwise it is a launcher label
        // search term (camera/gallery/settings/clock/roborock...).
        val nicknameQuery = AppNicknames.nicknameToPackageQuery(rawName)
        val nicknamePackage = nicknameQuery?.takeIf { '.' in it }
        val labelQuery = nicknameQuery?.takeIf { '.' !in it }
            ?.let { normalize(it) } ?: query

        // Known popular packages & Arabic aliases (Egypt-first).
        // Longest whole-phrase alias wins, so «واتساب بيزنس» opens
        // Business, not whichever of «واتساب»/«واتساب بيزنس» the map
        // happens to iterate first; a tie between different packages
        // is an explicit ambiguity, never a coin flip.
        val aliasMatches = APP_ALIASES.entries.mapNotNull { (alias, pkg) ->
            val na = normalize(alias)
            val score = when {
                query == na -> 100 + na.length
                ArabicText.hasPhrase(query, na) -> 80 + na.length
                ArabicText.hasPhrase(na, query) -> 60 + query.length
                else -> 0
            }
            if (score > 0) pkg to score else null
        }.toMutableList()
        if (nicknamePackage != null) {
            aliasMatches += nicknamePackage to 1_000
        }
        if (aliasMatches.isNotEmpty()) {
            val bestScore = aliasMatches.maxOf { it.second }
            val bestPkgs = aliasMatches.filter { it.second == bestScore }
                .map { it.first }.distinct()
            if (bestPkgs.size > 1) {
                return ActionResult.Failed("في أكتر من تطبيق ينفع «$rawName»، قولي اسمه بالظبط.")
            }
            if (launchPackage(context, bestPkgs.first())) {
                return ActionResult.Executed("فتح $rawName")
            }
            // Launch intent null can mean package-visibility limits,
            // not absence (DiDi was installed yet reported missing):
            // fall through to launcher-component/label search, and
            // never claim the app is not installed from this alone.
        }

        // Fuzzy search across all installed launchable apps:
        // whole-word / prefix evidence only, unique winner required.
        // Keep the ResolveInfo component: if getLaunchIntentForPackage
        // is the failing step, launch that exact launcher activity.
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(mainIntent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (_: Exception) {
            emptyList()
        }
        data class ScoredApp(
            val pkg: String,
            val label: String,
            val score: Int,
            val component: ComponentName
        )
        val scored = mutableListOf<ScoredApp>()
        for (ri in apps) {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            val normLabel = normalize(label)
            val labelWords = normLabel.split(" ").filter { it.isNotBlank() }
            val queryWords = labelQuery.split(" ").filter { it.isNotBlank() }
            val score = when {
                nicknamePackage != null && pkg == nicknamePackage -> 1_000
                normLabel == labelQuery -> 100
                labelWords.size > queryWords.size &&
                    labelWords.subList(0, queryWords.size) == queryWords -> 85
                queryWords.isNotEmpty() && queryWords.all { it in labelWords } -> 70
                labelQuery.length >= 4 && labelWords.any { it.startsWith(labelQuery) } -> 55
                labelQuery.length >= 4 && labelQuery.all { it.code < 128 } &&
                    pkg.lowercase(Locale.US).contains(labelQuery) -> 45
                else -> 0
            }
            if (score > 0) {
                scored += ScoredApp(
                    pkg, label, score,
                    ComponentName(pkg, ri.activityInfo.name)
                )
            }
        }
        val bestScore = scored.maxOfOrNull { it.score } ?: 0
        if (bestScore >= 55) {
            val best = scored.filter { it.score == bestScore }
                .distinctBy { it.pkg }
            if (best.size > 1) {
                return ActionResult.Failed(
                    "في أكتر من تطبيق ينفع «$rawName»: " +
                        best.take(3).joinToString("، ") { it.label } +
                        ". قولي اسمه بالظبط."
                )
            }
            val winner = best.first()
            if (launchPackage(context, winner.pkg) ||
                launchComponent(context, winner.component)
            ) {
                return ActionResult.Executed("فتح ${winner.label}")
            }
        }

        return ActionResult.Failed("معرفتش أوصل لتطبيق «$rawName» يا صاحبي، يمكن اسمه مختلف على الموبايل. قولي اسمه زي ما هو مكتوب تحت الأيقونة.")
    }

    /** Launch by package, then by exact launcher component. */
    private fun launchPackage(context: Context, pkg: String): Boolean {
        val pm = context.packageManager
        val launch = try {
            pm.getLaunchIntentForPackage(pkg)
        } catch (_: Exception) {
            null
        }
        if (launch != null) {
            launch.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            try {
                context.startActivity(launch)
                return true
            } catch (_: Exception) {
                // Fall through to the explicit launcher component.
            }
        }
        val mainIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(pkg)
        val entries = try {
            pm.queryIntentActivities(mainIntent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (_: Exception) {
            emptyList()
        }
        return entries.any { ri ->
            launchComponent(
                context,
                ComponentName(pkg, ri.activityInfo.name)
            )
        }
    }

    private fun launchComponent(context: Context, component: ComponentName): Boolean {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(component)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun normalize(text: String): String = ArabicText.normalizeName(text)

    private val APP_ALIASES: Map<String, String> = mapOf(
        "ديدي" to "com.sdu.didi.psnger",
        "didi" to "com.sdu.didi.psnger",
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
        "واتساب اعمال" to "com.whatsapp.w4b",
        "whatsapp business" to "com.whatsapp.w4b",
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
