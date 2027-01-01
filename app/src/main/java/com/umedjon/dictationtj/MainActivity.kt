package com.umedjon.dictationtj

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.commands.VoiceCommandProcessor
import com.umedjon.dictationtj.data.AppSettings
import com.umedjon.dictationtj.data.AppThemeMode
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.data.HistoryItem
import com.umedjon.dictationtj.data.LiveLangMode
import com.umedjon.dictationtj.data.LiveThinkingLevel
import com.umedjon.dictationtj.data.MicGainMode
import com.umedjon.dictationtj.data.OverlayMode
import com.umedjon.dictationtj.data.OverlayPosition
import com.umedjon.dictationtj.data.PostDictationFocus
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.service.DictationAccessibilityService
import com.umedjon.dictationtj.service.DictationController
import com.umedjon.dictationtj.service.DictationUiState
import com.umedjon.dictationtj.tinyasr.TinyAsrModels
import com.umedjon.dictationtj.ui.DictationTheme
import com.umedjon.dictationtj.updates.AppUpdates
import com.umedjon.dictationtj.updates.PublicUpdateFiles
import com.umedjon.dictationtj.util.AudioUtils
import com.umedjon.dictationtj.util.TtsHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val selectedTab = mutableIntStateOf(0)
    private val showCommands = mutableStateOf(false)
    private var settingsOpened = false

    private val micPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) DictationController.toggleDictation(this)
        else TtsHelper.speak("Нужно разрешение на микрофон")
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val audioPickerLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) DictationController.transcribePickedAudio(this, uri)
    }

    private val exportSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val json = PrefsStore.exportSettingsJson()
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("Output stream is null")
        }.onSuccess {
            val msg = getString(R.string.backup_saved)
            TtsHelper.speak(msg)
            TtsHelper.toast(msg)
        }.onFailure { err ->
            val msg = getString(R.string.backup_save_error, err.message ?: err::class.java.simpleName)
            TtsHelper.speak(msg)
            TtsHelper.toast(msg, long = true)
        }
    }

    private val importSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("Input stream is null")
            PrefsStore.importSettingsJson(raw).getOrThrow()
        }.onSuccess { count ->
            val msg = getString(R.string.backup_restored, count)
            TtsHelper.speak(msg)
            TtsHelper.toast(msg)
        }.onFailure { err ->
            val msg = getString(R.string.backup_restore_error, err.message ?: err::class.java.simpleName)
            TtsHelper.speak(msg)
            TtsHelper.toast(msg, long = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val act = intent?.action.orEmpty()
        val cats = intent?.categories?.joinToString(",").orEmpty()
        val ref = runCatching { referrer?.host.orEmpty() }.getOrDefault("")
        val explicitSettings = isExplicitSettingsIntent(intent)
        val fromAndroidSettings = ref == "com.android.settings" || ref == "com.miui.securitycenter" || ref == "com.samsung.android.settings"

        // Jieshuo often launches a cached ComponentName (.MainActivity) with action=null
        // or ACTION_MAIN+CATEGORY_LAUNCHER (or ACTION_MAIN without extras).
        // Redirect anything except explicit settings intents straight to DictateActivity!
        if (!explicitSettings && !fromAndroidSettings) {
            settingsOpened = true
            PrefsStore.saveLaunchInfo(
                "main_redirect",
                "act=${act.ifEmpty { "null" }} cats=${cats.ifEmpty { "-" }} ref=${ref.ifEmpty { "-" }}"
            )
            startActivity(
                Intent(this, DictateActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
            finish()
            disableTransition()
            return
        }
        settingsOpened = true
        com.umedjon.dictationtj.data.PrefsStore.saveLaunchInfo(
            "settings_open",
            "act=${act.ifEmpty { "null" }} cats=${cats.ifEmpty { "-" }} ref=${ref.ifEmpty { "-" }}"
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleIncomingIntent(intent)
        setContent {
            val settings by PrefsStore.settings.collectAsState()
            DictationTheme(themeMode = settings.themeMode) {
                DictationMainScreen(
                    tab = selectedTab.intValue,
                    onTabChange = { selectedTab.intValue = it },
                    onStartOrStop = { requestMicAndToggle() },
                    onPickAudio = { audioPickerLauncher.launch("audio/*") },
                    onExportSettings = {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        exportSettingsLauncher.launch("dictation_tj_backup_$stamp.json")
                    },
                    onImportSettings = {
                        importSettingsLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                    showCommands = showCommands.value,
                    onDismissCommands = {
                        showCommands.value = false
                        DictationController.clearCommandsDialog()
                    },
                    onShowCommands = { showCommands.value = true },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (settingsOpened) {
            AppUpdates.resumed(this)
        }
    }

    override fun onDestroy() {
        if (settingsOpened) {
            AppUpdates.detach(this)
        }
        super.onDestroy()
    }

    @Deprecated("Forwarding runtime permissions to AppUpdates")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == AppUpdates.STORAGE_PERMISSION) AppUpdates.storagePermissionResult(this)
        if (requestCode == AppUpdates.NOTIF_PERMISSION) AppUpdates.notificationPermissionResult(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isExplicitSettingsIntent(intent)) {
            val act = intent.action.orEmpty()
            val cats = intent.categories?.joinToString(",").orEmpty()
            val ref = runCatching { referrer?.host.orEmpty() }.getOrDefault("")
            PrefsStore.saveLaunchInfo(
                "main_new_intent_redirect",
                "act=${act.ifEmpty { "null" }} cats=${cats.ifEmpty { "-" }} ref=${ref.ifEmpty { "-" }}"
            )
            moveTaskToBack(true)
            startActivity(
                Intent(this, DictateActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            disableTransition()
            return
        }
        handleIncomingIntent(intent)
    }

    private fun isExplicitSettingsIntent(intent: Intent?): Boolean =
        intent != null && isExplicitSettingsIntentFlags(
            action = intent.action,
            openSettingsExtra = intent.getBooleanExtra("open_settings", false),
            hasTabExtra = intent.hasExtra("tab"),
            showCommandsExtra = intent.getBooleanExtra("show_commands", false),
            pickAudioExtra = intent.getBooleanExtra("pick_audio", false),
        )

    private fun disableTransition() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.hasExtra("tab")) selectedTab.intValue = intent.getIntExtra("tab", 0).coerceIn(0, 4)
        if (intent.getBooleanExtra("show_commands", false)) showCommands.value = true
        if (intent.getBooleanExtra("pick_audio", false)) audioPickerLauncher.launch("audio/*")
    }

    companion object {
        const val ACTION_OPEN_SETTINGS = "com.umedjon.dictationtj.action.OPEN_SETTINGS"

        fun isExplicitSettingsIntentFlags(
            action: String?,
            openSettingsExtra: Boolean = false,
            hasTabExtra: Boolean = false,
            showCommandsExtra: Boolean = false,
            pickAudioExtra: Boolean = false,
        ): Boolean = openSettingsExtra ||
            action == ACTION_OPEN_SETTINGS ||
            hasTabExtra ||
            showCommandsExtra ||
            pickAudioExtra
    }

    private fun requestMicAndToggle() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            DictationController.toggleDictation(this)
        }
    }
}

@Composable
private fun DictationMainScreen(
    tab: Int,
    onTabChange: (Int) -> Unit,
    onStartOrStop: () -> Unit,
    onPickAudio: () -> Unit,
    onExportSettings: () -> Unit,
    onImportSettings: () -> Unit,
    showCommands: Boolean,
    onDismissCommands: () -> Unit,
    onShowCommands: () -> Unit,
) {
    val context = LocalContext.current
    val balanceReport by DictationController.balanceReport.collectAsState()
    val commandsText by DictationController.commandsDialogText.collectAsState()
    val tabs = listOf("Главная", "Настройки", "История", "Диагностика", "Обновления")

    Scaffold(
        modifier = Modifier.fillMaxSize().safeDrawingPadding()
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            ScrollableTabRow(selectedTabIndex = tab) {
                tabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = tab == idx,
                        onClick = { onTabChange(idx) },
                        text = { Text(title) },
                    )
                }
            }
            when (tab) {
                0 -> HomeTab(onStartOrStop, onPickAudio, onShowCommands, onOpenSettings = { onTabChange(1) })
                1 -> SettingsTab(onShowCommands, onExportSettings, onImportSettings)
                2 -> HistoryTab()
                3 -> DiagnosticsTab()
                else -> UpdatesTab()
            }
        }
    }

    if (balanceReport.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { DictationController.clearBalanceReport() },
            title = { Text("Баланс ElevenLabs") },
            text = { Text(balanceReport) },
            confirmButton = {
                TextButton(onClick = { DictationController.clearBalanceReport() }) { Text("Закрыть") }
            }
        )
    }

    if (showCommands || commandsText.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onDismissCommands,
            title = { Text("Голосовые команды") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(VoiceCommandProcessor.COMMANDS_HELP)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    TtsHelper.speak("Открыт список голосовых команд")
                    onDismissCommands()
                }) { Text("Закрыть") }
            }
        )
    }
}

@Composable
private fun HomeTab(
    onStartOrStop: () -> Unit,
    onPickAudio: () -> Unit,
    onShowCommands: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val settings by PrefsStore.settings.collectAsState()
    val uiState by DictationController.state.collectAsState()
    val status by DictationController.statusMessage.collectAsState()
    val lastText by DictationController.lastTranscript.collectAsState()
    val a11yConnected by DictationAccessibilityService.connected.collectAsState()
    val tinyState by TinyAsrModels.state.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Диктовка TJ", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            text = status,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
        )

        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Активная модель: ${settings.transcribeModel}", fontWeight = FontWeight.SemiBold)
                Text("Обработка текста: ${if (settings.useAi) settings.geminiModel else "выкл (обычный режим)"}")
                Text("Микрофон: ${if (hasMic) "разрешён" else "НЕ разрешён"}")
                if (!hasMic) {
                    Button(onClick = onStartOrStop, modifier = Modifier.fillMaxWidth()) {
                        Text("Разрешить микрофон")
                    }
                }
                Text(
                    if (a11yConnected) "Спецвозможности: включены (вставка текста + кнопка «Диктовка» над Gboard)"
                    else "Спецвозможности: выключены (включите для вставки текста и кнопки над Gboard)"
                )
                if (!a11yConnected) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Включить в спецвозможностях") }
                }
                Text(
                    "Gboard остаётся вашей основной клавиатурой — менять её НЕ нужно.",
                    style = MaterialTheme.typography.bodySmall,
                )
                ChoiceRow(
                    label = "Кнопка «Диктовка» над клавиатурой",
                    current = OverlayMode.entries.find { it.value == settings.overlayMode }?.label ?: settings.overlayMode,
                    options = OverlayMode.entries.map { it.label to it.value },
                ) { v -> PrefsStore.update { it.copy(overlayMode = v) } }
                if (settings.overlayMode != "off") {
                    ChoiceRow(
                        label = "Место кнопки над клавиатурой",
                        current = OverlayPosition.entries.find { it.value == settings.overlayPosition }?.label ?: settings.overlayPosition,
                        options = OverlayPosition.entries.map { it.label to it.value },
                    ) { v -> PrefsStore.update { it.copy(overlayPosition = v, overlayCustomPos = false) } }
                }
            }
        }

        if (Defaults.isTinyAsr(settings.transcribeModel) && !tinyState.allReady) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tinyState.statusText.ifBlank { stringResource(R.string.tinyasr_preparing) })
                    Button(
                        onClick = { TinyAsrModels.downloadMissing() },
                        enabled = !tinyState.downloading,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Скачать пакеты TinyASR")
                    }
                    if (tinyState.downloading) {
                        LinearProgressIndicator(progress = { tinyState.progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        Button(
            onClick = onStartOrStop,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .semantics {
                    contentDescription = if (uiState == DictationUiState.RECORDING) "Остановить диктовку" else "Начать диктовку"
                },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (uiState == DictationUiState.RECORDING) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        ) {
            Text(
                when (uiState) {
                    DictationUiState.RECORDING -> "■ Остановить запись"
                    DictationUiState.PROCESSING -> "Обработка..."
                    DictationUiState.IDLE -> "● Начать диктовку"
                },
                style = MaterialTheme.typography.titleMedium,
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { DictationController.retryLastRecording(context) }, modifier = Modifier.weight(1f)) {
                Text("Повторить")
            }
            OutlinedButton(onClick = onPickAudio, modifier = Modifier.weight(1f)) {
                Text("Открыть файл")
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { DictationController.measureNoise() }, modifier = Modifier.weight(1f)) {
                Text("Уровень шума")
            }
            OutlinedButton(onClick = onShowCommands, modifier = Modifier.weight(1f)) {
                Text("Команды")
            }
        }
        OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
            Text("Настройки моделей и ключей")
        }
        OutlinedButton(
            onClick = {
                val sm = context.getSystemService(ShortcutManager::class.java)
                if (sm != null && sm.isRequestPinShortcutSupported) {
                    val sc = ShortcutInfo.Builder(context, "pin_settings")
                        .setShortLabel("Настройки TJ")
                        .setLongLabel("Настройки Диктовки TJ")
                        .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher))
                        .setIntent(
                            Intent(context, MainActivity::class.java).apply {
                                action = "com.umedjon.dictationtj.action.OPEN_SETTINGS"
                                putExtra("open_settings", true)
                            }
                        )
                        .build()
                    sm.requestPinShortcut(sc, null)
                } else {
                    TtsHelper.toast("Ярлык можно открыть долгим нажатием на иконку «Диктовка TJ»")
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Вынести ярлык настроек на рабочий стол") }

        if (lastText.isNotBlank()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Последний результат", fontWeight = FontWeight.SemiBold)
                    Text(lastText)
                    OutlinedButton(onClick = {
                        DictationController.copyToClipboard(context, lastText)
                        TtsHelper.speak("Скопировано")
                    }) { Text("Копировать") }
                }
            }
        }
        Text(
            "Jieshuo: назначьте на жест запуск приложения «Диктовка TJ» — оно сразу включит/остановит запись БЕЗ открытия этого окна (для настроек есть ярлык «Настройки Диктовки TJ»). " +
                "TalkBack: менять Gboard не нужно — при открытии любой клавиатуры прямо над ней автоматически появится кнопка «Диктовка».",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SettingsTab(
    onShowCommands: () -> Unit,
    onExportSettings: () -> Unit,
    onImportSettings: () -> Unit,
) {
    val context = LocalContext.current
    val s by PrefsStore.settings.collectAsState()
    val tinyState by TinyAsrModels.state.collectAsState()
    var manageTarget by remember { mutableStateOf<String?>(null) }
    var showKeysDialog by remember { mutableStateOf(false) }

    val engine = Defaults.engineOf(s.transcribeModel)
    val isTinyAsr = engine == EngineKind.TINYASR
    val isEleven = engine == EngineKind.ELEVENLABS_LIVE || engine == EngineKind.ELEVENLABS_BATCH
    val isLive = Defaults.isStreaming(s.transcribeModel)
    val isTranscribeLive = engine == EngineKind.GEMINI_LIVE && s.transcribeModel.lowercase().contains("transcribe")
    val supportsThinking = engine == EngineKind.GEMINI_LIVE && !isTranscribeLive && s.transcribeModel.lowercase() != "gemini-3.8-live"

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Настройки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        ChoiceRow(
            label = "Тема оформления",
            current = AppThemeMode.entries.find { it.value == s.themeMode }?.label ?: AppThemeMode.DARK.label,
            options = AppThemeMode.entries.map { it.label to it.value },
        ) { v -> PrefsStore.update { it.copy(themeMode = v) } }

        // API key Gemini
        OutlinedTextField(
            value = s.apiKey,
            onValueChange = { v -> PrefsStore.update { it.copy(apiKey = v) } },
            label = { Text("API-ключ Gemini") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showKeysDialog = true }, modifier = Modifier.weight(1f)) {
                Text("Список ключей (${s.apiKeysList.size})")
            }
            OutlinedButton(onClick = {
                val r = PrefsStore.rotateGeminiKey()
                TtsHelper.speak(if (r == null) "Список ключей пуст" else "Применён ключ ${r.first}")
            }, modifier = Modifier.weight(1f)) {
                Text("Сменить ключ")
            }
        }

        CheckRow("Использовать обработку ИИ", s.useAi) { v -> PrefsStore.update { it.copy(useAi = v) } }
        CheckRow("Режим транскрипции (запись голоса)", s.recordTranscribe) { v -> PrefsStore.update { it.copy(recordTranscribe = v) } }
        CheckRow("Дополнительная обработка после транскрипции", s.dopApi) { v -> PrefsStore.update { it.copy(dopApi = v) } }
        CheckRow("Автоостановка при тишине", s.autoStopOnSilence) { v -> PrefsStore.update { it.copy(autoStopOnSilence = v) } }

        ChoiceRow(
            label = "Период тишины",
            current = "${s.silenceMs / 1000.0} сек",
            options = Defaults.SILENCE_MS_OPTIONS.map { "${it / 1000.0} сек" to it },
        ) { v -> PrefsStore.update { it.copy(silenceMs = v) } }

        ChoiceRow(
            label = "Порог уровня шума",
            current = "${s.silenceThreshold}",
            options = Defaults.NOISE_THRESHOLD_OPTIONS.map { "$it" to it },
        ) { v -> PrefsStore.update { it.copy(silenceThreshold = v) } }

        HorizontalDivider()

        ChoiceRow(
            label = "Модель для обработки текста",
            current = s.geminiModel,
            options = s.textModels.map { it to it },
        ) { v -> PrefsStore.update { it.copy(geminiModel = v) } }
        OutlinedButton(onClick = { manageTarget = "text_models" }, modifier = Modifier.fillMaxWidth()) {
            Text("Управлять списком текстовых моделей")
        }
        CheckRow("Автовыбор текстовой модели при ошибке", s.autoModelSwitch) { v -> PrefsStore.update { it.copy(autoModelSwitch = v) } }

        HorizontalDivider()

        ChoiceRow(
            label = "Модель для транскрипции",
            current = s.transcribeModel,
            options = s.transcribeModels.map { it to it },
        ) { v -> PrefsStore.update { it.copy(transcribeModel = v) } }
        OutlinedButton(onClick = { manageTarget = "transcribe_models" }, modifier = Modifier.fillMaxWidth()) {
            Text("Управлять списком моделей транскрипции")
        }

        // TinyASR section
        if (isTinyAsr) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TinyASR офлайн (Rust ARM64)", fontWeight = FontWeight.SemiBold)
                    if (tinyState.allReady) {
                        Text(stringResource(R.string.tinyasr_bundled_ready), style = MaterialTheme.typography.bodyMedium)
                    }
                    Text(tinyState.statusText, style = MaterialTheme.typography.bodySmall)
                    if (tinyState.downloading) {
                        LinearProgressIndicator(progress = { tinyState.progressPercent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { TinyAsrModels.downloadMissing() },
                            enabled = !tinyState.downloading,
                            modifier = Modifier.weight(1f),
                        ) { Text("Скачать / обновить") }
                        OutlinedButton(
                            onClick = { TinyAsrModels.deleteDownloadedLanguages() },
                            enabled = !tinyState.downloading,
                            modifier = Modifier.weight(1f),
                        ) { Text("Удалить кэш") }
                    }
                }
            }
        }

        // Live Thinking
        if (supportsThinking) {
            ChoiceRow(
                label = "Уровень мышления Live",
                current = LiveThinkingLevel.entries.find { it.value == s.liveThinkingLevel }?.label ?: s.liveThinkingLevel,
                options = LiveThinkingLevel.entries.map { it.label to it.value },
            ) { v -> PrefsStore.update { it.copy(liveThinkingLevel = v) } }
        }

        // Gemini Transcribe SMART
        if (isTranscribeLive) {
            CheckRow("Умная транскрипция SMART", s.transcribeSmartMode) { v -> PrefsStore.update { it.copy(transcribeSmartMode = v) } }
            OutlinedTextField(
                value = s.transcribeCustomVocab,
                onValueChange = { v -> PrefsStore.update { it.copy(transcribeCustomVocab = v) } },
                label = { Text("Словарь терминов (через запятую)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ElevenLabs
        if (isEleven) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = s.elevenLabsKey,
                        onValueChange = { v -> PrefsStore.update { it.copy(elevenLabsKey = v) } },
                        label = { Text("API-ключ ElevenLabs (sk_...)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    CheckRow("Умная чистка transcript_edit", s.elevenSmartEdit) { v -> PrefsStore.update { it.copy(elevenSmartEdit = v) } }
                    OutlinedButton(onClick = { DictationController.checkElevenLabsBalance() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Проверить баланс ElevenLabs")
                    }
                }
            }
        }

        // Live common
        if (isLive) {
            ChoiceRow(
                label = "Язык распознавания Live",
                current = LiveLangMode.entries.find { it.value == s.liveLangMode }?.label ?: s.liveLangMode,
                options = LiveLangMode.entries.map { it.label to it.value },
            ) { v -> PrefsStore.update { it.copy(liveLangMode = v) } }
            CheckRow("Микрофон VOICE_RECOGNITION", s.voiceRecSource) { v -> PrefsStore.update { it.copy(voiceRecSource = v) } }
            CheckRow("Эхоподавление (AcousticEchoCanceler)", s.liveAecEnabled) { v -> PrefsStore.update { it.copy(liveAecEnabled = v) } }
            CheckRow("Потоковый черновик в редакторе", s.liveRealtimeInsert) { v -> PrefsStore.update { it.copy(liveRealtimeInsert = v) } }
            ChoiceRow(
                label = "Усиление микрофона",
                current = MicGainMode.entries.find { it.value == s.liveMicGainMode }?.label ?: s.liveMicGainMode,
                options = MicGainMode.entries.map { it.label to it.value },
            ) { v -> PrefsStore.update { it.copy(liveMicGainMode = v) } }
        }

        HorizontalDivider()

        ChoiceRow(
            label = "Язык перевода",
            current = s.selectedLanguage,
            options = s.languagesOrder.map { it to it },
        ) { v -> PrefsStore.promoteLanguage(v) }
        CheckRow("Включить перевод", s.enableTranslation) { v -> PrefsStore.update { it.copy(enableTranslation = v) } }
        CheckRow(stringResource(R.string.pref_live_fast_translate), s.liveFastTranslate) { v ->
            PrefsStore.update { it.copy(liveFastTranslate = v) }
        }
        CheckRow("Добавлять смайлики", s.addEmojis) { v -> PrefsStore.update { it.copy(addEmojis = v) } }
        ChoiceRow(
            label = "Тип смайликов",
            current = s.emojiMode,
            options = Defaults.EMOJI_MODES.map { it to it },
        ) { v -> PrefsStore.update { it.copy(emojiMode = v) } }

        HorizontalDivider()

        CheckRow("Определять подсказку в поле", s.detectHints) { v -> PrefsStore.update { it.copy(detectHints = v) } }
        CheckRow("Перемещать курсор в конец", s.forceCursorEnd) { v -> PrefsStore.update { it.copy(forceCursorEnd = v) } }
        OutlinedButton(onClick = { manageTarget = "hints" }, modifier = Modifier.fillMaxWidth()) {
            Text("Управлять списком подсказок")
        }
        OutlinedTextField(
            value = s.endSymbols,
            onValueChange = { v -> PrefsStore.update { it.copy(endSymbols = v) } },
            label = { Text("Символы в конце (без ИИ)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = s.aiEndSymbols,
            onValueChange = { v -> PrefsStore.update { it.copy(aiEndSymbols = v) } },
            label = { Text("Символы в конце (с ИИ)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        CheckRow("Режим чата (ответ от нейросети)", s.chatMode) { v -> PrefsStore.update { it.copy(chatMode = v) } }
        CheckRow("Подробные ответы от нейросети", s.detailedAnswers) { v -> PrefsStore.update { it.copy(detailedAnswers = v) } }
        CheckRow("Только строчные буквы (без ИИ)", s.lowerCaseSend) { v -> PrefsStore.update { it.copy(lowerCaseSend = v) } }
        CheckRow("Режим фокуса", s.focusMode) { v -> PrefsStore.update { it.copy(focusMode = v) } }
        CheckRow("Звуковые щелчки", s.soundEnabled) { v -> PrefsStore.update { it.copy(soundEnabled = v) } }
        CheckRow("Вибрация", s.vibrationEnabled) { v -> PrefsStore.update { it.copy(vibrationEnabled = v) } }
        ChoiceRow(
            label = "Громкость щелчков",
            current = if (s.soundVolume == 0) "без звука" else "${s.soundVolume}%",
            options = Defaults.VOLUME_OPTIONS.map { (if (it == 0) "без звука" else "$it%") to it },
        ) { v -> PrefsStore.update { it.copy(soundVolume = v) } }
        CheckRow("Автоматическая отправка сообщений", s.autoSend) { v -> PrefsStore.update { it.copy(autoSend = v) } }
        CheckRow("Показывать ошибки сервера", s.showServerErrors) { v -> PrefsStore.update { it.copy(showServerErrors = v) } }
        ChoiceRow(
            label = "Таймаут запроса",
            current = "${s.timeoutMs / 1000} с",
            options = Defaults.TIMEOUT_OPTIONS.map { "${it / 1000} с" to it },
        ) { v -> PrefsStore.update { it.copy(timeoutMs = v) } }

        HorizontalDivider()

        Text("Удобство для TalkBack и Jieshuo", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        ChoiceRow(
            label = "Плавающая кнопка «Диктовка»",
            current = OverlayMode.entries.find { it.value == s.overlayMode }?.label ?: s.overlayMode,
            options = OverlayMode.entries.map { it.label to it.value },
        ) { v -> PrefsStore.update { it.copy(overlayMode = v) } }
        ChoiceRow(
            label = "Место кнопки над клавиатурой",
            current = OverlayPosition.entries.find { it.value == s.overlayPosition }?.label ?: s.overlayPosition,
            options = OverlayPosition.entries.map { it.label to it.value },
        ) { v -> PrefsStore.update { it.copy(overlayPosition = v, overlayCustomPos = false) } }
        if (s.overlayCustomPos) {
            OutlinedButton(
                onClick = { PrefsStore.update { it.copy(overlayCustomPos = false) } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Сбросить позицию кнопки над клавиатурой") }
        }
        CheckRow(
            stringResource(R.string.pref_overlay_auto_focus),
            s.overlayAutoFocusOnKeyboard,
        ) { v ->
            PrefsStore.update { it.copy(overlayAutoFocusOnKeyboard = v) }
        }
        val postFocusOptions = listOf(
            stringResource(R.string.pref_post_focus_input) to PostDictationFocus.INPUT.value,
            stringResource(R.string.pref_post_focus_button) to PostDictationFocus.BUTTON.value,
        )
        ChoiceRow(
            label = stringResource(R.string.pref_post_dictation_focus),
            current = postFocusOptions.find { it.second == s.postDictationFocus }?.first ?: postFocusOptions.first().first,
            options = postFocusOptions,
        ) { v -> PrefsStore.update { it.copy(postDictationFocus = v) } }
        CheckRow("Запуск диктовки удержанием кнопки «Громкость−»", s.volumeKeyShortcut) { v ->
            PrefsStore.update { it.copy(volumeKeyShortcut = v) }
        }
        Text(
            "Необязательно: дополнительная голосовая клавиатура (НЕ заменяет Gboard):",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) } },
                modifier = Modifier.weight(1f),
            ) { Text("Клавиатуры") }
            OutlinedButton(
                onClick = { runCatching { context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() } },
                modifier = Modifier.weight(1f),
            ) { Text("Выбрать") }
        }
        CheckRow("Автостарт записи в голосовой клавиатуре TJ", s.imeAutoStart) { v ->
            PrefsStore.update { it.copy(imeAutoStart = v) }
        }
        CheckRow("Автовозврат к Gboard после вставки", s.imeAutoReturn) { v ->
            PrefsStore.update { it.copy(imeAutoReturn = v) }
        }

        Spacer(Modifier.height(6.dp))
        HorizontalDivider()
        Text(
            stringResource(R.string.backup_section_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedButton(onClick = onExportSettings, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_save_button))
        }
        OutlinedButton(onClick = onImportSettings, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_restore_button))
        }

        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = onShowCommands, modifier = Modifier.fillMaxWidth()) {
            Text("Список голосовых команд")
        }
        OutlinedButton(
            onClick = {
                PrefsStore.resetAll()
                TtsHelper.speak("Все настройки сброшены")
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Сбросить все настройки") }
        Spacer(Modifier.height(24.dp))
    }

    if (showKeysDialog) {
        var keysText by remember(s.apiKeysList) { mutableStateOf(s.apiKeysList.joinToString("\n")) }
        AlertDialog(
            onDismissRequest = { showKeysDialog = false },
            title = { Text("Ключи Gemini (по одному на строку)") },
            text = {
                OutlinedTextField(
                    value = keysText,
                    onValueChange = { keysText = it },
                    modifier = Modifier.fillMaxWidth().height(160.dp),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val list = keysText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    PrefsStore.update { it.copy(apiKeysList = list, apiKey = it.apiKey.ifBlank { list.firstOrNull().orEmpty() }) }
                    showKeysDialog = false
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { showKeysDialog = false }) { Text("Отмена") } }
        )
    }

    when (manageTarget) {
        "text_models" -> ManageListDialog(
            title = "Текстовые модели",
            items = s.textModels,
            defaults = Defaults.TEXT_MODELS,
            onSave = { list -> PrefsStore.update { it.copy(textModels = list) } },
            onDismiss = { manageTarget = null },
        )
        "transcribe_models" -> ManageListDialog(
            title = "Модели транскрипции",
            items = s.transcribeModels,
            defaults = Defaults.TRANSCRIBE_MODELS,
            onSave = { list -> PrefsStore.update { it.copy(transcribeModels = list) } },
            onDismiss = { manageTarget = null },
        )
        "hints" -> ManageListDialog(
            title = "Подсказки текстового поля",
            items = s.hints,
            defaults = Defaults.HINTS,
            onSave = { list -> PrefsStore.update { it.copy(hints = list) } },
            onDismiss = { manageTarget = null },
        )
    }
}

@Composable
private fun HistoryTab() {
    val context = LocalContext.current
    val items by PrefsStore.history.collectAsState()
    var playingId by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { player?.stop(); player?.release() }
            player = null
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("История (${items.size})", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (items.isNotEmpty()) {
                TextButton(onClick = { PrefsStore.clearHistory() }) { Text("Очистить") }
            }
        }
        if (items.isEmpty()) {
            Text("Сохранённых записей пока нет.")
        }
        items.forEach { item ->
            HistoryRow(
                item = item,
                isPlaying = playingId == item.id,
                onPlayToggle = {
                    runCatching { player?.stop(); player?.release() }
                    player = null
                    if (playingId == item.id) {
                        playingId = null
                    } else {
                        runCatching {
                            val mp = MediaPlayer().apply {
                                setDataSource(item.filePath)
                                setOnCompletionListener {
                                    playingId = null
                                    runCatching { release() }
                                }
                                prepare()
                                start()
                            }
                            player = mp
                            playingId = item.id
                        }.onFailure { TtsHelper.speak("Не удалось воспроизвести") }
                    }
                },
                onRetry = { DictationController.replayHistoryItem(context, item) },
                onShare = { AudioUtils.shareAudioFile(context, File(item.filePath)) },
                onDelete = { PrefsStore.deleteHistory(item.id) },
            )
        }
    }
}

@Composable
private fun HistoryRow(
    item: HistoryItem,
    isPlaying: Boolean,
    onPlayToggle: () -> Unit,
    onRetry: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${item.time} (${item.durationSec} с) — ${item.model}", fontWeight = FontWeight.SemiBold)
            Text(item.preview)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onPlayToggle, modifier = Modifier.weight(1f)) {
                    Text(if (isPlaying) "■ Стоп" else "▶ Слушать")
                }
                OutlinedButton(onClick = onRetry, modifier = Modifier.weight(1f)) { Text("Повтор") }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onShare, modifier = Modifier.weight(1f)) { Text("Поделиться") }
                TextButton(onClick = onDelete, modifier = Modifier.weight(1f)) { Text("Удалить") }
            }
        }
    }
}

@Composable
private fun DiagnosticsTab() {
    val context = LocalContext.current
    val report by PrefsStore.diagReport.collectAsState()
    val shortReport by PrefsStore.diagShort.collectAsState()
    val settings by PrefsStore.settings.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Диагностика", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        if (settings.lastLaunchInfo.isNotBlank()) {
            Text("Последний запуск: ${settings.lastLaunchInfo}", style = MaterialTheme.typography.bodySmall)
        }
        Text(
            report.ifBlank { "Данных пока нет. Сделайте хотя бы одну диктовку, чтобы увидеть статистику TinyASR / Gemini Live / ElevenLabs." },
            style = MaterialTheme.typography.bodySmall,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { TtsHelper.speak(shortReport.ifBlank { "Данных диагностики пока нет" }) },
                modifier = Modifier.weight(1f),
            ) { Text("Зачитать") }
            OutlinedButton(
                onClick = {
                    DictationController.copyToClipboard(context, report)
                    TtsHelper.speak("Диагностика скопирована")
                },
                modifier = Modifier.weight(1f),
            ) { Text("Копировать") }
        }
    }
}

@Composable
private fun UpdatesTab() {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val autoCheck by AppUpdates.autoCheckEnabled.collectAsState()
    val downloading by AppUpdates.activeDownloadUi.collectAsState()
    val statusText by AppUpdates.uiStatusText.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Обновления приложения", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        CheckRow(
            label = "Автоматически проверять обновления",
            checked = autoCheck,
        ) { enabled ->
            AppUpdates.setAutoCheckEnabled(context, enabled)
        }
        Text(
            "При входе и раз в минуту, пока Диктовка TJ открыта. Уже найденная новая версия показывается сразу (без push-уведомлений).",
            style = MaterialTheme.typography.bodySmall,
        )

        if (downloading) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        statusText.ifBlank { "Идёт скачивание обновления…" },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { if (activity != null) AppUpdates.reopenProgress(activity) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Показать прогресс") }
                        OutlinedButton(
                            onClick = { AppUpdates.cancelActiveDownload() },
                            modifier = Modifier.weight(1f),
                        ) { Text("Отмена") }
                    }
                }
            }
        } else if (statusText.isNotBlank()) {
            Text(
                statusText,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Button(
            onClick = { if (activity != null) AppUpdates.check(activity, manual = true) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Проверить обновления") }

        OutlinedButton(
            onClick = { if (activity != null) AppUpdates.installSaved(activity) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Установить скачанное обновление") }

        OutlinedButton(
            onClick = { if (activity != null) PublicUpdateFiles.openFolder(activity) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Открыть папку обновлений") }

        Text(
            "${PublicUpdateFiles.FOLDER}. APK остаются после установки; их можно удалить самостоятельно.",
            style = MaterialTheme.typography.bodySmall,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Установленная версия: ${BuildConfig.VERSION_NAME} (код ${BuildConfig.VERSION_CODE})",
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Обновления скачиваются только с вашего согласия.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = onChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, modifier = Modifier.weight(1f).padding(start = 8.dp))
    }
}

@Composable
private fun <T> ChoiceRow(
    label: String,
    current: String,
    options: List<Pair<String, T>>,
    onPick: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(current)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (title, value) ->
                DropdownMenuItem(
                    text = { Text(title) },
                    onClick = {
                        expanded = false
                        onPick(value)
                    }
                )
            }
        }
    }
}

@Composable
private fun ManageListDialog(
    title: String,
    items: List<String>,
    defaults: List<String>,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var list by remember(items) { mutableStateOf(items.toMutableList()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Новое имя") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = {
                        val t = newName.trim()
                        if (t.isNotEmpty() && !list.contains(t)) {
                            list = (list + t).toMutableList()
                            onSave(list)
                            newName = ""
                        }
                    }, modifier = Modifier.weight(1f)) { Text("Добавить") }
                    OutlinedButton(onClick = {
                        list = defaults.toMutableList()
                        onSave(list)
                    }, modifier = Modifier.weight(1f)) { Text("Сброс") }
                }
                list.forEachIndexed { idx, name ->
                    val moveTopDesc = stringResource(R.string.list_move_top_desc, name)
                    val moveUpDesc = stringResource(R.string.list_move_up_desc, name)
                    val moveDownDesc = stringResource(R.string.list_move_down_desc, name)
                    val deleteDesc = stringResource(R.string.list_delete_desc, name)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("${idx + 1}. $name", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(
                            onClick = {
                                if (idx > 0) {
                                    val m = list.toMutableList()
                                    val item = m.removeAt(idx)
                                    m.add(0, item)
                                    list = m; onSave(list)
                                }
                            },
                            enabled = idx > 0,
                            modifier = Modifier.semantics { contentDescription = moveTopDesc },
                        ) { Text("⤒") }
                        TextButton(
                            onClick = {
                                if (idx > 0) {
                                    val m = list.toMutableList()
                                    m[idx] = m[idx - 1].also { m[idx - 1] = m[idx] }
                                    list = m; onSave(list)
                                }
                            },
                            enabled = idx > 0,
                            modifier = Modifier.semantics { contentDescription = moveUpDesc },
                        ) { Text("↑") }
                        TextButton(
                            onClick = {
                                if (idx < list.lastIndex) {
                                    val m = list.toMutableList()
                                    m[idx] = m[idx + 1].also { m[idx + 1] = m[idx] }
                                    list = m; onSave(list)
                                }
                            },
                            enabled = idx < list.lastIndex,
                            modifier = Modifier.semantics { contentDescription = moveDownDesc },
                        ) { Text("↓") }
                        TextButton(
                            onClick = {
                                if (list.size > 1) {
                                    list = list.filterIndexed { i, _ -> i != idx }.toMutableList()
                                    onSave(list)
                                }
                            },
                            enabled = list.size > 1,
                            modifier = Modifier.semantics { contentDescription = deleteDesc },
                        ) { Text("✕") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } }
    )
}
