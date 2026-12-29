package com.lazysubx.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lazysubx.app.data.SettingsRepository
import com.lazysubx.app.data.ProcessingMode
import com.lazysubx.app.data.SourceLanguageFocus
import com.lazysubx.app.data.TranslationProvider
import com.lazysubx.app.data.UserSettings
import com.lazysubx.app.network.AsrClient
import com.lazysubx.app.network.TestResult
import com.lazysubx.app.network.TranslatorClient
import com.lazysubx.app.service.LiveSubtitleService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var repo: SettingsRepository
    private val asrClient = AsrClient()
    private val translatorClient = TranslatorClient()

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { requestMediaProjection() }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val intent = Intent(this, LiveSubtitleService::class.java).apply {
                putExtra(LiveSubtitleService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(LiveSubtitleService.EXTRA_RESULT_DATA, res.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "ต้องอนุญาตจับเสียงสื่อเพื่อใช้งานซับสด", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = SettingsRepository(applicationContext)

        setContent {
            LazySubxTheme {
                LazySubxApp(
                    repo = repo,
                    asrClient = asrClient,
                    translatorClient = translatorClient,
                    onStartLive = { startLiveFlow() },
                    onStopLive = {
                        startService(Intent(this, LiveSubtitleService::class.java).setAction(LiveSubtitleService.ACTION_STOP))
                    },
                    onToggleLock = {
                        startService(Intent(this, LiveSubtitleService::class.java).setAction(LiveSubtitleService.ACTION_TOGGLE_LOCK))
                    },
                    onToggleBubble = {
                        startService(Intent(this, LiveSubtitleService::class.java).setAction(LiveSubtitleService.ACTION_TOGGLE_BUBBLE))
                    }
                )
            }
        }
    }

    private fun startLiveFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "กรุณาเปิดสิทธิ์ 'แสดงทับแอปอื่น' ให้ Lazy-Subx", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        audioPermLauncher.launch(perms)
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}

private val BgDark = Color(0xFF0B0F19)
private val CardDark = Color(0xFF131A2A)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentIndigo = Color(0xFF6366F1)
private val SuccessGreen = Color(0xFF10B981)
private val DangerRed = Color(0xFFEF4444)

@Composable
fun LazySubxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = AccentCyan,
            secondary = AccentIndigo,
            background = BgDark,
            surface = CardDark,
            onBackground = Color.White,
            onSurface = Color.White,
        ),
        content = content
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LazySubxApp(
    repo: SettingsRepository,
    asrClient: AsrClient,
    translatorClient: TranslatorClient,
    onStartLive: () -> Unit,
    onStopLive: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleBubble: () -> Unit,
) {
    val settings by repo.settings.collectAsState()
    val liveState by LiveSubtitleService.liveState.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val exportSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                it.write(repo.exportSettingsJson())
            } ?: error("ไม่สามารถเขียนไฟล์ได้")
            Toast.makeText(context, "ส่งออกการตั้งค่าเรียบร้อย", Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(context, "ส่งออกไม่สำเร็จ: ${it.message}", Toast.LENGTH_LONG).show() }
    }
    val importSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) runCatching {
            val json = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("ไม่สามารถอ่านไฟล์ได้")
            repo.importSettingsJson(json)
            Toast.makeText(context, "นำเข้าการตั้งค่าเรียบร้อย", Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(context, "นำเข้าไม่สำเร็จ: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BgDark),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(if (liveState.isRunning) SuccessGreen else AccentCyan)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Lazy-Subx", fontWeight = FontWeight.Bold, fontSize = 19.sp, color = Color.White)
                            Text("Live Media Subtitle · JP/ZH → ไทยธรรมชาติ", fontSize = 11.sp, color = Color(0xFF94A3B8))
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Rounded.Subtitles, null) },
                    label = { Text("หน้าหลัก") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Rounded.Tune, null) },
                    label = { Text("ASR & แปลภาษา") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Rounded.Layers, null) },
                    label = { Text("หน้าต่างลอย") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Rounded.SettingsBackupRestore, null) },
                    label = { Text("สำรองตั้งค่า") }
                )
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> HomeTab(settings, liveState, repo, onStartLive, onStopLive, onToggleLock, onToggleBubble)
                1 -> ApiAndPromptTab(settings, repo, asrClient, translatorClient)
                2 -> OverlaySettingsTab(settings, repo)
                3 -> SettingsBackupTab(
                    onExport = { exportSettingsLauncher.launch("lazy-subx-settings.json") },
                    onImport = { importSettingsLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                )
            }
        }
    }
}

@Composable
private fun HomeTab(
    settings: UserSettings,
    liveState: com.lazysubx.app.service.LiveState,
    repo: SettingsRepository,
    onStartLive: () -> Unit,
    onStopLive: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleBubble: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.linearGradient(
                        if (liveState.isRunning) listOf(Color(0xFF064E3B), Color(0xFF0F172A))
                        else listOf(Color(0xFF1E293B), Color(0xFF1E1B4B))
                    )
                )
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(22.dp))
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (liveState.isRunning) "กำลังแปลซับสดอยู่" else "พร้อมเริ่มถอดเสียงสื่อ",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    when (settings.processingMode) {
                        ProcessingMode.FUNVOICE_GEMINI -> "Fun-voice ASR → Gemini แปลไทย"
                        ProcessingMode.GEMINI_AUDIO_GEMINI -> "Gemini Audio ASR → Gemini แปลไทย"
                        ProcessingMode.GEMINI_LIVE -> "Gemini Live Translate · เสียงสด → ไทย"
                        ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW -> "Gemini 3.5 Live Translate Preview · เสียงสด → ไทย"
                    },
                    fontSize = 12.sp,
                    color = Color(0xFFCBD5E1)
                )
                Button(
                    onClick = { if (liveState.isRunning) onStopLive() else onStartLive() },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (liveState.isRunning) DangerRed else AccentCyan,
                        contentColor = if (liveState.isRunning) Color.White else Color(0xFF082F49)
                    )
                ) {
                    Icon(if (liveState.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (liveState.isRunning) "หยุดซับไตเติลลอย" else "เริ่มแสดงซับไตเติลลอย",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                }

                if (liveState.isRunning) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = onToggleLock, modifier = Modifier.weight(1f)) {
                            Icon(if (liveState.isLocked) Icons.Rounded.LockOpen else Icons.Rounded.Lock, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (liveState.isLocked) "ปลดล็อกสัมผัส" else "ล็อกทะลุจอ", fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = onToggleBubble, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.PictureInPictureAlt, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("ย่อเป็นปุ่มลอย", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        SectionCard("ระบบถอดเสียงและแปลภาษา · เลือกโหมดทดสอบ") {
            ProcessingMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.processingMode == mode,
                    onClick = { repo.update { it.copy(processingMode = mode) } },
                    label = { Text(mode.displayName) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Text(
                when (settings.processingMode) {
                    ProcessingMode.FUNVOICE_GEMINI -> "ถอดเสียงด้วยเซิร์ฟเวอร์ Fun-voice แล้วส่งข้อความให้ Gemini แปล"
                    ProcessingMode.GEMINI_AUDIO_GEMINI -> "ส่งเสียงจากวิดีโอให้ Gemini ถอดข้อความก่อน แล้วใช้ Gemini แปลอีกขั้น"
                    ProcessingMode.GEMINI_LIVE -> "ทดลอง Gemini Live แปลเสียงสดโดยตรง ไม่ผ่าน ASR แยก"
                    ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW -> "ใช้ gemini-3.5-live-translate-preview แปลเสียงสดเป็นไทยโดยตรง"
                },
                color = Color(0xFF94A3B8), fontSize = 12.sp
            )
            if (settings.processingMode == ProcessingMode.GEMINI_LIVE || settings.processingMode == ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW) {
                Text("โหมดทดลอง: ต้องใช้โมเดล Live ที่บัญชี/API Key รองรับ หากเชื่อมต่อไม่ได้จะไม่สลับโหมดเงียบ ๆ", color = Color(0xFFFBBF24), fontSize = 12.sp)
            }
        }

        SectionCard("คำแปลล่าสุด") {
            Text(
                liveState.lastTranslated.ifBlank { "คำแปลภาษาไทยจะไหลแสดงที่นี่และบนหน้าต่างลอย" },
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun ApiAndPromptTab(
    settings: UserSettings,
    repo: SettingsRepository,
    asrClient: AsrClient,
    translatorClient: TranslatorClient,
) {
    val scope = rememberCoroutineScope()

    var geminiModel by remember(settings.geminiModel) { mutableStateOf(settings.geminiModel) }
    var geminiLiveModel by remember(settings.geminiLiveModel) { mutableStateOf(settings.geminiLiveModel) }
    var geminiLiveTranslatePreviewModel by remember(settings.geminiLiveTranslatePreviewModel) { mutableStateOf(settings.geminiLiveTranslatePreviewModel) }
    var geminiApiKey by remember(settings.geminiApiKey) { mutableStateOf(settings.geminiApiKey) }
    var showGeminiKey by remember { mutableStateOf(false) }
    var geminiTesting by remember { mutableStateOf(false) }
    var geminiTestResult by remember { mutableStateOf<TestResult?>(null) }

    var prompt by remember(settings.systemPrompt) { mutableStateOf(settings.systemPrompt) }

    var asrName by remember(settings.asrName) { mutableStateOf(settings.asrName) }
    var asrEndpoint by remember(settings.asrEndpoint) { mutableStateOf(settings.asrEndpoint) }
    var asrModel by remember(settings.asrModel) { mutableStateOf(settings.asrModel) }
    var asrApiKey by remember(settings.asrApiKey) { mutableStateOf(settings.asrApiKey) }
    var asrTesting by remember { mutableStateOf(false) }
    var asrTestResult by remember { mutableStateOf<TestResult?>(null) }


    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ---- Gemini Card (Primary) ----
        SectionCard("#Gemini · ระบบแปลสด") {
            Text(
                "เลือกโหมดถอดเสียงและแปลได้จากหน้าแรก",
                color = Color.White,
                fontSize = 14.sp
            )
            Text(
                "Gemini Audio ASR ใช้ Gemini API Key เดียวกับตัวแปล ส่วน Gemini Live เป็นโหมดทดลองและขึ้นกับสิทธิ์โมเดล Live ของ API Key",
                color = Color(0xFFFBBF24),
                fontSize = 12.sp
            )
            OutlinedTextField(
                value = geminiModel,
                onValueChange = { geminiModel = it },
                label = { Text("Text translation model (gemini-3.5-flash-lite)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = geminiLiveModel,
                onValueChange = { geminiLiveModel = it },
                label = { Text("Gemini Live model (gemini-4-live-translate)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = geminiLiveTranslatePreviewModel,
                onValueChange = { geminiLiveTranslatePreviewModel = it },
                label = { Text("Gemini Live Translate Preview model") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = geminiApiKey,
                onValueChange = { geminiApiKey = it },
                label = { Text("Gemini API Key (AIza...)") },
                singleLine = true,
                visualTransformation = if (showGeminiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showGeminiKey = !showGeminiKey }) {
                        Icon(if (showGeminiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text("คำสั่งกำหนดรูปแบบคำแปลภาษาไทย (Gemini)") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth()
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        repo.update {
                            it.copy(
                                geminiModel = geminiModel.trim(),
                                geminiLiveModel = geminiLiveModel.trim(),
                                geminiLiveTranslatePreviewModel = geminiLiveTranslatePreviewModel.trim(),
                                geminiLiveEnabled = false,
                                geminiApiKey = geminiApiKey.trim(),
                                systemPrompt = prompt.trim()
                            )
                        }
                        geminiTestResult = TestResult(true, "บันทึกการตั้งค่า Gemini & Prompt แล้ว", 0)
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("บันทึก") }

                OutlinedButton(
                    enabled = !geminiTesting,
                    onClick = {
                        geminiTesting = true
                        val draft = settings.copy(
                            geminiModel = geminiModel.trim(),
                            geminiLiveModel = geminiLiveModel.trim(),
                            geminiLiveTranslatePreviewModel = geminiLiveTranslatePreviewModel.trim(),
                            geminiLiveEnabled = false,
                            geminiApiKey = geminiApiKey.trim(),
                            systemPrompt = prompt.trim()
                        )
                        scope.launch {
                            geminiTestResult = translatorClient.testConnection(draft).fold(
                                onSuccess = { com.lazysubx.app.network.TestResult(true, it, 0L) },
                                onFailure = { com.lazysubx.app.network.TestResult(false, it.message ?: it.javaClass.simpleName, 0L) }
                            )
                            geminiTesting = false
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (geminiTesting) "กำลังทดสอบ..." else "ทดสอบ") }
            }

            geminiTestResult?.let { StatusBanner(it) }
        }

        // ---- ASR Card ----
        SectionCard("#ASR · Fun-voice Asr") {
            OutlinedTextField(value = asrName, onValueChange = { asrName = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = asrEndpoint, onValueChange = { asrEndpoint = it }, label = { Text("Private server endpoint (OpenAI-compatible)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = asrModel, onValueChange = { asrModel = it }, label = { Text("ASR model") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = asrApiKey, onValueChange = { asrApiKey = it }, label = { Text("API Key (ถ้ามี)") }, singleLine = true, modifier = Modifier.fillMaxWidth())

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        repo.update {
                            it.copy(
                                asrName = asrName.trim(),
                                asrEndpoint = asrEndpoint.trim(),
                                asrModel = asrModel.trim(),
                                asrApiKey = asrApiKey.trim()
                            )
                        }
                        asrTestResult = TestResult(true, "บันทึกการตั้งค่า ASR แล้ว", 0)
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("บันทึก") }

                OutlinedButton(
                    enabled = !asrTesting,
                    onClick = {
                        asrTesting = true
                        val draft = settings.copy(
                            asrName = asrName.trim(),
                            asrEndpoint = asrEndpoint.trim(),
                            asrModel = asrModel.trim(),
                            asrApiKey = asrApiKey.trim()
                        )
                        scope.launch {
                            asrTestResult = asrClient.testConnection(draft)
                            asrTesting = false
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (asrTesting) "กำลังทดสอบ..." else "ทดสอบ") }
            }

            asrTestResult?.let { StatusBanner(it) }
        }


    }
}

@Composable
private fun OverlaySettingsTab(settings: UserSettings, repo: SettingsRepository) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SectionCard("การแสดงผลหน้าต่างลอย (ซิงก์กับหน้าต่างลอย)") {
            Text("ขนาดตัวอักษร: ${settings.fontSizeSp.toInt()} sp", fontSize = 13.sp)
            Slider(
                value = settings.fontSizeSp,
                onValueChange = { v -> repo.update { it.copy(fontSizeSp = v) } },
                valueRange = 12f..32f
            )

            Text("ความทึบพื้นหลัง: ${(settings.backgroundAlpha * 100).toInt()}%", fontSize = 13.sp)
            Slider(
                value = settings.backgroundAlpha,
                onValueChange = { v -> repo.update { it.copy(backgroundAlpha = v) } },
                valueRange = 0f..0.95f
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("แสดงต้นฉบับคู่กับคำแปล (ปิด = แปลไทยล้วน)", fontSize = 13.sp)
                Switch(
                    checked = settings.bilingual,
                    onCheckedChange = { checked -> repo.update { it.copy(bilingual = checked) } }
                )
            }

            Text("ซ่อนแถบควบคุมอัตโนมัติ: ${settings.overlayAutoHideMs / 1000} วินาที", fontSize = 13.sp)
            Slider(
                value = (settings.overlayAutoHideMs / 1000f),
                onValueChange = { sec -> repo.update { it.copy(overlayAutoHideMs = (sec.toLong() * 1000L)) } },
                valueRange = 2f..15f
            )

            OutlinedButton(
                onClick = { repo.update { it.copy(overlayX = -1, overlayY = -1, overlayWidthDp = 340, overlayHeightDp = 128) } },
                modifier = Modifier.fillMaxWidth()
            ) { Text("รีเซ็ตตำแหน่งและขนาดหน้าต่างลอย") }
        }

        SectionCard("ภาษาและเสียง (ตั้งค่าเพิ่มเติมในแอปหลัก)") {
            Text("ภาษาต้นฉบับ (Auto Detect เน้นญี่ปุ่น/จีน)", fontSize = 13.sp, color = Color(0xFF94A3B8))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SourceLanguageFocus.entries.forEach { lang ->
                    FilterChip(
                        selected = settings.sourceLanguage == lang,
                        onClick = { repo.update { it.copy(sourceLanguage = lang) } },
                        label = { Text(lang.label) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Text(
                if (settings.geminiLiveEnabled) "โหมด Live ส่งเสียงเป็นเฟรม 100 ms โดยไม่ใช้ตัวตัดช่วง ASR"
                else "ช่วงเวลาตัดเสียงส่งถอดความ: ${settings.chunkDurationMs / 1000.0} วินาที",
                fontSize = 13.sp
            )
            Slider(
                value = settings.chunkDurationMs.toFloat(),
                onValueChange = { ms -> repo.update { it.copy(chunkDurationMs = ms.toInt()) } },
                valueRange = 1500f..6000f,
                steps = 8
            )
        }
    }
}


@Composable
private fun SettingsBackupTab(onExport: () -> Unit, onImport: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SectionCard("สำรองและกู้คืนการตั้งค่า") {
            Text(
                "ส่งออกการตั้งค่าเป็นไฟล์ JSON เพื่อนำไปใช้บนอุปกรณ์นี้หรืออุปกรณ์อื่นได้",
                color = Color(0xFFCBD5E1), fontSize = 13.sp
            )
            Text(
                "หมายเหตุ: เพื่อความปลอดภัย ไฟล์สำรองจะไม่รวม API Key คุณต้องกรอก API Key ใหม่บนอุปกรณ์ปลายทาง",
                color = Color(0xFFFBBF24), fontSize = 12.sp
            )
            Button(onClick = onExport, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.FileUpload, null)
                Spacer(Modifier.width(8.dp))
                Text("Export Settings")
            }
            OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.FileDownload, null)
                Spacer(Modifier.width(8.dp))
                Text("Import Settings")
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CardDark)
            .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = AccentCyan)
        content()
    }
}

@Composable
private fun StatusBanner(result: TestResult) {
    val bg = if (result.success) SuccessGreen.copy(alpha = 0.16f) else DangerRed.copy(alpha = 0.16f)
    val fg = if (result.success) Color(0xFF6EE7B7) else Color(0xFFFCA5A5)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .padding(10.dp)
    ) {
        Text(result.message, color = fg, fontSize = 12.sp)
    }
}
