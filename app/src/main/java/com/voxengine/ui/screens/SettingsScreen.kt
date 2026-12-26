package com.voxengine.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.appcompat.app.AppCompatDelegate
import com.voxengine.data.AppDatabase
import com.voxengine.data.AppThemeStyle
import com.voxengine.data.SettingsRepository
import com.voxengine.engine.EngineRegistry
import com.voxengine.engine.TTSEngine
import com.voxengine.engine.mimo.MiMoEngine
import com.voxengine.ui.components.ThemeStylePicker
import com.voxengine.ui.components.VoxPageHeader
import com.voxengine.ui.components.VoxCard as Card
import com.voxengine.ui.components.VoxScreenScaffold as Scaffold
import com.voxengine.ui.theme.LocalAppThemeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

// MiMo API 预设 URL
private val MIMO_API_PRESETS = listOf(
    "按量计费" to "https://api.xiaomimimo.com",
    "Token Plan (中国区)" to "https://token-plan-cn.xiaomimimo.com",
    "Token Plan (新加坡)" to "https://token-plan-sgp.xiaomimimo.com",
    "Token Plan (欧洲)" to "https://token-plan-ams.xiaomimimo.com"
)

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("ProduceStateDoesNotAssignValue") // Compose lint 误报：下方 producer 均显式赋值给 value。
@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { SettingsRepository(context) }
    val db = remember { AppDatabase.getDatabase(context) }
    val themeStyle = LocalAppThemeStyle.current
    var savingTheme by remember { mutableStateOf(false) }

    val baseUrl by settings.baseUrl.collectAsState(initial = "https://api.xiaomimimo.com")
    val apiKey by settings.apiKey.collectAsState(initial = "")
    val defaultVoice by settings.defaultVoice.collectAsState(initial = "冰糖")
    val defaultStyle by settings.defaultStyle.collectAsState(initial = "无")
    val speed by settings.speed.collectAsState(initial = 1.0f)
    val darkMode by settings.darkMode.collectAsState(initial = false)
    val currentEngineId by settings.currentEngine.collectAsState(initial = "mimo")
    val parallelSynthesis by settings.parallelSynthesis.collectAsState(initial = false)
    val ttsConcurrency by settings.ttsConcurrency.collectAsState(initial = 3)
    val defaultTemperature by settings.defaultTemperature.collectAsState(initial = 0.6f)

    var baseUrlInput by remember { mutableStateOf(baseUrl) }
    var apiKeyInput by remember { mutableStateOf(apiKey) }
    var styleInput by remember { mutableStateOf(defaultStyle) }
    var voiceExpanded by remember { mutableStateOf(false) }
    var styleExpanded by remember { mutableStateOf(false) }
    var engineExpanded by remember { mutableStateOf(false) }
    var presetExpanded by remember { mutableStateOf(false) }
    var apiKeyVisible by remember { mutableStateOf(false) }

    // 同步输入框与 DataStore 值
    LaunchedEffect(baseUrl) { baseUrlInput = baseUrl }
    LaunchedEffect(apiKey) { apiKeyInput = apiKey }
    LaunchedEffect(defaultStyle) { styleInput = defaultStyle }

    val activeEngine = remember(currentEngineId) { EngineRegistry.get(currentEngineId) }
    
    // 预设音色
    val presetVoices by produceState(initialValue = emptyList(), activeEngine) {
        value = activeEngine?.getVoices() ?: emptyList()
    }
    
    // 自定义音色（从数据库加载）
    val customVoiceFlow = remember(currentEngineId) {
        db.voiceDao().getVoiceItemsByEngine(currentEngineId)
    }
    val customVoices by customVoiceFlow.collectAsState(initial = emptyList())
    
    // 合并所有音色
    val allVoices = remember(presetVoices, customVoices) {
        val presetNames = presetVoices.map { it.name }.toSet()
        val customAsPreset = customVoices.filter { it.name !in presetNames }.map { voice ->
            com.voxengine.engine.VoiceInfo(
                id = "custom_${voice.id}",
                name = voice.name,
                description = if (voice.type == "clone") "克隆音色" else "设计: ${voice.description}",
                type = com.voxengine.engine.VoiceType.PRESET,
                engineId = currentEngineId
            )
        }
        presetVoices + customAsPreset
    }
    
    val styles by produceState(initialValue = emptyList<String>(), activeEngine) {
        value = activeEngine?.getStyles() ?: emptyList()
    }

    // 当前选中的预设计费模式
    val currentPreset = MIMO_API_PRESETS.find { it.second == baseUrl }?.first ?: "自定义"
    val currentPresetDisplay = if (currentPreset == "按量计费") "$currentPreset（限时免费，具体以小米官方为准）" else currentPreset

    var userAgentInput by remember { mutableStateOf("") }
    val userAgent by settings.userAgent.collectAsState(initial = "openclaw/unknown")
    LaunchedEffect(userAgent) { userAgentInput = userAgent }

    Scaffold(
        topBar = {
            if (themeStyle == AppThemeStyle.LIQUID_GLASS) {
                VoxPageHeader(
                    title = "让文字，有声有色。",
                    subtitle = "你的声音工作台",
                    eyebrow = "VOX / ENGINE"
                )
            } else {
                TopAppBar(title = { Text("VoxEngine 设置") })
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(16.dp)
        ) {

        ThemeStylePicker(
            selectedStyle = themeStyle,
            enabled = !savingTheme,
            onStyleSelected = { style ->
                savingTheme = true
                scope.launch {
                    try {
                        settings.updateUiTheme(style)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Toast.makeText(context, "主题保存失败，请重试", Toast.LENGTH_SHORT).show()
                    } finally {
                        savingTheme = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
        )

        // 深色模式
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("深色模式")
                Switch(
                    checked = darkMode,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            settings.updateDarkMode(enabled)
                            AppCompatDelegate.setDefaultNightMode(
                                if (enabled) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                            )
                        }
                    }
                )
            }
        }

        // 并行合成模式
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("并行合成")
                    Switch(
                        checked = parallelSynthesis,
                        onCheckedChange = { enabled ->
                            scope.launch { settings.updateParallelSynthesis(enabled) }
                        }
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "将长文本拆成短句并行请求，可减少段间等待时间。\n默认关闭，使用整段请求模式。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (parallelSynthesis) {
                    Spacer(Modifier.height(8.dp))
                    Text("并发条数: $ttsConcurrency")
                    Slider(
                        value = ttsConcurrency.toFloat(),
                        onValueChange = { scope.launch { settings.updateTtsConcurrency(it.toInt()) } },
                        valueRange = 1f..8f,
                        steps = 6
                    )
                    Text(
                        "同时在途的请求数。调高首字更快，但过高易触发限流(429)。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 引擎选择
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("引擎选择", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                ExposedDropdownMenuBox(
                    expanded = engineExpanded,
                    onExpandedChange = { engineExpanded = it }
                ) {
                    OutlinedTextField(
                        value = activeEngine?.name ?: currentEngineId,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("TTS 引擎") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = engineExpanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = engineExpanded,
                        onDismissRequest = { engineExpanded = false }
                    ) {
                        EngineRegistry.getAll().forEach { engine ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(engine.name)
                                        Text(engine.description, style = MaterialTheme.typography.bodySmall)
                                    }
                                },
                                onClick = {
                                    scope.launch {
                                        switchEngine(settings, db, engine, defaultVoice, defaultStyle)
                                    }
                                    engineExpanded = false
                                }
                            )
                        }
                    }
                }
            }
        }

        // API 配置
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("API 配置", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                if (currentEngineId != "mimo") {
                    Text(
                        "Edge TTS 无需 API Key 或 Base URL 配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    // MiMo 预设计费模式选择
                    Text("计费模式", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    ExposedDropdownMenuBox(
                        expanded = presetExpanded,
                        onExpandedChange = { presetExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = currentPresetDisplay,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("计费模式") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = presetExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = presetExpanded,
                            onDismissRequest = { presetExpanded = false }
                        ) {
                            MIMO_API_PRESETS.forEach { (name, url) ->
                                DropdownMenuItem(
                                    text = { Text(name) },
                                    onClick = {
                                        baseUrlInput = url
                                        presetExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "💡 按量计费使用 sk-xxxxx 格式 API Key（限时免费）\n💡 Token Plan 使用 tp-xxxxx 格式 API Key",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text("API Base URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("API Key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (apiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                            Icon(
                                imageVector = if (apiKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (apiKeyVisible) "隐藏" else "显示"
                            )
                        }
                    }
                )
                Spacer(Modifier.height(8.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            val userAgent = userAgentInput.ifBlank { "openclaw/unknown" }
                            settings.updateMiMoClientConfig(
                                baseUrl = baseUrlInput,
                                apiKey = apiKeyInput,
                                userAgent = userAgent
                            )
                            (EngineRegistry.get("mimo") as? MiMoEngine)
                                ?.updateClientConfig(baseUrlInput, apiKeyInput, userAgent)
                        }
                    }) { Text("保存 API 配置") }

                    OutlinedButton(onClick = {
                        scope.launch {
                            settings.updateMiMoClientConfig(
                                baseUrl = "https://api.xiaomimimo.com",
                                apiKey = "",
                                userAgent = "openclaw/unknown"
                            )
                            (EngineRegistry.get("mimo") as? MiMoEngine)
                                ?.updateClientConfig("https://api.xiaomimimo.com", "", "openclaw/unknown")
                        }
                    }) { Text("清除配置") }
                }
                }
            }
        }

        if (currentEngineId == "mimo") {
        // 自定义 User-Agent
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("自定义请求头", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = userAgentInput,
                    onValueChange = { userAgentInput = it },
                    label = { Text("User-Agent") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "默认使用 openclaw/unknown，用于伪装客户端身份",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        }

        AttributionSettingsCard(settings)

        // 默认语音
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("默认语音", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                ExposedDropdownMenuBox(
                    expanded = voiceExpanded,
                    onExpandedChange = { voiceExpanded = it }
                ) {
                    OutlinedTextField(
                        value = defaultVoice,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("默认音色") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = voiceExpanded,
                        onDismissRequest = { voiceExpanded = false }
                    ) {
                        // 显示预设音色
                        if (presetVoices.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { 
                                    Text("预设音色", style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary) 
                                },
                                onClick = { /* 分组标题，不处理 */ }
                            )
                            presetVoices.forEach { voice ->
                                DropdownMenuItem(
                                    text = { Text("${voice.name} - ${voice.description}") },
                                    onClick = {
                                        scope.launch { settings.updateDefaultVoice(voice.name) }
                                        voiceExpanded = false
                                    }
                                )
                            }
                        }
                        
                        // 显示自定义音色
                        if (customVoices.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { 
                                    Text("自定义音色", style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary) 
                                },
                                onClick = { /* 分组标题，不处理 */ }
                            )
                            customVoices.forEach { voice ->
                                DropdownMenuItem(
                                    text = { 
                                        Text("${voice.name} - ${if (voice.type == "clone") "克隆" else "设计"}") 
                                    },
                                    onClick = {
                                        scope.launch { settings.updateDefaultVoice(voice.name) }
                                        voiceExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                if (styles.isNotEmpty()) {
                    ExposedDropdownMenuBox(
                        expanded = styleExpanded,
                        onExpandedChange = { styleExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = styleInput,
                            onValueChange = { styleInput = it },
                            label = { Text("默认风格") },
                            placeholder = { Text("如：温柔磁性") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = styleExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryEditable),
                            singleLine = true,
                            isError = false
                        )
                        ExposedDropdownMenu(
                            expanded = styleExpanded,
                            onDismissRequest = {
                                styleExpanded = false
                                // 关闭菜单时保存输入值
                                if (styleInput != defaultStyle) {
                                    scope.launch { settings.updateDefaultStyle(styleInput) }
                                }
                            }
                        ) {
                            styles.forEach { style ->
                                DropdownMenuItem(
                                    text = { Text(style) },
                                    onClick = {
                                        styleInput = style
                                        scope.launch { settings.updateDefaultStyle(style) }
                                        styleExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Text("语速: ${String.format(Locale.getDefault(), "%.1f", speed)}x")
                Slider(
                    value = speed,
                    onValueChange = { scope.launch { settings.updateSpeed(it) } },
                    valueRange = 0.5f..2.0f,
                    steps = 14
                )

                if (currentEngineId == "mimo") {
                    Spacer(Modifier.height(8.dp))
                    Text("采样温度: ${String.format(Locale.getDefault(), "%.2f", defaultTemperature)}")
                    Slider(
                        value = defaultTemperature,
                        onValueChange = { scope.launch { settings.updateDefaultTemperature(it) } },
                        valueRange = 0f..1.5f,
                        steps = 14
                    )
                    Text(
                        "控制合成随机性。值越低越稳定一致，值越高越多样自然。\n" +
                        "克隆/听书建议 0.1–0.3 以减少句间风格漂移；预设音色可用默认 0.6。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 系统 TTS 设置
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("系统 TTS 设置", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "跳转到系统文字转语音设置页面，将 VoxEngine 设为首选引擎",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(onClick = {
                    try {
                        val intent = Intent("com.android.settings.TTS_SETTINGS")
                        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(context, "无法打开系统 TTS 设置", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("前往设置") }
            }
        }

        // 使用说明
        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("使用说明", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "1. 在上方设置好 API Key\n" +
                    "2. 系统设置 → 语言和输入 → 文字转语音\n" +
                    "3. 选择 VoxEngine 为首选引擎\n" +
                    "4. 在阅读 APP 中选择系统默认引擎即可",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        }
    }
}

private suspend fun switchEngine(
    settings: SettingsRepository,
    db: AppDatabase,
    engine: TTSEngine,
    currentVoice: String,
    currentStyle: String
) {
    val presetVoices = withContext(Dispatchers.IO) { engine.getVoices() }
    val customVoices = withContext(Dispatchers.IO) { db.voiceDao().getVoiceItemsByEngine(engine.id).first() }
    val availableVoiceNames = (presetVoices.map { it.name } + customVoices.map { it.name }).distinct()
    val styles = withContext(Dispatchers.IO) { engine.getStyles() }

    settings.updateCurrentEngine(engine.id)
    if (availableVoiceNames.isNotEmpty() && currentVoice !in availableVoiceNames) {
        settings.updateDefaultVoice(availableVoiceNames.first())
    }
    if (styles.isEmpty() || currentStyle !in styles) {
        settings.updateDefaultStyle("无")
    }
}
