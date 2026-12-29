package com.kaeni.assistant.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kaeni.assistant.ai.AiClient
import com.kaeni.assistant.ai.AiResult
import com.kaeni.assistant.ai.ModelsResult
import com.kaeni.assistant.ai.UsageCounter
import com.kaeni.assistant.data.BackupManager
import com.kaeni.assistant.data.ModelVault
import com.kaeni.assistant.model.AiProvider
import com.kaeni.assistant.model.FaceStyle
import com.kaeni.assistant.model.RobotMood
import com.kaeni.assistant.model.RobotState
import com.kaeni.assistant.ui.components.RobotFace
import com.kaeni.assistant.model.KaeniSettings
import com.kaeni.assistant.model.KaeniUiState
import com.kaeni.assistant.model.VoiceEngine
import com.kaeni.assistant.voice.GeminiTts
import com.kaeni.assistant.wake.WakePhrase
import com.kaeni.assistant.ui.theme.AccentOptions
import com.kaeni.assistant.ui.theme.BorderSubtle
import com.kaeni.assistant.ui.theme.ErrorAmber
import com.kaeni.assistant.ui.theme.OledBlack
import com.kaeni.assistant.ui.theme.SurfaceDark
import com.kaeni.assistant.ui.theme.SurfaceElevated
import com.kaeni.assistant.ui.theme.TextPrimary
import com.kaeni.assistant.ui.theme.TextSecondary
import com.kaeni.assistant.ui.theme.parseHexColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Clean RTL Arabic settings screen for configuring AI API keys, voice, brightness, and wake word.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: KaeniSettings,
    uiState: KaeniUiState,
    accentColor: Color,
    isBatteryUnrestricted: Boolean,
    canDrawOverlays: Boolean,
    canUseFullScreenIntent: Boolean,
    onUpdateSettings: ((KaeniSettings) -> KaeniSettings) -> Unit,
    onBack: () -> Unit,
    onTestVoice: (VoiceEngine) -> Unit,
    onDownloadOfflineVoice: () -> Unit,
    onDeleteOfflineVoice: () -> Unit,
    onClearHistory: () -> Unit,
    onToggleService: (Boolean) -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRequestFullScreenIntent: () -> Unit,
    onEnrollWakeWord: (WakePhrase) -> Unit,
    onClearWakeTemplates: (WakePhrase) -> Unit
) {
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var showApiKey by remember { mutableStateOf(false) }
    var showGroqKey by remember { mutableStateOf(false) }
    var showOpenRouterKey by remember { mutableStateOf(false) }
    var isTestingApi by remember { mutableStateOf(false) }
    var isLoadingModels by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var apiTestMessage by remember { mutableStateOf<String?>(null) }
    var apiTestOk by remember { mutableStateOf(false) }
    var historyClearedFlag by remember { mutableStateOf(false) }
    var usageCounts by remember { mutableStateOf(UsageCounter.todayCounts()) }
    var isTestingGroq by remember { mutableStateOf(false) }
    var groqTestMessage by remember { mutableStateOf<String?>(null) }
    var groqTestOk by remember { mutableStateOf(false) }
    var isTestingOpenRouter by remember { mutableStateOf(false) }
    var openRouterTestMessage by remember { mutableStateOf<String?>(null) }
    var openRouterTestOk by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { usageCounts = UsageCounter.todayCounts() }

    // Backup export/import (0.14.4): settings + keys + memory +
    // wake templates into one user-picked zip; models are listed,
    // not copied. The file contains API keys — warn in the card.
    val backupContext = LocalContext.current
    var backupMessage by remember { mutableStateOf<String?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        scope.launch {
            backupMessage = try {
                val s = withContext(Dispatchers.IO) {
                    BackupManager.export(backupContext, uri)
                }
                "اتحفظت النسخة الاحتياطية: إعدادات ومفاتيح وذاكرة " +
                    "(${s.prefsFiles} ملفات) وعينات صحيان (${s.wakeFiles}). " +
                    "التحميلات مش جواها؛ الموجود منها ${s.modelsPresent.size} " +
                    "والمحتاج تحميل ${s.modelsMissing.size}."
            } catch (e: Exception) {
                "ما اتحفظتش: ${e.message ?: "خطأ غير معروف"}"
            }
            backupBusy = false
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        scope.launch {
            backupMessage = try {
                val s = withContext(Dispatchers.IO) {
                    BackupManager.import(backupContext, uri)
                }
                "استرجعت النسخة: إعدادات ${if (s.settingsRestored) "تمام" else "مش موجودة"}، " +
                    "ذاكرة وبيانات (${s.prefsFiles} ملفات)، عينات صحيان (${s.wakeFiles}). " +
                    if (s.modelsMissing.isEmpty()) {
                        "كل التحميلات موجودة."
                    } else {
                        "لسه محتاج تحمّل ${s.modelsMissing.size} من التحميلات من كروتها تحت."
                    }
            } catch (e: Exception) {
                "ما استرجعتش: ${e.message ?: "خطأ غير معروف"}"
            }
            backupBusy = false
        }
    }

    // External model vault (0.14.5): big downloads live in a
    // user-picked folder outside app data, so uninstall/reinstall
    // restores them locally instead of re-downloading ~1.6 GB.
    var vaultMessage by remember { mutableStateOf<String?>(null) }
    var vaultBusy by remember { mutableStateOf(false) }
    var vaultChosen by remember {
        mutableStateOf(ModelVault.vaultUri(backupContext) != null)
    }
    val vaultLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        ModelVault.setVaultUri(backupContext, uri)
        vaultChosen = true
        vaultBusy = true
        scope.launch {
            vaultMessage = try {
                withContext(Dispatchers.IO) {
                    ModelVault.syncAll(backupContext).summary()
                }
            } catch (e: Exception) {
                "ما كملش: ${e.message ?: "خطأ غير معروف"}"
            }
            vaultBusy = false
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(OledBlack)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = "رجوع",
                        tint = TextPrimary
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column {
                    Text(
                        text = "إعدادات كائني",
                        color = TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "مفتاح الذكاء الاصطناعي والصوت والشاشة",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // 1. AI Model & API Key
                SettingsCard(title = "مفتاح الذكاء الاصطناعي (API)") {
                    Text(
                        text = "اختار مزوّد الخدمة",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AiProvider.entries.forEach { provider ->
                            val selected = settings.provider == provider
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    apiTestMessage = null
                                    onUpdateSettings {
                                        it.copy(
                                            provider = provider,
                                            modelName = provider.defaultModel,
                                            baseUrl = provider.defaultBaseUrl
                                        )
                                    }
                                },
                                label = { Text(provider.displayName, fontSize = 13.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = accentColor.copy(alpha = 0.20f),
                                    selectedLabelColor = accentColor,
                                    containerColor = SurfaceElevated,
                                    labelColor = TextSecondary
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    selectedBorderColor = accentColor.copy(alpha = 0.7f),
                                    borderColor = BorderSubtle
                                )
                            )
                        }
                    }

                    OutlinedTextField(
                        value = settings.apiKey,
                        onValueChange = { key ->
                            apiTestMessage = null
                            fetchedModels = emptyList()
                            onUpdateSettings { it.copy(apiKey = AiClient.sanitizeApiKey(key)) }
                        },
                        label = { Text("مفتاح الـ API") },
                        placeholder = {
                            Text(
                                if (settings.provider == AiProvider.GEMINI) "AIzaSy... أو مفتاح AI Studio" else "sk-..."
                            )
                        },
                        singleLine = true,
                        leadingIcon = {
                            Icon(Icons.Rounded.Key, contentDescription = null, tint = accentColor)
                        },
                        trailingIcon = {
                            IconButton(onClick = { showApiKey = !showApiKey }) {
                                Icon(
                                    imageVector = if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showApiKey) "إخفاء" else "إظهار",
                                    tint = TextSecondary
                                )
                            }
                        },
                        visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false
                        ),
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = if (settings.provider == AiProvider.GEMINI) {
                            "اعمل مفتاح من Google AI Studio (aistudio.google.com). ملاحظة: المفتاح الجديد بياخد حوالي دقيقة عشان يتفعل، ولو عندك مفتاح قديم «Unrestricted» اعمل مفتاح جديد. بيتحفظ على جهازك فقط."
                        } else {
                            "يدعم OpenAI وأي خدمة متوافقة زي Groq وOpenRouter وDeepSeek وOllama."
                        },
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )

                    OutlinedTextField(
                        value = settings.modelName,
                        onValueChange = { model ->
                            onUpdateSettings { it.copy(modelName = model.trim().removePrefix("models/")) }
                        },
                        label = { Text("اسم النموذج (Model)") },
                        singleLine = true,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )

                    // Strongest first; lite/mini/free are quota
                    // fallbacks, not the default brain.
                    val defaultPresets = if (settings.provider == AiProvider.GEMINI) {
                        listOf(
                            "gemini-flash-latest", "gemini-3.8-flash",
                            "gemini-3.6-flash", "gemini-3.5-flash-lite"
                        )
                    } else {
                        listOf(
                            "openai/gpt-oss-120b", "gpt-4.1-mini",
                            "gpt-4o-mini", "openrouter/free"
                        )
                    }
                    val presets = if (settings.provider == AiProvider.GEMINI && fetchedModels.isNotEmpty()) {
                        fetchedModels
                    } else {
                        defaultPresets
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        presets.forEach { preset ->
                            val selected = settings.modelName == preset
                            Text(
                                text = preset,
                                color = if (selected) accentColor else TextSecondary,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) accentColor.copy(alpha = 0.14f) else SurfaceElevated)
                                    .border(
                                        1.dp,
                                        if (selected) accentColor.copy(alpha = 0.5f) else BorderSubtle,
                                        RoundedCornerShape(50)
                                    )
                                    .clickable { onUpdateSettings { it.copy(modelName = preset) } }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    if (settings.provider == AiProvider.GEMINI) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    isLoadingModels = true
                                    apiTestMessage = null
                                    when (val res = AiClient.listGeminiModels(settings)) {
                                        is ModelsResult.Success -> {
                                            fetchedModels = res.models
                                            if (settings.modelName !in res.models) {
                                                onUpdateSettings { it.copy(modelName = res.models.first()) }
                                            }
                                            apiTestOk = true
                                            apiTestMessage = "تمام! جبت لك ${res.models.size} نموذج متاح على مفتاحك — اختار واحد واضغط «اختبر الاتصال»."
                                        }
                                        is ModelsResult.Error -> {
                                            apiTestOk = false
                                            apiTestMessage = res.userMessage
                                        }
                                    }
                                    isLoadingModels = false
                                }
                            },
                            enabled = !isLoadingModels
                        ) {
                            if (isLoadingModels) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = accentColor
                                )
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = accentColor)
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "جلب النماذج المتاحة لمفتاحي",
                                color = accentColor,
                                fontSize = 12.sp
                            )
                        }
                    }

                    if (settings.provider == AiProvider.OPENAI_COMPATIBLE) {
                        OutlinedTextField(
                            value = settings.baseUrl,
                            onValueChange = { url -> onUpdateSettings { it.copy(baseUrl = url) } },
                            label = { Text("رابط الـ Base URL") },
                            singleLine = true,
                            colors = kaeniTextFieldColors(accentColor),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                scope.launch {
                                    isTestingApi = true
                                    apiTestMessage = null
                                    when (val res = AiClient.testConnection(settings)) {
                                        is AiResult.Success -> {
                                            apiTestOk = true
                                            apiTestMessage = "شغال تمام! رد كائني: \"${res.reply}\""
                                        }
                                        is AiResult.Error -> {
                                            apiTestOk = false
                                            apiTestMessage = res.userMessage
                                        }
                                    }
                                    isTestingApi = false
                                    usageCounts = UsageCounter.todayCounts()
                                }
                            },
                            enabled = !isTestingApi,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentColor,
                                contentColor = Color(0xFF001C1A)
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (isTestingApi) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color(0xFF001C1A)
                                )
                            } else {
                                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(17.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("اختبر الاتصال", fontWeight = FontWeight.SemiBold)
                        }

                        OutlinedButton(
                            onClick = { onTestVoice(settings.voiceEngine) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = accentColor),
                            border = androidx.compose.foundation.BorderStroke(1.dp, accentColor.copy(alpha = 0.5f))
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("اختبر الصوت")
                        }
                    }

                    apiTestMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = if (apiTestOk) accentColor else ErrorAmber,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background((if (apiTestOk) accentColor else ErrorAmber).copy(alpha = 0.10f))
                                .padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }

                // 1b. Free fallback brains (automatic rotation on limit)
                SettingsCard(title = "مفاتيح مجانية احتياطية (التناوب التلقائي)") {
                    Text(
                        text = "لو المزود الأساسي خلّص حده المجاني (429) أو وقع، كائني بيجرّب دول تلقائياً في نفس الطلب: Groq وبعده OpenRouter. الاتنين ليهم خطة مجانية، فكده صفر تكلفة. المفاتيح بتتحفظ على جهازك فقط.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )

                    OutlinedTextField(
                        value = settings.groqApiKey,
                        onValueChange = { key ->
                            groqTestMessage = null
                            onUpdateSettings { it.copy(groqApiKey = AiClient.sanitizeApiKey(key)) }
                        },
                        label = { Text("مفتاح Groq المجاني") },
                        placeholder = { Text("gsk_...") },
                        singleLine = true,
                        leadingIcon = {
                            Icon(Icons.Rounded.Key, contentDescription = null, tint = accentColor)
                        },
                        trailingIcon = {
                            IconButton(onClick = { showGroqKey = !showGroqKey }) {
                                Icon(
                                    imageVector = if (showGroqKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showGroqKey) "إخفاء" else "إظهار",
                                    tint = TextSecondary
                                )
                            }
                        },
                        visualTransformation = if (showGroqKey) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false
                        ),
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "هات مفتاح مجاني من console.groq.com ← API Keys ← Create API Key.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    OutlinedTextField(
                        value = settings.groqModel,
                        onValueChange = { model ->
                            groqTestMessage = null
                            onUpdateSettings { it.copy(groqModel = model.trim()) }
                        },
                        label = { Text("نموذج Groq") },
                        singleLine = true,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )


                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    isTestingGroq = true
                                    groqTestMessage = null
                                    when (val res = AiClient.testGroq(settings)) {
                                        is AiResult.Success -> {
                                            groqTestOk = true
                                            groqTestMessage = "Groq شغال تمام! رده: \"${res.reply}\""
                                        }
                                        is AiResult.Error -> {
                                            groqTestOk = false
                                            groqTestMessage = res.userMessage
                                        }
                                    }
                                    isTestingGroq = false
                                    usageCounts = UsageCounter.todayCounts()
                                }
                            },
                            enabled = !isTestingGroq,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = accentColor),
                            border = androidx.compose.foundation.BorderStroke(1.dp, accentColor.copy(alpha = 0.5f))
                        ) {
                            if (isTestingGroq) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = accentColor
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Text("اختبر Groq")
                        }
                        Text(
                            text = "بيبعت طلب صغير واحد وبيتحسب في العدّاد",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    groqTestMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = if (groqTestOk) accentColor else ErrorAmber,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background((if (groqTestOk) accentColor else ErrorAmber).copy(alpha = 0.10f))
                                .padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }

                    OutlinedTextField(
                        value = settings.openRouterApiKey,
                        onValueChange = { key ->
                            openRouterTestMessage = null
                            onUpdateSettings { it.copy(openRouterApiKey = AiClient.sanitizeApiKey(key)) }
                        },
                        label = { Text("مفتاح OpenRouter المجاني") },
                        placeholder = { Text("sk-or-...") },
                        singleLine = true,
                        leadingIcon = {
                            Icon(Icons.Rounded.Key, contentDescription = null, tint = accentColor)
                        },
                        trailingIcon = {
                            IconButton(onClick = { showOpenRouterKey = !showOpenRouterKey }) {
                                Icon(
                                    imageVector = if (showOpenRouterKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showOpenRouterKey) "إخفاء" else "إظهار",
                                    tint = TextSecondary
                                )
                            }
                        },
                        visualTransformation = if (showOpenRouterKey) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false
                        ),
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "هات مفتاح مجاني من openrouter.ai ← Keys، واستخدم نموذج آخره :free عشان يفضل مجاني.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    OutlinedTextField(
                        value = settings.openRouterModel,
                        onValueChange = { model ->
                            openRouterTestMessage = null
                            onUpdateSettings { it.copy(openRouterModel = model.trim()) }
                        },
                        label = { Text("نموذج OpenRouter") },
                        singleLine = true,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    isTestingOpenRouter = true
                                    openRouterTestMessage = null
                                    when (val res = AiClient.testOpenRouter(settings)) {
                                        is AiResult.Success -> {
                                            openRouterTestOk = true
                                            openRouterTestMessage = "OpenRouter شغال تمام! رده: \"${res.reply}\""
                                        }
                                        is AiResult.Error -> {
                                            openRouterTestOk = false
                                            openRouterTestMessage = res.userMessage
                                        }
                                    }
                                    isTestingOpenRouter = false
                                    usageCounts = UsageCounter.todayCounts()
                                }
                            },
                            enabled = !isTestingOpenRouter,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = accentColor),
                            border = androidx.compose.foundation.BorderStroke(1.dp, accentColor.copy(alpha = 0.5f))
                        ) {
                            if (isTestingOpenRouter) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = accentColor
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Text("اختبر OpenRouter")
                        }
                        Text(
                            text = "بيبعت طلب صغير واحد وبيتحسب في العدّاد",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    openRouterTestMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = if (openRouterTestOk) accentColor else ErrorAmber,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background((if (openRouterTestOk) accentColor else ErrorAmber).copy(alpha = 0.10f))
                                .padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }

                // 1c. Today's request counter: see the burn, don't guess it
                SettingsCard(title = "عدّاد طلبات النهاردة") {
                    Text(
                        text = "كام طلب راح فعلاً لكل مزود النهاردة. الكلام اليومي (تحية، ساعة، بطارية، فتح تطبيق...) بيرد من الجهاز ومبيتحسبش هنا.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    // Which brain actually answered last, and the
                    // order the entered keys will be tried in. A
                    // weak default no longer shadows a stronger key.
                    val brainOrder = AiClient.brainOrderLabels(settings)
                    Text(
                        text = if (AiClient.lastBrainLabel.isNotBlank()) {
                            "آخر مخ رد عليك: ${AiClient.lastBrainLabel}"
                        } else {
                            "آخر مخ رد عليك: لسه مفيش رد أونلاين من ساعة ما فتحت التطبيق"
                        },
                        color = accentColor,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Text(
                        text = if (brainOrder.isEmpty()) {
                            "ترتيب المحاولة: مفيش مفتاح أونلاين، الرد من الجهاز بس"
                        } else {
                            "ترتيب المحاولة بالمفاتيح اللي دخلتها: " +
                                brainOrder.joinToString(" ← ")
                        },
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    UsageCounter.KNOWN_PROVIDERS.forEach { providerName ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = providerName,
                                color = TextPrimary,
                                fontSize = 14.sp
                            )
                            Text(
                                text = "${usageCounts[providerName] ?: 0} طلب",
                                color = if ((usageCounts[providerName] ?: 0) > 0) {
                                    accentColor
                                } else {
                                    TextSecondary
                                },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { usageCounts = UsageCounter.todayCounts() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("تحديث العدّاد")
                        }
                        OutlinedButton(
                            onClick = {
                                UsageCounter.resetToday()
                                usageCounts = UsageCounter.todayCounts()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("تصفير عدّاد النهاردة")
                        }
                    }
                }

                // 2. Wake & Service options
                SettingsCard(title = "التشغيل والموبايل مقفول") {
                    SettingSwitchRow(
                        title = "كلمة تنبيه صوتية — والموبايل مفتوح أو مقفول",
                        subtitle = "ده الحل الأساسي دلوقتي: محرك سمع على الجهاز نفسه بيتعلم صوتك، وبيفضل سامع والموبايل مفتوح وانت في أي تطبيق أو مقفول عادي والشاشة مطفية، من غير نت ومن غير ما يحرق أي مفتاح. «يا كائني» هي الافتراضية، وتقدر كمان تختار أي كلمة من عندك تحت وتسجلها بصوتك فتصحيه هي كمان. بصراحة: هو متعلم صوتك انت في أوضتك، فصوت حد تاني أو تلفزيون عالي أو بعد عن الموبايل ممكن يخليه ميسمعش أو يصحى غلط، وظبط الحساسية تحت على حسب تجربتك. ولو فيه مكالمة أو تطبيق تاني بيسجل، كائني بيوقف السمع لوحده ويرجع لما الميكروفون يفضى.",
                        checked = settings.wakeWordEnabled,
                        accentColor = accentColor,
                        onCheckedChange = { enabled ->
                            onUpdateSettings {
                                it.copy(
                                    wakeWordEnabled = enabled,
                                    serviceEnabledByUser = true
                                )
                            }
                        }
                    )

                    if (settings.wakeWordEnabled) {
                        Text(
                            text = when {
                                uiState.isEnrollingWakeWord -> uiState.wakeEnrollmentMessage
                                uiState.wakeTemplateCount == 0 ->
                                    "لسه متعلمش صوتك. دوس الزرار وقول «يا كائني» بصوتك الطبيعي، وكررها ٣ مرات."
                                uiState.wakeTemplateCount < 3 ->
                                    "اتعلم ${uiState.wakeTemplateCount} من ٣ عينات. كمل تسجيل عشان يسمعك بثقة."
                                else ->
                                    "اتعلم صوتك (${uiState.wakeTemplateCount} عينات) وبيسمع «يا كائني» على الجهاز."
                            },
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        if (uiState.wakeEnrollmentMessage.isNotBlank() &&
                            !uiState.isEnrollingWakeWord
                        ) {
                            Text(
                                text = uiState.wakeEnrollmentMessage,
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                        Button(
                            onClick = { onEnrollWakeWord(WakePhrase.KAENI) },
                            enabled = !uiState.isEnrollingWakeWord,
                            colors = ButtonDefaults.buttonColors(containerColor = accentColor),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (uiState.isEnrollingWakeWord &&
                                    uiState.wakeEnrollingPhraseName == "يا كائني"
                                ) {
                                    "بيسمعك… قول «يا كائني»"
                                } else {
                                    "سجل صوتي: «يا كائني» (${uiState.wakeTemplateCount}/٣)"
                                },
                                color = Color.Black,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (uiState.wakeTemplateCount > 0) {
                            OutlinedButton(
                                onClick = { onClearWakeTemplates(WakePhrase.KAENI) },
                                enabled = !uiState.isEnrollingWakeWord,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("امسح عينات «يا كائني» وابدأ من جديد")
                            }
                        }
                        // User-chosen wake phrase: name it, enroll it.
                        Text(
                            text = "كلمتك انت",
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "اختار أي كلمة تناديه بيها وسجلها بصوتك ٣ مرات، وهتصحيه والموبايل مفتوح أو مقفول زي «يا كائني» بالظبط. «يا كو» دي مجرد مثال، غيّر الاسم لأي كلمة تعجبك. ملحوظة: الكلمة القصيرة قوي شبه كلام عادي كتير، فعتبة سماعها مشددة تلقائياً عشان ميصحاش غلط، ولو غيّرت الكلمة بعد التسجيل امسح عيناتها وسجل من جديد.",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        OutlinedTextField(
                            value = settings.customWakePhraseName,
                            onValueChange = { name ->
                                onUpdateSettings { it.copy(customWakePhraseName = name) }
                            },
                            label = { Text("اسم كلمة التنبيه بتاعتك") },
                            placeholder = { Text("يا كو") },
                            singleLine = true,
                            colors = kaeniTextFieldColors(accentColor),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = when {
                                uiState.wakeCustomTemplateCount == 0 ->
                                    "لسه مسجلتش «${settings.customWakePhraseName.ifBlank { "يا كو" }}». دوس الزرار وقولها بصوتك الطبيعي، وكررها ٣ مرات."
                                uiState.wakeCustomTemplateCount < 3 ->
                                    "اتعلم ${uiState.wakeCustomTemplateCount} من ٣ عينات لـ«${settings.customWakePhraseName.ifBlank { "يا كو" }}». كمل تسجيل عشان يسمعك بثقة."
                                else ->
                                    "اتعلم «${settings.customWakePhraseName.ifBlank { "يا كو" }}» بصوتك (${uiState.wakeCustomTemplateCount} عينات) وبيسمعها على الجهاز."
                            },
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        Button(
                            onClick = { onEnrollWakeWord(WakePhrase.CUSTOM) },
                            enabled = !uiState.isEnrollingWakeWord,
                            colors = ButtonDefaults.buttonColors(containerColor = accentColor),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (uiState.isEnrollingWakeWord &&
                                    uiState.wakeEnrollingPhraseName != "يا كائني"
                                ) {
                                    "بيسمعك… قول «${settings.customWakePhraseName.ifBlank { "يا كو" }}»"
                                } else {
                                    "سجل كلمتي: «${settings.customWakePhraseName.ifBlank { "يا كو" }}» (${uiState.wakeCustomTemplateCount}/٣)"
                                },
                                color = Color.Black,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (uiState.wakeCustomTemplateCount > 0) {
                            OutlinedButton(
                                onClick = { onClearWakeTemplates(WakePhrase.CUSTOM) },
                                enabled = !uiState.isEnrollingWakeWord,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("امسح عينات كلمتي وابدأ من جديد")
                            }
                        }
                        SettingSlider(
                            label = "حساسية سماع كلمة التنبيه",
                            valueText = "${(settings.wakeSensitivity * 100).roundToInt()}%",
                            value = settings.wakeSensitivity,
                            range = 0f..1f,
                            accentColor = accentColor,
                            onValueChange = { v ->
                                onUpdateSettings { it.copy(wakeSensitivity = v) }
                            }
                        )
                        Text(
                            text = "الحساسية دي للكلمتين مع بعض، وكلمتك لو قصيرة عتبتها مشددة زيادة لوحدها. لو بيصحى لوحده من كلام حواليه قلل الحساسية، ولو بينادي ومبيسمعكش زودها أو سجل عينات زيادة من نفس المكان اللي هتناديه منه.",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }

                    SettingSwitchRow(
                        title = "وضع المكتب — كائني هو شاشة القفل (اختياري)",
                        subtitle = "خيار إضافي بس، مش لازم بعد كلمة التنبيه. الشاشة بتفضل صاحية على وش كائني النايم بسطوع واطي والموبايل مبيتقفلش فعلياً. لو دوست باور الوش هيرجع فوق القفل، ولو دوست باور تاني بسرعة هيتقفل بجد. الأحسن وهو على الشاحن.",
                        checked = settings.deskModeEnabled,
                        accentColor = accentColor,
                        onCheckedChange = { enabled ->
                            onUpdateSettings {
                                it.copy(
                                    deskModeEnabled = enabled,
                                    serviceEnabledByUser = true
                                )
                            }
                        }
                    )

                    SettingSwitchRow(
                        title = "خدمة الخلفية (Foreground Service)",
                        subtitle = if (uiState.isServiceRunning) "شغالة دلوقتي عشان كائني يفضل جاهز" else "متوقفة",
                        checked = uiState.isServiceRunning,
                        accentColor = accentColor,
                        onCheckedChange = onToggleService
                    )

                    if (settings.wakeWordEnabled || settings.deskModeEnabled) {
                        OutlinedTextField(
                            value = settings.wakeWords,
                            onValueChange = { words -> onUpdateSettings { it.copy(wakeWords = words) } },
                            label = { Text("كلمات بديلة والشاشة منورة (قبل تسجيل صوتك)") },
                            singleLine = true,
                            colors = kaeniTextFieldColors(accentColor),
                            modifier = Modifier.fillMaxWidth()
                        )
                        SettingSwitchRow(
                            title = "إيقاظ الشاشة وقت النداء",
                            subtitle = "ينوّر وش كائني فوق شاشة القفل أول ما تناديه",
                            checked = settings.wakeScreenOnCall,
                            accentColor = accentColor,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(wakeScreenOnCall = v) } }
                        )
                    }

                    Text(
                        text = "عشان كائني يفضل صاحي ويسمعك والموبايل مقفول، خصوصاً على شاومي (MIUI/HyperOS بيقتل التطبيقات في الخلفية)، اعمل الخطوات دي مرة واحدة:",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )

                    PermissionButton(
                        granted = isBatteryUnrestricted,
                        grantedText = "١- مستثنى من توفير البطارية ✓",
                        requestText = "١- السماح بالعمل بدون إيقاف (استثناء البطارية)",
                        accentColor = accentColor,
                        onClick = onRequestBatteryExemption
                    )

                    PermissionButton(
                        granted = canDrawOverlays,
                        grantedText = "٢- الظهور فوق التطبيقات مفعّل ✓",
                        requestText = "٢- السماح بالظهور فوق التطبيقات وفوق شاشة القفل",
                        accentColor = accentColor,
                        onClick = onRequestOverlayPermission
                    )

                    PermissionButton(
                        granted = false,
                        grantedText = "",
                        requestText = "٣- فتح إعدادات التطبيق (بدء تلقائي + بطارية بدون قيود)",
                        accentColor = accentColor,
                        onClick = onOpenAppSettings
                    )

                    PermissionButton(
                        granted = canUseFullScreenIntent,
                        grantedText = "٤- إشعارات بملء الشاشة مفعّلة ✓",
                        requestText = "٤- السماح بإشعارات بملء الشاشة (عشان الوش يرجع فوق القفل)",
                        accentColor = accentColor,
                        onClick = onRequestFullScreenIntent
                    )

                    Text(
                        text = "في صفحة إعدادات التطبيق اللي هتفتح من الزرار التالت:\n" +
                            "• فعّل «البدء التلقائي» (Autostart) لو موجود.\n" +
                            "• ادخل «البطارية» أو «توفير البطارية» واختار «بدون قيود» (No restrictions).\n" +
                            "• على شاومي كمان: «الأذونات الأخرى» ← فعّل «الظهور على شاشة القفل» و«عرض النوافذ المنبثقة أثناء العمل في الخلفية» لو موجودين، دول اللي بيمنعوا الوش يطلع فوق القفل.\n" +
                            "• ومتشيلش كائني من الشاشات الأخيرة (Recents) وانت عايزه صاحي، ولو شيلته هيرجع لوحده طالما الخطوات اللي فوق معمولة.\n" +
                            "بعدها فعّل «كلمة تنبيه صوتية» فوق وسجل «يا كائني» وكلمتك ٣ مرات لكل واحدة، وناديه بأي واحدة والموبايل مفتوح وانت في أي تطبيق أو مقفول بالباور عادي: الوش هيطلع ويسمع أمرك. وضع المكتب اختياري لو عايز الوش صاحي على طول.",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )

                    SettingSwitchRow(
                        title = "التحكم في الموبايل (الخرايط، أوبر، البرامج)",
                        subtitle = "جرّب تقوله: «افتحلي الخريطة على مدينة نصر»، «افتح أوبر على مطار القاهرة»، «افتح واتساب»، «صحّيني الساعة 7»، أو «اعمل تايمر 10 دقايق».",
                        checked = settings.phoneActionsEnabled,
                        accentColor = accentColor,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(phoneActionsEnabled = v) } }
                    )
                }

                // Face shape picker with interactive live hero preview (drawn in code).
                SettingsCard(title = "شكل وش كائني والأنيميشن") {
                    Text(
                        text = "اختار شكل الوش وجرّب أنيميشن كل حالة وتعبيراته لايف هنا. اختيارك بيتحفظ ومش بيتمسح مع التحديث.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    var previewState by remember { mutableStateOf(RobotState.LISTENING) }
                    var previewMood by remember { mutableStateOf(RobotMood.HAPPY) }
                    var previewTapKey by remember { mutableStateOf(0) }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(172.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(OledBlack)
                            .border(1.dp, accentColor.copy(alpha = 0.22f), RoundedCornerShape(16.dp))
                            .clickable { previewTapKey++ }
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        RobotFace(
                            state = previewState,
                            accentColor = accentColor,
                            rmsLevel = when (previewState) {
                                RobotState.SPEAKING -> 0.72f
                                RobotState.LISTENING -> 0.42f
                                else -> 0f
                            },
                            mood = previewMood,
                            style = settings.faceStyle,
                            circadianNightTint = settings.circadianNightTintEnabled,
                            tapPulseKey = previewTapKey
                        )
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val presets = listOf(
                            Triple("نايم", RobotState.SLEEPING, RobotMood.NEUTRAL),
                            Triple("بيسمع", RobotState.LISTENING, RobotMood.NEUTRAL),
                            Triple("بيفكر", RobotState.THINKING, RobotMood.CURIOUS),
                            Triple("بيتكلم", RobotState.SPEAKING, RobotMood.HAPPY),
                            Triple("بيضحك", RobotState.SPEAKING, RobotMood.LAUGHING),
                            Triple("حب", RobotState.SPEAKING, RobotMood.LOVE),
                            Triple("مستغرب", RobotState.LISTENING, RobotMood.SURPRISED),
                            Triple("خطأ", RobotState.ERROR, RobotMood.SAD)
                        )
                        presets.forEach { (label, st, md) ->
                            val active = previewState == st && previewMood == md
                            FilterChip(
                                selected = active,
                                onClick = {
                                    previewState = st
                                    previewMood = md
                                    previewTapKey++
                                },
                                label = { Text(label, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = accentColor.copy(alpha = 0.22f),
                                    selectedLabelColor = accentColor,
                                    containerColor = SurfaceElevated,
                                    labelColor = TextSecondary
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = active,
                                    selectedBorderColor = accentColor.copy(alpha = 0.7f),
                                    borderColor = BorderSubtle
                                )
                            )
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FaceStyle.entries.forEach { style ->
                            val selected = settings.faceStyle == style
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .width(96.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) accentColor.copy(alpha = 0.14f) else SurfaceElevated)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) accentColor else BorderSubtle,
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable {
                                        onUpdateSettings { it.copy(faceStyle = style) }
                                        previewTapKey++
                                    }
                                    .padding(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(58.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(OledBlack),
                                    contentAlignment = Alignment.Center
                                ) {
                                    RobotFace(
                                        state = previewState,
                                        accentColor = accentColor,
                                        rmsLevel = if (previewState == RobotState.SPEAKING) 0.5f else 0.25f,
                                        mood = previewMood,
                                        style = style
                                    )
                                }
                                Text(
                                    text = style.label,
                                    color = if (selected) TextPrimary else TextSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }

                // 3. Appearance (Robot Face Accent)
                SettingsCard(title = "لون وش كائني") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        AccentOptions.forEach { (hex, name) ->
                            val swatch = parseHexColor(hex)
                            val selected = settings.accentHex.equals(hex, ignoreCase = true)
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.clickable {
                                    onUpdateSettings { it.copy(accentHex = hex) }
                                }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(swatch.copy(alpha = if (selected) 1f else 0.72f))
                                        .border(
                                            width = if (selected) 2.5.dp else 1.dp,
                                            color = if (selected) Color.White else BorderSubtle,
                                            shape = CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (selected) {
                                        Icon(
                                            Icons.Rounded.Check,
                                            contentDescription = name,
                                            tint = Color.Black,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = name,
                                    color = if (selected) TextPrimary else TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                // 4. Display & Brightness
                SettingsCard(title = "الشاشة والسطوع (Always On Display)") {
                    SettingSlider(
                        label = "سطوع وقت النوم",
                        valueText = "${(settings.sleepBrightness * 100).roundToInt()}%",
                        value = settings.sleepBrightness,
                        range = 0.01f..0.40f,
                        accentColor = accentColor,
                        onValueChange = { v -> onUpdateSettings { it.copy(sleepBrightness = v) } }
                    )

                    SettingSlider(
                        label = "سطوع وقت الكلام",
                        valueText = "${(settings.awakeBrightness * 100).roundToInt()}%",
                        value = settings.awakeBrightness,
                        range = 0.30f..1.0f,
                        accentColor = accentColor,
                        onValueChange = { v -> onUpdateSettings { it.copy(awakeBrightness = v) } }
                    )

                    SettingSwitchRow(
                        title = "إظهار النص على الشاشة",
                        subtitle = "يعرض كلامك ورد كائني تحت الوش",
                        checked = settings.showCaptions,
                        accentColor = accentColor,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(showCaptions = v) } }
                    )

                    SettingSwitchRow(
                        title = "حماية شاشة OLED من التطبيع",
                        subtitle = "تحريك خفيف غير ملحوظ كل دقيقة وقت النوم",
                        checked = settings.burnInShiftEnabled,
                        accentColor = accentColor,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(burnInShiftEnabled = v) } }
                    )
                }

                // 5. Voice: Gemini TTS (user's free key) by default,
                // tiny-voca offline fallback, device voice last.
                // No Microsoft/Edge voice, ever.
                SettingsCard(title = "الصوت") {
                    Text(
                        text = "المحرّك الحالي: ${uiState.activeVoiceEngineLabel}",
                        color = accentColor,
                        fontSize = 12.sp
                    )
                    Text(
                        text = "الافتراضي: صوت Gemini بمفتاحك المجاني (صفر تكلفة " +
                            "جوه حدّه المجاني) طول ما فيه مفتاح Gemini ونت. " +
                            "لو النت قطع أو الحد خلص (429) أو حصل فشل، بيقع " +
                            "للصوت المصري الأوفلاين tiny-voca على الموبايل، " +
                            "وبعده صوت الجهاز — من غير تبديل صوت في نص الجملة. " +
                            "اختيارك الصريح لأي صوت تحت بيتلغي بيه الافتراضي ده. " +
                            "بصراحة: جودة Gemini بالمصري لسه محتاجة تجربتك بمفتاحك، " +
                            "مش وعد مني.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    SettingSwitchRow(
                        title = "صوت Gemini بالمفتاح المجاني (الافتراضي مع مفتاح ونت)",
                        subtitle = GeminiTts.statusLabel(),
                        checked = settings.useGeminiTts,
                        accentColor = accentColor,
                        onCheckedChange = { v ->
                            onUpdateSettings {
                                it.copy(
                                    useGeminiTts = v,
                                    geminiTtsChoiceExplicit = true,
                                    voiceEngine = if (v) VoiceEngine.GEMINI
                                    else it.voiceEngine
                                )
                            }
                        }
                    )
                    Text(
                        text = "نموذج Gemini TTS",
                        color = TextSecondary, fontSize = 12.sp
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "gemini-3.8-flash-lite-tts",
                            "gemini-3.8-flash-tts"
                        ).forEach { model ->
                            FilterChip(
                                selected = settings.geminiTtsModel == model,
                                onClick = {
                                    onUpdateSettings {
                                        it.copy(
                                            geminiTtsModel = model,
                                            geminiTtsChoiceExplicit = true
                                        )
                                    }
                                },
                                label = { Text(model, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = accentColor.copy(alpha = 0.18f),
                                    selectedLabelColor = accentColor
                                )
                            )
                        }
                    }
                    OutlinedTextField(
                        value = settings.geminiTtsModel,
                        onValueChange = { v ->
                            onUpdateSettings {
                                it.copy(
                                    geminiTtsModel = v,
                                    geminiTtsChoiceExplicit = true
                                )
                            }
                        },
                        label = { Text("نموذج Gemini TTS (قابل للتعديل)") },
                        singleLine = true,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "صوت Gemini (اسم الصوت الجاهز)",
                        color = TextSecondary, fontSize = 12.sp
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda")
                            .forEach { voice ->
                                FilterChip(
                                    selected = settings.geminiTtsVoice == voice,
                                    onClick = {
                                        onUpdateSettings {
                                            it.copy(
                                                geminiTtsVoice = voice,
                                                geminiTtsChoiceExplicit = true
                                            )
                                        }
                                    },
                                    label = { Text(voice, fontSize = 11.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = accentColor.copy(alpha = 0.18f),
                                        selectedLabelColor = accentColor
                                    )
                                )
                            }
                    }
                    OutlinedTextField(
                        value = settings.geminiTtsVoice,
                        onValueChange = { v ->
                            onUpdateSettings {
                                it.copy(
                                    geminiTtsVoice = v,
                                    geminiTtsChoiceExplicit = true
                                )
                            }
                        },
                        label = { Text("اسم صوت Gemini") },
                        singleLine = true,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = settings.geminiTtsStyle,
                        onValueChange = { v ->
                            onUpdateSettings {
                                it.copy(
                                    geminiTtsStyle = v,
                                    geminiTtsChoiceExplicit = true
                                )
                            }
                        },
                        label = { Text("أسلوب نطق Gemini (تعليمة قبل النص)") },
                        minLines = 2,
                        maxLines = 3,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "الصوت المصري الأوفلاين (tiny-voca) هو البديل من غير " +
                            "نت ومن غير مفتاح بعد تحميله مرة واحدة (حوالي ٢٧ ميجا).",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )

                    if (uiState.offlineVoiceDownloading) {
                        Text(
                            text = "بينزّل… ${(uiState.offlineVoiceProgress * 100).roundToInt()}٪",
                            color = accentColor,
                            fontSize = 13.sp
                        )
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { uiState.offlineVoiceProgress },
                            color = accentColor,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (!uiState.offlineVoiceDownloaded) {
                        Button(
                            onClick = onDownloadOfflineVoice,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentColor,
                                contentColor = OledBlack
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "حمّل الصوت المصري الأوفلاين (حوالي ٢٧ ميجا)",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "الصوت الأوفلاين موجود على الموبايل",
                                color = accentColor,
                                fontSize = 12.sp
                            )
                            TextButton(onClick = onDeleteOfflineVoice) {
                                Text("امسحه من الموبايل", fontSize = 12.sp, color = ErrorAmber)
                            }
                        }
                    }
                    if (uiState.offlineVoiceMessage.isNotBlank()) {
                        Text(
                            text = uiState.offlineVoiceMessage,
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }

                    Text(
                        text = "اختار الصوت",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    VoiceEngine.entries.forEach { engine ->
                        val selected = settings.voiceEngine == engine
                        val needsDownload =
                            (engine == VoiceEngine.OFFLINE_MALE ||
                                engine == VoiceEngine.OFFLINE_FEMALE) &&
                                !uiState.offlineVoiceDownloaded
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (selected) accentColor.copy(alpha = 0.14f)
                                    else SurfaceElevated
                                )
                                .border(
                                    1.dp,
                                    if (selected) accentColor.copy(alpha = 0.5f)
                                    else BorderSubtle,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    onUpdateSettings {
                                        it.copy(
                                            voiceEngine = engine,
                                            // Explicit choice: picking
                                            // Gemini turns it on, picking
                                            // anything else turns the
                                            // Gemini default off.
                                            useGeminiTts =
                                                engine == VoiceEngine.GEMINI,
                                            geminiTtsChoiceExplicit = true
                                        )
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = engine.label,
                                    color = if (selected) accentColor else TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) {
                                        FontWeight.Bold
                                    } else {
                                        FontWeight.Normal
                                    }
                                )
                                if (engine == VoiceEngine.GEMINI) {
                                    Text(
                                        text = "محتاج مفتاح Gemini ونت؛ البديل الأوفلاين ثم الجهاز",
                                        color = TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                if (needsDownload) {
                                    Text(
                                        text = "هيشتغل بعد ما تحمّل الصوت، ولحد كده صوت الجهاز",
                                        color = TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { onTestVoice(engine) },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = accentColor
                                ),
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp, accentColor.copy(alpha = 0.5f)
                                )
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.VolumeUp,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("عينة", fontSize = 12.sp)
                            }
                        }
                    }
                    if (uiState.errorMessage.isNotBlank()) {
                        Text(
                            text = uiState.errorMessage,
                            color = ErrorAmber,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(ErrorAmber.copy(alpha = 0.10f))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        )
                    }
                    if (uiState.ttsLocaleLabel.isNotBlank()) {
                        Text(
                            text = "صوت الجهاز: ${uiState.ttsLocaleLabel}",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                    SettingSlider(
                        label = "سرعة الكلام",
                        valueText = String.format("%.2fx", settings.speechRate),
                        value = settings.speechRate,
                        range = 0.7f..1.4f,
                        accentColor = accentColor,
                        onValueChange = { v -> onUpdateSettings { it.copy(speechRate = v) } }
                    )
                    SettingSlider(
                        label = "نبرة صوت الجهاز (Pitch)",
                        valueText = String.format("%.2fx", settings.speechPitch),
                        value = settings.speechPitch,
                        range = 0.75f..1.4f,
                        accentColor = accentColor,
                        onValueChange = { v -> onUpdateSettings { it.copy(speechPitch = v) } }
                    )
                    SettingSlider(
                        label = "الانتظار قبل الرجوع للنوم",
                        valueText = String.format("%.1f ثانية", settings.returnToSleepDelayMs / 1000f),
                        value = settings.returnToSleepDelayMs / 1000f,
                        range = 0.5f..6.0f,
                        accentColor = accentColor,
                        onValueChange = { sec ->
                            onUpdateSettings { it.copy(returnToSleepDelayMs = (sec * 1000f).toLong()) }
                        }
                    )
                }

                // 6. Persona & Memory
                SettingsCard(title = "شخصية كائني والذاكرة") {
                    OutlinedTextField(
                        value = settings.systemPrompt,
                        onValueChange = { p -> onUpdateSettings { it.copy(systemPrompt = p) } },
                        label = { Text("تعليمات الشخصية (System Prompt)") },
                        minLines = 3,
                        maxLines = 6,
                        colors = kaeniTextFieldColors(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = {
                                onUpdateSettings { it.copy(systemPrompt = KaeniSettings.DEFAULT_SYSTEM_PROMPT) }
                            }
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = TextSecondary)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("استرجاع الافتراضي", color = TextSecondary, fontSize = 12.sp)
                        }

                        TextButton(
                            onClick = {
                                onClearHistory()
                                historyClearedFlag = true
                            }
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp), tint = accentColor)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (historyClearedFlag) "اتمسحت الذاكرة ✓" else "مسح سياق المحادثة",
                                color = accentColor,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                SettingsCard(title = "نسخة احتياطية (تصدير / استيراد)") {
                    Text(
                        text = "احفظ إعداداتك ومفاتيحك وذاكرتك وعينات الصحيان في ملف واحد، " +
                            "واسترجعها بعد أي إعادة تثبيت. التحميلات الكبيرة مش جوه الملف " +
                            "وبيبان لك إيه منها ناقص. خلي بالك: الملف فيه مفاتيحك، " +
                            "فاحفظه في مكان أمين وما تبعتهوش لحد.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { exportLauncher.launch("kaeni-backup.zip") },
                            enabled = !backupBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentColor,
                                contentColor = OledBlack
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("صدّر نسخة احتياطية", fontWeight = FontWeight.Medium)
                        }
                        OutlinedButton(
                            onClick = {
                                importLauncher.launch(
                                    arrayOf("application/zip", "application/octet-stream")
                                )
                            },
                            enabled = !backupBusy,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("استرجع نسخة", color = TextPrimary)
                        }
                    }
                    if (backupBusy) {
                        CircularProgressIndicator(
                            color = accentColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    backupMessage?.let { msg ->
                        Text(text = msg, color = TextSecondary, fontSize = 12.sp)
                    }
                }

                SettingsCard(title = "مجلد التحميلات الخارجي") {
                    Text(
                        text = "التحميلات الكبيرة (المخ المصري حوالي ٩٨٦ ميجا، " +
                            "السماع حوالي ٧٣، الصوت حوالي ٢٧) تتحفظ في مجلد " +
                            "تختاره بره بيانات التطبيق، فلو مسحت كائني وثبّته " +
                            "تاني يلاقيها جاهزة من غير ما يعيد تحميلها ويسحب " +
                            "من الباقة. اختار المجلد مرة واحدة، وبعد أي إعادة " +
                            "تثبيت اختار نفس المجلد فيسترجع كل حاجة محلياً. " +
                            "كل تحميل جديد بيتحفظ فيه لوحده بعد ما يخلص.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { vaultLauncher.launch(null) },
                            enabled = !vaultBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentColor,
                                contentColor = OledBlack
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                if (vaultChosen) "غيّر المجلد" else "اختار مجلد التحميلات",
                                fontWeight = FontWeight.Medium
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                vaultBusy = true
                                scope.launch {
                                    vaultMessage = try {
                                        withContext(Dispatchers.IO) {
                                            ModelVault.syncAll(backupContext).summary()
                                        }
                                    } catch (e: Exception) {
                                        "ما كملش: ${e.message ?: "خطأ غير معروف"}"
                                    }
                                    vaultBusy = false
                                }
                            },
                            enabled = !vaultBusy && vaultChosen,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("زامن دلوقتي", color = TextPrimary)
                        }
                    }
                    if (vaultBusy) {
                        CircularProgressIndicator(
                            color = accentColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    vaultMessage?.let { msg ->
                        Text(text = msg, color = TextSecondary, fontSize = 12.sp)
                    }
                }

                // Assistant extras: memory, WhatsApp by name,
                // notifications, Roborock / smart home.
                AssistantSettingsCards(accentColor, uiState, settings)

                // Start/Return CTA
                Button(
                    onClick = onBack,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SurfaceElevated,
                        contentColor = TextPrimary
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("رجوع لشاشة كائني", fontWeight = FontWeight.Medium)
                }

                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

/** Full-width permission row: amber with a key while missing,
 *  accent with a check once granted. */
@Composable
private fun PermissionButton(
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
        Text(
            text = if (granted) grantedText else requestText,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun SettingsCard(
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
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accentColor: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, color = TextPrimary, fontSize = 14.sp)
            Text(text = subtitle, color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF001C1A),
                checkedTrackColor = accentColor,
                uncheckedTrackColor = SurfaceElevated,
                uncheckedThumbColor = TextSecondary
            )
        )
    }
}

@Composable
private fun SettingSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    accentColor: Color,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, color = TextPrimary, fontSize = 13.sp)
            Text(text = valueText, color = accentColor, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = accentColor,
                activeTrackColor = accentColor,
                inactiveTrackColor = BorderSubtle
            )
        )
    }
}

@Composable
private fun kaeniTextFieldColors(accentColor: Color) = OutlinedTextFieldDefaults.colors(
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