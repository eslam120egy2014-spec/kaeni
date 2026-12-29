package com.kaeni.assistant.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import com.kaeni.assistant.actions.ContactsHelper
import com.kaeni.assistant.ai.AiClient
import com.kaeni.assistant.ai.MasryBrain
import com.kaeni.assistant.ai.OfflineBrain
import com.kaeni.assistant.data.ModelVault
import com.kaeni.assistant.data.AssistantPrefs
import com.kaeni.assistant.data.HabitStore
import com.kaeni.assistant.data.MemoryStore
import com.kaeni.assistant.data.NotificationInbox
import com.kaeni.assistant.data.ReminderStore
import com.kaeni.assistant.home.HomeAssistantClient
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.KaeniUiState
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.voice.GeminiTts
import com.kaeni.assistant.voice.OfflineEgyptianVoice
import com.kaeni.assistant.service.KaeniAccessibilityService
import com.kaeni.assistant.service.KaeniService
import com.kaeni.assistant.speech.OfflineStt
import com.kaeni.assistant.util.KaeniDiagnostics
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.kaeni.assistant.ui.theme.BorderSubtle
import com.kaeni.assistant.ui.theme.ErrorAmber
import com.kaeni.assistant.ui.theme.SurfaceDark
import com.kaeni.assistant.ui.theme.SurfaceElevated
import com.kaeni.assistant.ui.theme.TextPrimary
import com.kaeni.assistant.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings cards for the assistant extras: on-device memory,
 * WhatsApp by name, reading important notifications, and the
 * Roborock vacuum / smart home. Kept in their own file with their
 * own prefs (AssistantPrefs/MemoryStore) so they never fight the
 * brain/voice settings.
 */
@Composable
fun AssistantSettingsCards(
    accentColor: Color,
    uiState: KaeniUiState,
    settings: KaeniSettings
) {
    NoKeyStatusCard(accentColor, uiState, settings)
    DiagnosticsCard(accentColor, uiState, settings)
    SmartCompanionCard(accentColor, uiState)
    QuickNotesCard(accentColor)
    MorningGreetingCard(accentColor)
    HabitsCard(accentColor)
    OfflineBrainCard(accentColor, uiState)
    MasryBrainCard(accentColor)
    MemoryCard(accentColor)
    WhatsAppCard(accentColor)
    CallPhoneCard(accentColor)
    NotificationsCard(accentColor)
    WeatherPrayerCard(accentColor)
    VisionCard(accentColor)
    OfflineSttCard(accentColor)
    AccessibilityCard(accentColor)
    SmartHomeCard(accentColor)
}

@Composable
private fun NoKeyStatusCard(accentColor: Color, uiState: KaeniUiState, settings: KaeniSettings) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { refresh++ }
    val hasKey = AiClient.hasAnyKey(settings)
    val masry = remember(refresh, uiState.offlineBrainDownloaded) { MasryBrain.isDownloaded(context) }
    val small = remember(refresh, uiState.offlineBrainDownloaded) { OfflineBrain.isDownloaded(context) }
    val hearing = remember(refresh, uiState.isServiceRunning) { OfflineStt.isDownloaded(context) }
    val voice = remember(refresh, uiState.offlineVoiceDownloaded) { OfflineEgyptianVoice.isDownloaded(context) }
    fun line(ok: Boolean, yes: String, no: String) = if (ok) "✓ $yes" else "✗ $no"
    AssistantCard(title = "وضع من غير مفتاح") {
        Text(
            text = if (hasKey) {
                "فيه مفتاح محطوط، فالمخ الأونلاين بيرد الأول دايماً، " +
                    "والمخ اللي على الموبايل احتياطي بس لو النت قطع أو المفتاح خلص حده."
            } else {
                "مفيش أي مفتاح محطوط، وكائني شغال من الموبايل نفسه: الأوامر المحلية " +
                    "دايماً، والكلام العام من المخ المحمّل. مش محتاج تفعّل حاجة بإيدك."
            },
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        Text(
            text = line(masry, "المخ المصري محمّل وبيرد على الكلام من غير مفتاح",
                "المخ المصري مش محمّل") + "\n" +
                line(small, "المخ الصغير محمّل (ملفه محفوظ، بره الطريق الافتراضي " +
                    "طالما فيه مفتاح أو مخ مصري)", "المخ الصغير مش محمّل") + "\n" +
                line(hearing, "السماع الأوفلاين محمّل وبيشتغل من غير نت",
                    "السماع الأوفلاين مش محمّل (السماع على جوجل ومحتاج نت)") + "\n" +
                line(voice, "الصوت المصري محمّل" +
                    if (settings.voiceEngine == VoiceEngine.DEVICE) " بس الصوت الحالي صوت الجهاز"
                    else " وهو الصوت الحالي",
                    "الصوت المصري مش محمّل (صوت الجهاز)"),
            color = TextPrimary, fontSize = 13.sp, lineHeight = 20.sp
        )
        Button(
            onClick = {
                refresh++
                KaeniService.sendAction(context, KaeniService.ACTION_TEST_NO_KEY)
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = accentColor,
                contentColor = SurfaceDark
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "جرّب من غير مفتاح", fontSize = 13.sp)
        }
        Text(
            text = "أوامر بترد دايماً من غير أي تحميل ولا مفتاح: «الساعة كام»، " +
                "«ملخص يومي»، «الجو إيه»، «شغل الكشاف».",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
    }
}

@Composable
private fun DiagnosticsCard(
    accentColor: Color,
    uiState: KaeniUiState,
    settings: KaeniSettings
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var result by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    AssistantCard(title = "افحص كائني") {
        Text(
            text = "فحص سريع على الموبايل نفسه: الميكروفون والخدمة والنماذج والصوت. " +
                "وسجل أخطاء محلي يقول آخر حاجة حصلت، من غير ما أي بيانات تطلع بره.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        Button(
            onClick = {
                KaeniDiagnostics.init(context)
                val mic = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                fun line(ok: Boolean, yes: String, no: String) =
                    if (ok) "✓ $yes" else "✗ $no"
                result = listOf(
                    line(mic, "إذن الميكروفون موجود", "إذن الميكروفون مش موجود"),
                    line(uiState.isServiceRunning, "الخدمة شغالة", "الخدمة مش شغالة دلوقتي"),
                    line(settings.serviceEnabledByUser, "كائني مفعّل بقرارك", "كائني موقوف بقرارك من الإعدادات"),
                    line(MasryBrain.isDownloaded(context), "المخ المصري محمّل", "المخ المصري مش محمّل"),
                    line(OfflineBrain.isDownloaded(context), "المخ الصغير محمّل", "المخ الصغير مش محمّل"),
                    line(OfflineStt.isDownloaded(context), "السماع الأوفلاين محمّل", "السماع الأوفلاين مش محمّل"),
                    line(OfflineEgyptianVoice.isDownloaded(context), "الصوت المصري محمّل", "الصوت المصري مش محمّل"),
                    "الصوت الحالي: " + uiState.activeVoiceEngineLabel,
                    "آخر رد جاي منين: " +
                        uiState.lastReplySourceLabel.ifBlank { "لسه مفيش رد في الجلسة دي" },
                    GeminiTts.statusLabel(),
                    line(
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.CALL_PHONE
                        ) == PackageManager.PERMISSION_GRANTED,
                        "إذن الاتصال المباشر مفعّل",
                        "إذن الاتصال المباشر مش مفعّل (هيفتح شاشة الاتصال بس)"
                    ),
                    line(
                        settings.phoneActionsEnabled,
                        "التحكم في الموبايل مفعّل",
                        "التحكم في الموبايل مقفول من الإعدادات"
                    ),
                    "الصحيان بالاسم: " + if (settings.wakeWordEnabled) "مفعّل" else "مقفول",
                    "عينات صوتك المسجلة: ${uiState.wakeTemplateCount}"
                ).joinToString("\n")
                KaeniDiagnostics.log("diagnostics_run")
                KaeniService.sendAction(context, KaeniService.ACTION_TEST_NO_KEY)
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = accentColor, contentColor = SurfaceDark
            ),
            modifier = Modifier.fillMaxWidth()
        ) { Text(text = "افحص كائني وجرّب صوته", fontSize = 13.sp) }
        if (result.isNotBlank()) {
            Text(text = result, color = TextPrimary, fontSize = 13.sp, lineHeight = 20.sp)
        }
        OutlinedButton(
            onClick = {
                KaeniDiagnostics.init(context)
                clipboard.setText(AnnotatedString(KaeniDiagnostics.readTail()))
                copied = true
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (copied) "اتنسخ سجل الأخطاء ✓" else "انسخ آخر أخطاء",
                color = accentColor, fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun MemoryCard(accentColor: Color) {
    var facts by remember { mutableStateOf(MemoryStore.facts()) }
    var userName by remember { mutableStateOf(MemoryStore.userName()) }
    var cleared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        facts = MemoryStore.facts()
        userName = MemoryStore.userName()
    }

    AssistantCard(title = "ذاكرة كائني") {
        Text(
            text = "قوله «افتكر إن...» أو «عندي معاد...» أو «اسمي كذا» فيحفظها هنا على الموبايل بس. " +
                "واسأله «انت فاكر إيه عني» فيقولك. ملخص صغير منها بيروح مع سؤالك للمخ عشان الرد يبقى شخصي، " +
                "والقايمة الكاملة مبتطلعش من الموبايل.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        if (userName.isNotBlank()) {
            Text(text = "اسمك المحفوظ: $userName", color = TextPrimary, fontSize = 13.sp)
        }
        if (facts.isEmpty()) {
            Text(text = "لسه مفيش حاجة محفوظة.", color = TextSecondary, fontSize = 13.sp)
        } else {
            facts.forEachIndexed { index, fact ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "• ${fact.text}",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        MemoryStore.forgetAt(index)
                        facts = MemoryStore.facts()
                    }) {
                        Text(text = "امسح", color = ErrorAmber, fontSize = 12.sp)
                    }
                }
            }
        }
        OutlinedButton(
            onClick = {
                MemoryStore.clearAll()
                com.kaeni.assistant.data.StructuredMemory.clearAll()
                facts = emptyList()
                userName = ""
                cleared = true
            },
            modifier = Modifier.fillMaxWidth(),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, accentColor.copy(alpha = 0.5f)
            )
        ) {
            Icon(
                Icons.Rounded.DeleteSweep,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = accentColor
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (cleared) "اتمسحت الذاكرة ✓" else "امسح ذاكرة كائني كلها",
                color = accentColor,
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun WhatsAppCard(accentColor: Color) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(ContactsHelper.hasPermission(context)) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> granted = result }
    LaunchedEffect(Unit) { granted = ContactsHelper.hasPermission(context) }

    AssistantCard(title = "واتساب بالاسم") {
        Text(
            text = "قوله «ابعت واتساب لفلان وقوله كذا» فيفتح المحادثة والنص جاهز، " +
                "وإنت تدوس إرسال بنفسك. أندرويد مبيسمحش بالإرسال الصامت من غير خدمة وصول، " +
                "فدي أقصى حاجة موثوقة. محتاج إذن جهات الاتصال عشان يلاقي الرقم بالاسم، " +
                "وجهات اتصالك مبتطلعش من الموبايل.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        PermissionRow(
            granted = granted,
            grantedText = "إذن جهات الاتصال مفعّل ✓",
            requestText = "فعّل إذن جهات الاتصال",
            accentColor = accentColor,
            onClick = { launcher.launch(Manifest.permission.READ_CONTACTS) }
        )
    }
}

@Composable
private fun CallPhoneCard(accentColor: Color) {
    val context = LocalContext.current
    var callGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CALL_PHONE
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var contactsGranted by remember {
        mutableStateOf(ContactsHelper.hasPermission(context))
    }
    val callLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> callGranted = result }
    val contactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> contactsGranted = result }
    LaunchedEffect(Unit) {
        callGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        contactsGranted = ContactsHelper.hasPermission(context)
    }

    AssistantCard(title = "اتصال بالاسم") {
        Text(
            text = "قوله «اتصل بفلان» فيتصل على طول من غير ما تدوس حاجة، " +
                "لو إذن الاتصال مفعّل. من غير الإذن هيفتح شاشة الاتصال " +
                "بالرقم جاهز وإنت تدوس زر الاتصال الأخضر، وهيقولك كده بصوت " +
                "مش هيسكت. الاتصال بالاسم محتاج إذن جهات الاتصال كمان عشان " +
                "يلاقي الرقم، وجهات اتصالك مبتطلعش من الموبايل. ولو مفتاح " +
                "«التحكم في الموبايل» مقفول من الإعدادات، هيقولك السبب كامل " +
                "ومش هينفذ لحد ما تفعّله.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        PermissionRow(
            granted = callGranted,
            grantedText = "إذن الاتصال المباشر مفعّل ✓",
            requestText = "فعّل إذن الاتصال المباشر",
            accentColor = accentColor,
            onClick = { callLauncher.launch(Manifest.permission.CALL_PHONE) }
        )
        PermissionRow(
            granted = contactsGranted,
            grantedText = "إذن جهات الاتصال مفعّل ✓",
            requestText = "فعّل إذن جهات الاتصال (للاتصال بالاسم)",
            accentColor = accentColor,
            onClick = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) }
        )
    }
}

@Composable
private fun NotificationsCard(accentColor: Color) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AssistantPrefs.notificationsEnabled) }
    var accessGranted by remember {
        mutableStateOf(
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        )
    }
    var inbox by remember { mutableStateOf(NotificationInbox.items()) }
    LaunchedEffect(Unit) {
        accessGranted = NotificationManagerCompat
            .getEnabledListenerPackages(context)
            .contains(context.packageName)
        inbox = NotificationInbox.items()
        enabled = AssistantPrefs.notificationsEnabled
    }

    AssistantCard(title = "قراءة الإشعارات المهمة") {
        Text(
            text = "لو فعّلتها، كائني هيقرا بصوت رسايل واتساب والمكالمات الفائتة بس وهو نايم، " +
                "وتقدر تسأله «فيه إشعارات إيه». الخصوصية بصراحة: الإشعارات بتتقرا على الموبايل بس " +
                "ومبتتبعتش لأي سيرفر، وآخر ١٠ محفوظة هنا وتمسحها وقت ما تحب.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(text = "اقرا الإشعارات المهمة بصوت", color = TextPrimary, fontSize = 14.sp)
                Text(
                    text = "واتساب ومكالمات فائتة بس، وهو نايم ومش بيكلمك",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    AssistantPrefs.notificationsEnabled = it
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color(0xFF001C1A),
                    checkedTrackColor = accentColor,
                    uncheckedTrackColor = SurfaceElevated,
                    uncheckedThumbColor = TextSecondary
                )
            )
        }
        PermissionRow(
            granted = accessGranted,
            grantedText = "إذن الوصول للإشعارات مفعّل ✓",
            requestText = "افتح إعدادات أندرويد وفعّل كائني في الوصول للإشعارات",
            accentColor = accentColor,
            onClick = {
                try {
                    context.startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    )
                } catch (_: Exception) {
                }
            }
        )
        if (inbox.isNotEmpty()) {
            Text(text = "آخر إشعارات مهمة:", color = TextPrimary, fontSize = 13.sp)
            inbox.takeLast(5).reversed().forEach { item ->
                Text(text = "• ${item.spoken}", color = TextSecondary, fontSize = 12.sp)
            }
            TextButton(onClick = {
                NotificationInbox.clear()
                inbox = emptyList()
            }) {
                Text(text = "امسح الإشعارات المحفوظة", color = ErrorAmber, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SmartHomeCard(accentColor: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var baseUrl by remember { mutableStateOf(AssistantPrefs.haBaseUrl) }
    var token by remember { mutableStateOf(AssistantPrefs.haToken) }
    var vacuumEntity by remember { mutableStateOf(AssistantPrefs.haVacuumEntity) }
    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf(false) }

    AssistantCard(title = "البيت الذكي والمكنسة") {
        Text(
            text = "مكنستك Roborock Qrevo: قوله «شغل المكنسة» أو «وقف المكنسة» أو «رجع المكنسة مكانها» " +
                "فيفتح تطبيق Roborock على طول وتدوس بدء من هناك. الحقيقة: مفيش تحكم مباشر موثوق " +
                "في المكنسة من تطبيق تاني من غير وسيط. التحكم الكامل بصوتك من غير ما تلمس الموبايل " +
                "محتاج Home Assistant يتركب على كمبيوتر أو راسبيري شغال في البيت، ودي خطوة اختيارية بعدين.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        OutlinedButton(
            onClick = {
                val pm = context.packageManager
                val launch = pm.getLaunchIntentForPackage("com.roborock.smart")
                    ?: pm.getLaunchIntentForPackage("com.xiaomi.smarthome")
                if (launch != null) {
                    try {
                        context.startActivity(launch)
                    } catch (_: Exception) {
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, accentColor.copy(alpha = 0.5f)
            )
        ) {
            Text(text = "افتح تطبيق المكنسة Roborock", color = accentColor, fontSize = 13.sp)
        }
        Text(
            text = "لو ركبت Home Assistant بعدين: من إعداداته ضيف تكامل Roborock وسجل بحسابك، " +
                "وبعدين من بروفايلك اعمل Long-Lived Access Token وحط العنوان والتوكن هنا. " +
                "ساعتها «شغل المكنسة» و«شغل النور» هيتنفذوا بصوتك على طول.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        OutlinedTextField(
            value = baseUrl,
            onValueChange = {
                baseUrl = it
                AssistantPrefs.haBaseUrl = it
                testMessage = null
            },
            label = { Text("عنوان Home Assistant") },
            placeholder = { Text("http://192.168.1.10:8123") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            colors = assistantFieldColors(accentColor),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = token,
            onValueChange = {
                token = it
                AssistantPrefs.haToken = it
                testMessage = null
            },
            label = { Text("توكن Home Assistant") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            colors = assistantFieldColors(accentColor),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = vacuumEntity,
            onValueChange = {
                vacuumEntity = it
                AssistantPrefs.haVacuumEntity = it
            },
            label = { Text("اسم كيان المكنسة (اختياري)") },
            placeholder = { Text("vacuum.roborock_qrevo") },
            singleLine = true,
            colors = assistantFieldColors(accentColor),
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = {
                testing = true
                testMessage = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        HomeAssistantClient.testConnection(baseUrl, token)
                    }
                    testing = false
                    when (result) {
                        is HomeAssistantClient.Result.Ok -> {
                            testOk = true
                            testMessage = result.message
                        }
                        is HomeAssistantClient.Result.Failed -> {
                            testOk = false
                            testMessage = result.message
                        }
                    }
                }
            },
            enabled = !testing && baseUrl.isNotBlank() && token.isNotBlank(),
            colors = ButtonDefaults.buttonColors(
                containerColor = accentColor,
                contentColor = Color(0xFF001C1A)
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (testing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = Color(0xFF001C1A),
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(text = "اختبر توصيلة Home Assistant", fontWeight = FontWeight.SemiBold)
        }
        testMessage?.let { message ->
            Text(
                text = message,
                color = if (testOk) accentColor else ErrorAmber,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }
    }
}

@Composable
private fun MorningGreetingCard(accentColor: Color) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AssistantPrefs.morningGreetingEnabled) }
    var startMinute by remember { mutableStateOf(AssistantPrefs.morningStartMinute) }
    var endMinute by remember { mutableStateOf(AssistantPrefs.morningEndMinute) }
    var minSleep by remember { mutableStateOf(AssistantPrefs.morningMinSleepMinutes) }
    var reminders by remember { mutableStateOf(ReminderStore.reminders()) }
    LaunchedEffect(Unit) { reminders = ReminderStore.reminders() }
    val exactAllowed = ReminderStore.canScheduleExact(context)

    AssistantCard(title = "تحية الصبح والتذكيرات الداخلية") {
        Text(
            text = "أول ما تصحى وتمسك الموبايل في نافذة الصبح، كائني يكلمك بصوته: " +
                "يقولك عندك إيه النهارده من ذاكرته وتذكيراته، ويسألك عن يومك، " +
                "واللي تقوله يتحفظ في الذاكرة. مرة واحدة في اليوم بس، " +
                "ولو فتحت الموبايل بالليل أو بره النافذة مش هيزعجك.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        AssistantSwitchRow(
            label = "تحية الصبح شغالة",
            checked = enabled,
            accentColor = accentColor
        ) {
            enabled = it
            AssistantPrefs.morningGreetingEnabled = it
        }
        MinuteStepper(
            label = "النافذة تبدأ",
            minuteOfDay = startMinute,
            accentColor = accentColor
        ) {
            startMinute = it
            AssistantPrefs.morningStartMinute = it
        }
        MinuteStepper(
            label = "النافذة تخلص",
            minuteOfDay = endMinute,
            accentColor = accentColor
        ) {
            endMinute = it
            AssistantPrefs.morningEndMinute = it
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "أقل نوم قبل التحية: ${minSleep / 60} ساعة" +
                    if (minSleep % 60 == 30) " ونص" else "",
                color = TextPrimary, fontSize = 13.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = {
                minSleep = (minSleep - 30).coerceAtLeast(30)
                AssistantPrefs.morningMinSleepMinutes = minSleep
            }) { Text(text = "−", color = accentColor, fontSize = 18.sp) }
            TextButton(onClick = {
                minSleep = (minSleep + 30).coerceAtMost(720)
                AssistantPrefs.morningMinSleepMinutes = minSleep
            }) { Text(text = "+", color = accentColor, fontSize = 18.sp) }
        }
        Text(
            text = "التذكيرات الداخلية دي بتاعة كائني نفسه: قوله «فكرني بكرة الساعة خمسة " +
                "بمعاد الدكتور» أو «فكرني بعد ساعة أشرب مية» فيكلمك في معادها. " +
                "منبه الصحيان الأساسي يفضل منبه الموبايل لأنه أضمن، وكائني بيظبطهولك " +
                "بصوتك زي ما هو: «صحيني الساعة سبعة».",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PermissionRow(
                granted = exactAllowed,
                grantedText = "التذكيرات هتيجي في معادها بالدقيقة",
                requestText = "اسمح بالتذكيرات الدقيقة (من غيرها ممكن تتأخر دقايق)",
                accentColor = accentColor
            ) {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            }
        }
        if (reminders.isEmpty()) {
            Text(
                text = "مفيش تذكيرات داخلية جاية.",
                color = TextSecondary, fontSize = 13.sp
            )
        } else {
            val format = SimpleDateFormat("EEEE d MMMM، h:mm a", Locale("ar", "EG"))
            reminders.forEach { reminder ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "• ${reminder.text}\n  ${format.format(Date(reminder.triggerAtMs))}",
                        color = TextPrimary, fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        ReminderStore.remove(reminder.id)
                        reminders = ReminderStore.reminders()
                    }) {
                        Text(text = "امسح", color = ErrorAmber, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun HabitsCard(accentColor: Color) {
    var enabled by remember { mutableStateOf(AssistantPrefs.habitLearningEnabled) }
    var habitReply by remember { mutableStateOf(AssistantPrefs.habitReplyEnabled) }
    var usualWake by remember { mutableStateOf(HabitStore.usualWakeMinute()) }
    var topQuestions by remember { mutableStateOf(HabitStore.topQuestions()) }
    var cleared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        usualWake = HabitStore.usualWakeMinute()
        topQuestions = HabitStore.topQuestions()
    }

    AssistantCard(title = "يتعلم عاداتك — على الموبايل بس") {
        Text(
            text = "الخصوصية بصراحة: كائني بيلاحظ حاجتين بس وبيحفظهم على موبايلك " +
                "ومبيطلعوش منه أبداً: إمتى بتصحى عادة (أول فتح للموبايل بعد نوم طويل)، " +
                "وإيه الأسئلة اللي بتكررها وإمتى وآخر رد عليها. مبيتابعش تطبيقاتك " +
                "ولا مكانك ولا كلامك مع حد. بيستخدم ده في تحية الصبح. الرد من " +
                "عادة محفوظة مقفول افتراضياً عشان الرد القديم ميحجبش المخ، " +
                "وتقدر تفعّله تحت بنفسك. الأسئلة اللي إجابتها بتتغير " +
                "(طقس، أخبار، أسعار، النهارده) عمره ما بيرد عليها من الذاكرة.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        AssistantSwitchRow(
            label = "تعلم العادات شغال",
            checked = enabled,
            accentColor = accentColor
        ) {
            enabled = it
            AssistantPrefs.habitLearningEnabled = it
        }
        AssistantSwitchRow(
            label = "رد من العادة المحفوظة بدل المخ (مقفول افتراضياً)",
            checked = habitReply,
            accentColor = accentColor
        ) {
            habitReply = it
            AssistantPrefs.habitReplyEnabled = it
        }
        val wake = usualWake
        Text(
            text = if (wake != null) {
                "معاد صحيانك المعتاد حوالي ${formatMinuteOfDay(wake)}."
            } else {
                "لسه بيتعلم معاد صحيانك (محتاج كام يوم)."
            },
            color = TextPrimary, fontSize = 13.sp
        )
        if (topQuestions.isEmpty()) {
            Text(
                text = "لسه مفيش أسئلة متكررة متسجلة.",
                color = TextSecondary, fontSize = 13.sp
            )
        } else {
            topQuestions.forEach { question ->
                Text(
                    text = "• «${question.question}» — اتسأل ${question.count} مرات" +
                        (question.usualHour?.let { "، غالباً حوالي الساعة $it" } ?: ""),
                    color = TextPrimary, fontSize = 13.sp
                )
            }
        }
        OutlinedButton(
            onClick = {
                HabitStore.clearAll()
                usualWake = null
                topQuestions = emptyList()
                cleared = true
            },
            modifier = Modifier.fillMaxWidth(),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, accentColor.copy(alpha = 0.5f)
            )
        ) {
            Icon(
                Icons.Rounded.DeleteSweep, contentDescription = null,
                modifier = Modifier.size(16.dp), tint = accentColor
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (cleared) "اتمسحت العادات ✓" else "امسح كل اللي اتعلمه عن عاداتي",
                color = accentColor, fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun SmartCompanionCard(accentColor: Color, uiState: KaeniUiState) {
    val context = LocalContext.current
    val repo = remember { com.kaeni.assistant.data.SettingsRepository.getInstance(context) }
    var followUp by remember { mutableStateOf(repo.settings.value.followUpListeningEnabled) }
    var circadian by remember { mutableStateOf(repo.settings.value.circadianNightTintEnabled) }
    val focusDone = remember { com.kaeni.assistant.ai.FocusManager.completedToday() }

    AssistantCard(title = "الذكاء والتفاعل والتعبيرات") {
        Text(
            text = "كائني دلوقتي بيتفاعل بـ١١ تعبير وش (فرحان، بيضحك، مستغرب، مركز، فضولي، حب، غمزة، نعسان، فخور…)، " +
                "بيسمع ردك تلقائي لو سألك سؤال آخره (؟)، وبيشغل جلسات تركيز بومودورو («ركز معايا ٢٥ دقيقة»). " +
                "جلسات التركيز اللي خلصتها النهاردة: $focusDone.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        AssistantSwitchRow(
            label = "يكمل الكلام لو سألك سؤال",
            checked = followUp,
            accentColor = accentColor
        ) {
            followUp = it
            repo.update { s -> s.copy(followUpListeningEnabled = it) }
        }
        AssistantSwitchRow(
            label = "لون دافي بالليل (١٢ لـ ٥:٣٠ الفجر)",
            checked = circadian,
            accentColor = accentColor
        ) {
            circadian = it
            repo.update { s -> s.copy(circadianNightTintEnabled = it) }
        }
        Text(
            text = "فلتر الصحيان الغلط (عينات رفض): ${uiState.wakeNegativeTemplateCount} مسجلة. " +
                "لو بيصحى غلط على كلمة شبه اسمه أو صوت تلفزيون، دوس وسجل الكلمة دي عشان يتجاهلها.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    KaeniService.sendAction(context, KaeniService.ACTION_ENROLL_NEGATIVE_WAKE)
                },
                enabled = !uiState.isEnrollingWakeWord,
                modifier = Modifier.weight(1f),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp, accentColor.copy(alpha = 0.5f)
                )
            ) {
                Text(text = "سجل عينة رفض", color = accentColor, fontSize = 12.sp)
            }
            if (uiState.wakeNegativeTemplateCount > 0) {
                OutlinedButton(
                    onClick = {
                        KaeniService.sendAction(context, KaeniService.ACTION_CLEAR_NEGATIVE_WAKE)
                    },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, ErrorAmber.copy(alpha = 0.5f)
                    )
                ) {
                    Text(text = "امسح الرفض", color = ErrorAmber, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun QuickNotesCard(accentColor: Color) {
    var items by remember { mutableStateOf(com.kaeni.assistant.data.QuickNotesStore.items()) }
    LaunchedEffect(Unit) { items = com.kaeni.assistant.data.QuickNotesStore.items() }

    AssistantCard(title = "قائمة الطلبات والمهام السريعة") {
        Text(
            text = "قوله «ضيف لبن وعيش للقائمة» أو «اكتب عندك أشتري شاحن»، " +
                "واسأله «قائمة الطلبات فيها إيه» أو «شيل اللبن من القائمة». كله محفوظ على الموبايل بس.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        if (items.isEmpty()) {
            Text(text = "القائمة فاضية دلوقتي.", color = TextSecondary, fontSize = 13.sp)
        } else {
            items.forEachIndexed { index, item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "• ${item.text}",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        com.kaeni.assistant.data.QuickNotesStore.removeAt(index)
                        items = com.kaeni.assistant.data.QuickNotesStore.items()
                    }) {
                        Text(text = "شيل", color = ErrorAmber, fontSize = 12.sp)
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    com.kaeni.assistant.data.QuickNotesStore.clearAll()
                    items = emptyList()
                },
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp, accentColor.copy(alpha = 0.5f)
                )
            ) {
                Text(text = "امسح القائمة كلها", color = accentColor, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun OfflineBrainCard(accentColor: Color, uiState: KaeniUiState) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AssistantPrefs.offlineBrainEnabled) }

    fun sendServiceAction(action: String) {
        KaeniService.sendAction(context, action)
    }

    AssistantCard(title = "المخ الأوفلاين الصغير") {
        Text(
            text = "نموذج ${OfflineBrain.MODEL_DISPLAY_NAME} بيتحمل مرة واحدة " +
                "(${OfflineBrain.MODEL_SIZE_LABEL}) وبيفضل على الموبايل. هو احتياطي " +
                "أخير بس: بيرد لو مفيش أي مفتاح ومفيش مخ مصري محمّل. طول ما فيه " +
                "مفتاح أو MasryGPT، هو بره الطريق الافتراضي وملفه محفوظ زي ما هو. " +
                "الحقيقة: مصري المخ الصغير " +
                "أضعف وأقرب للفصحى من المخ الأونلاين، وردوده أبسط وممكن يغلط بثقة، " +
                "وأول رد بياخد ثواني وبياكل رام وهو بيرد. الأحسن تنزّله على واي فاي.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        AssistantSwitchRow(
            label = "المخ الأوفلاين احتياطي عند فشل الأونلاين (الأونلاين أولاً دايماً مع مفتاح)",
            checked = enabled,
            accentColor = accentColor
        ) {
            enabled = it
            AssistantPrefs.offlineBrainEnabled = it
        }
        if (uiState.offlineBrainDownloading) {
            LinearProgressIndicator(
                progress = { uiState.offlineBrainProgress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = accentColor
            )
            Text(
                text = "بيتحمل… ${(uiState.offlineBrainProgress * 100).toInt()}٪ " +
                    "(لو وقف، كمل من هنا وهيكمل من مكانه)",
                color = TextSecondary, fontSize = 12.sp
            )
            OutlinedButton(
                onClick = { sendServiceAction(KaeniService.ACTION_CANCEL_DOWNLOAD) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "وقّف التحميل (اللي نزل محفوظ)", color = ErrorAmber, fontSize = 13.sp)
            }
        }
        if (uiState.offlineBrainMessage.isNotBlank()) {
            Text(
                text = uiState.offlineBrainMessage,
                color = TextPrimary, fontSize = 12.sp, lineHeight = 17.sp
            )
        }
        if (!uiState.offlineBrainDownloaded && !OfflineBrain.isDownloaded(context)) {
            Button(
                onClick = { sendServiceAction(KaeniService.ACTION_DOWNLOAD_OFFLINE_BRAIN) },
                enabled = !uiState.offlineBrainDownloading,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = SurfaceDark
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "حمّل المخ الأوفلاين (${OfflineBrain.MODEL_SIZE_LABEL})",
                    fontSize = 13.sp
                )
            }
        } else {
            Text(
                text = "المخ الأوفلاين موجود على الموبايل ✓",
                color = accentColor, fontSize = 13.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { sendServiceAction(KaeniService.ACTION_TEST_OFFLINE_BRAIN) },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, accentColor.copy(alpha = 0.5f)
                    )
                ) {
                    Text(text = "جرّبه بصوته", color = accentColor, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = { sendServiceAction(KaeniService.ACTION_DELETE_OFFLINE_BRAIN) },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, ErrorAmber.copy(alpha = 0.5f)
                    )
                ) {
                    Text(text = "امسحه من الموبايل", color = ErrorAmber, fontSize = 13.sp)
                }
            }
        }
    }
}


@Composable
private fun MasryBrainCard(accentColor: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloaded by remember { mutableStateOf(MasryBrain.isDownloaded(context)) }
    var downloading by remember { mutableStateOf(false) }
    var downloadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var message by remember { mutableStateOf("") }
    var useMasry by remember { mutableStateOf(AssistantPrefs.offlineBrainChoice == "masry") }
    val canRun = remember { MasryBrain.deviceCanRun(context) }
    AssistantCard(title = "المخ المصري (MasryGPT)") {
        Text(
            text = "مخ مصري متخصص ${MasryBrain.MODEL_DISPLAY_NAME} متدرب على عامية مصرية، " +
                "بيتحمل مرة واحدة (${MasryBrain.MODEL_SIZE_LABEL}) وبيفضل على الموبايل، " +
                "ومصريته أحسن بكتير من المخ الصغير. الحقيقة: أبطأ حوالي ٣ مرات " +
                "(الرد بياخد ثواني)، وبياكل رام حوالي ١.٣–١.٨ جيجا وهو بيرد ويسخّن " +
                "الموبايل مع الكلام الطويل، ولسه نموذج صغير ممكن يغلط بثقة. " +
                "نزّله على واي فاي. هو المخ الأوفلاين الوحيد في الطريق: بيرد " +
                "من غير مفتاح، واحتياطي لو الأونلاين وقع.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        if (!canRun) {
            Text(
                text = "الموبايل ده رامه أو معالجه مش كفاية للمخ المصري، فالتحميل مقفول.",
                color = ErrorAmber, fontSize = 12.sp, lineHeight = 17.sp
            )
        }
        AssistantSwitchRow(
            label = "المخ المصري هو المخ الأوفلاين (بدل الصغير)",
            checked = useMasry,
            accentColor = accentColor
        ) {
            useMasry = it
            AssistantPrefs.offlineBrainChoice = if (it) "masry" else "small"
        }
        if (downloading) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = accentColor
            )
            Text(
                text = "بيتحمل… ${(progress * 100).toInt()}٪ (لو وقف، كمل من هنا وهيكمل من مكانه)",
                color = TextSecondary, fontSize = 12.sp
            )
            OutlinedButton(
                onClick = {
                    downloadJob?.cancel()
                    downloading = false
                    message = "وقف التحميل، اللي نزل محفوظ وهيكمل من مكانه."
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "وقّف التحميل (اللي نزل محفوظ)", color = ErrorAmber, fontSize = 13.sp)
            }
        }
        if (message.isNotBlank()) {
            Text(text = message, color = TextPrimary, fontSize = 12.sp, lineHeight = 17.sp)
        }
        if (!downloaded) {
            Button(
                onClick = {
                    downloading = true
                    message = ""
                    downloadJob = scope.launch {
                        val result = MasryBrain.download(context) { progress = it }
                        downloading = false
                        downloaded = MasryBrain.isDownloaded(context)
                        if (result.isSuccess) {
                            AssistantPrefs.offlineBrainEnabled = true
                            AssistantPrefs.offlineBrainChoice = "masry"
                            useMasry = true
                        }
                        message = if (result.isSuccess) {
                            "المخ المصري وصل واتفعّل لوحده ✓ هيرد هو على الكلام، من غير أي مفتاح."
                        } else {
                            "التحميل مكملش، جرب تاني على واي فاي وهيكمل من مكانه."
                        }
                    }
                },
                enabled = !downloading && canRun,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = SurfaceDark
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "حمّل المخ المصري (${MasryBrain.MODEL_SIZE_LABEL})", fontSize = 13.sp)
            }
        } else {
            Text(text = "المخ المصري موجود على الموبايل ✓", color = accentColor, fontSize = 13.sp)
            OutlinedButton(
                onClick = {
                    scope.launch {
                        MasryBrain.deleteModel(context)
                        downloaded = false
                        message = "اتمسح المخ المصري من الموبايل."
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp, ErrorAmber.copy(alpha = 0.5f)
                )
            ) {
                Text(text = "امسحه من الموبايل", color = ErrorAmber, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun WeatherPrayerCard(accentColor: Color) {
    var city by remember { mutableStateOf(AssistantPrefs.cityName) }
    var lat by remember { mutableStateOf(AssistantPrefs.latitude.toString()) }
    var lon by remember { mutableStateOf(AssistantPrefs.longitude.toString()) }
    AssistantCard(title = "الطقس ومواقيت الصلاة") {
        Text(
            text = "قوله «الجو إيه» أو «مواقيت الصلاة» أو «الصلاة الجاية إمتى» فيجيبها حقيقية مجاناً من غير مفتاح (Open-Meteo وAladhan)، وآخر نتيجة بتتحفظ على الموبايل لو النت وقع. الموقع الافتراضي الجيزة، غيّر المدينة والإحداثيات لو انت في حتة تانية.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        OutlinedTextField(
            value = city,
            onValueChange = { city = it; AssistantPrefs.cityName = it },
            label = { Text("المدينة") }, singleLine = true,
            colors = assistantFieldColors(accentColor), modifier = Modifier.fillMaxWidth()
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = lat,
                onValueChange = { lat = it; it.toDoubleOrNull()?.let { v -> AssistantPrefs.latitude = v } },
                label = { Text("خط العرض") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                colors = assistantFieldColors(accentColor), modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = lon,
                onValueChange = { lon = it; it.toDoubleOrNull()?.let { v -> AssistantPrefs.longitude = v } },
                label = { Text("خط الطول") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                colors = assistantFieldColors(accentColor), modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun VisionCard(accentColor: Color) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> granted = result }
    AssistantCard(title = "الكاميرا — يشوف ويقرا") {
        Text(
            text = "قوله «إيه اللي قدامك» فيصور صورة واحدة ويوصفها، أو «اقرا الورقة دي» فيقرا المكتوب. الصورة بتتبعت لمفتاح Gemini المجاني بتاعك بس عشان تتوصف، ومبتتحفظش على الموبايل بعد الإرسال. محتاج إذن الكاميرا ومفتاح Gemini في الإعدادات، ووش كائني يكون في المقدمة وقت التصوير.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        PermissionRow(
            granted = granted,
            grantedText = "إذن الكاميرا مفعّل ✓",
            requestText = "فعّل إذن الكاميرا",
            accentColor = accentColor,
            onClick = { launcher.launch(Manifest.permission.CAMERA) }
        )
    }
}

@Composable
private fun OfflineSttCard(accentColor: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloaded by remember { mutableStateOf(OfflineStt.isDownloaded(context)) }
    var downloading by remember { mutableStateOf(false) }
    var downloadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var message by remember { mutableStateOf("") }
    var preferred by remember { mutableStateOf(AssistantPrefs.offlineSttPreferred) }
    AssistantCard(title = "السماع الأوفلاين (اختياري)") {
        Text(
            text = "نموذج ${OfflineStt.MODEL_DISPLAY_NAME} بيتحمل مرة واحدة (${OfflineStt.MODEL_SIZE_LABEL}) ويفضل على الموبايل عشان كائني يفهم كلامك من غير نت. بصراحة: فهمه للمصري أضعف من معرف جوجل، فهو بديل وقت قطع النت مش بديل كامل. الأحسن تنزّله على واي فاي، وتقدر تمسحه أي وقت.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        Text(
            text = OfflineStt.MODEL_ATTRIBUTION,
            color = TextSecondary, fontSize = 11.sp, lineHeight = 15.sp
        )
        AssistantSwitchRow(
            label = "استخدم السماع الأوفلاين دايماً (مش بس وقت قطع النت)",
            checked = preferred,
            accentColor = accentColor
        ) {
            preferred = it
            AssistantPrefs.offlineSttPreferred = it
        }
        if (downloading) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(), color = accentColor
            )
            Text(text = "بيتحمل… ${(progress * 100).toInt()}٪", color = TextSecondary, fontSize = 12.sp)
            OutlinedButton(
                onClick = {
                    downloadJob?.cancel()
                    downloading = false
                    message = "وقف التحميل، اللي نزل محفوظ وهيكمل من مكانه."
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "وقّف التحميل (اللي نزل محفوظ)", color = ErrorAmber, fontSize = 13.sp)
            }
        }
        if (message.isNotBlank()) {
            Text(text = message, color = TextPrimary, fontSize = 12.sp, lineHeight = 17.sp)
        }
        if (!downloaded) {
            Button(
                onClick = {
                    downloading = true; message = ""
                    downloadJob = scope.launch {
                        val result = OfflineStt.download(context) { progress = it }
                        downloading = false
                        downloaded = OfflineStt.isDownloaded(context)
                        message = if (result.isSuccess) {
                            "نزل نموذج السماع الأوفلاين واتفعّل لوحده: بيشتغل من غير نت، " +
                                "ولو سماع جوجل فشل بيجربه تلقائياً."
                        } else {
                            result.exceptionOrNull()?.localizedMessage ?: "التحميل فشل، جرب على واي فاي ثابت."
                        }
                    }
                },
                enabled = !downloading,
                colors = ButtonDefaults.buttonColors(containerColor = accentColor, contentColor = SurfaceDark),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "حمّل السماع الأوفلاين (${OfflineStt.MODEL_SIZE_LABEL})", fontSize = 13.sp)
            }
        } else {
            Text(text = "نموذج السماع الأوفلاين موجود على الموبايل ✓", color = accentColor, fontSize = 13.sp)
            OutlinedButton(
                onClick = {
                    OfflineStt.deleteModel(context)
                    downloaded = OfflineStt.isDownloaded(context)
                    message = "اتمسح نموذج السماع الأوفلاين من الموبايل."
                },
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, ErrorAmber.copy(alpha = 0.5f))
            ) {
                Text(text = "امسحه من الموبايل", color = ErrorAmber, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun AccessibilityCard(accentColor: Color) {
    val context = LocalContext.current
    var autoSend by remember { mutableStateOf(AssistantPrefs.autoSendWhatsApp) }
    var serviceOn by remember { mutableStateOf(KaeniAccessibilityService.isEnabled()) }
    LaunchedEffect(Unit) { serviceOn = KaeniAccessibilityService.isEnabled() }
    AssistantCard(title = "التحكم الأعمق (اختياري ومقفول)") {
        Text(
            text = "الخصوصية بصراحة: دي خدمة وصول من أندرويد، مقفولة ومش هتشتغل غير لو فعّلتها بنفسك من إعدادات أندرويد. لو فعّلتها، كائني يقدر يدوس إرسال في واتساب بعد ما يفتح المحادثة بالنص الجاهز، ويقرا نص الشاشة الحالية بصوت لما تقوله «اقرا الشاشة». القراءة على موبايلك بس، مفيش حاجة بتتحفظ ولا بتتبعت لأي سيرفر، وتقدر تقفلها في أي وقت من نفس المكان.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
        )
        Text(
            text = if (serviceOn) "خدمة التحكم الأعمق مفعّلة ✓" else "خدمة التحكم الأعمق مش مفعّلة.",
            color = if (serviceOn) accentColor else TextSecondary, fontSize = 13.sp
        )
        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            border = androidx.compose.foundation.BorderStroke(1.dp, accentColor.copy(alpha = 0.5f))
        ) {
            Text(text = "افتح إعدادات الوصول في أندرويد", color = accentColor, fontSize = 13.sp)
        }
        AssistantSwitchRow(
            label = "ابعت واتساب بنفسك (يدوس إرسال)",
            checked = autoSend,
            accentColor = accentColor
        ) {
            autoSend = it
            AssistantPrefs.autoSendWhatsApp = it
        }
    }
}

@Composable
private fun AssistantSwitchRow(
    label: String,
    checked: Boolean,
    accentColor: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label, color = TextPrimary, fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = SurfaceDark,
                checkedTrackColor = accentColor,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = SurfaceElevated
            )
        )
    }
}

@Composable
private fun MinuteStepper(
    label: String,
    minuteOfDay: Int,
    accentColor: Color,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$label: ${formatMinuteOfDay(minuteOfDay)}",
            color = TextPrimary, fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = { onChange((minuteOfDay - 30 + 1440) % 1440) }) {
            Text(text = "−", color = accentColor, fontSize = 18.sp)
        }
        TextButton(onClick = { onChange((minuteOfDay + 30) % 1440) }) {
            Text(text = "+", color = accentColor, fontSize = 18.sp)
        }
    }
}

private fun formatMinuteOfDay(minuteOfDay: Int): String {
    val hour24 = (minuteOfDay / 60) % 24
    val minute = minuteOfDay % 60
    val period = when {
        hour24 < 5 -> "بالليل"
        hour24 < 12 -> "الصبح"
        hour24 < 17 -> "الضهر"
        hour24 < 20 -> "العصر"
        else -> "بالليل"
    }
    val hour12 = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    val minuteLabel = when (minute) {
        0 -> ""
        30 -> " ونص"
        else -> " و$minute"
    }
    return "الساعة $hour12$minuteLabel $period"
}

@Composable
private fun AssistantCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(SurfaceDark)
            .border(1.dp, BorderSubtle, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
        content()
    }
}

@Composable
private fun PermissionRow(
    granted: Boolean,
    grantedText: String,
    requestText: String,
    accentColor: Color,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = if (granted) accentColor else ErrorAmber
        ),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            (if (granted) accentColor else ErrorAmber).copy(alpha = 0.5f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = if (granted) Icons.Rounded.Check else Icons.Rounded.Key,
            contentDescription = null,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = if (granted) grantedText else requestText, fontSize = 13.sp)
    }
}

@Composable
private fun assistantFieldColors(accentColor: Color) = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = accentColor,
    unfocusedBorderColor = BorderSubtle,
    focusedLabelColor = accentColor,
    unfocusedLabelColor = TextSecondary,
    cursorColor = accentColor,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    focusedContainerColor = SurfaceElevated,
    unfocusedContainerColor = SurfaceElevated
)