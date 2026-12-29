package com.voxengine.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.voxengine.data.AttributionSettings
import com.voxengine.data.SettingsRepository
import com.voxengine.reader.AttributionClient
import com.voxengine.ui.components.VoxCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun AttributionSettingsCard(settings: SettingsRepository) {
    val saved by settings.attribution.collectAsState(initial = null)
    val config = saved ?: return
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    VoxCard(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("AI 角色归属", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(config.enabled, enabled = !saving, onCheckedChange = { enabled ->
                    editing = enabled
                    saving = true
                    scope.launch {
                        status = saveSettings(settings, config.copy(enabled = enabled), null)
                        saving = false
                    }
                })
            }
            Text("点击听书设置里的归属按钮后，所选对白、前后文和候选角色资料将发送至你配置的第三方接口，可能产生费用。",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { editing = !editing }) {
                Text(if (editing) "收起配置" else "配置接口与模型")
            }
            if (editing) {
                var url by remember(config.baseUrl) { mutableStateOf(config.baseUrl) }
                var model by remember(config.model) { mutableStateOf(config.model) }
                var key by remember { mutableStateOf("") }
                var onlyUnknown by remember(config.onlyUnknown) { mutableStateOf(config.onlyUnknown) }
                var threshold by remember(config.threshold) { mutableFloatStateOf(config.threshold) }
                var groupThreshold by remember(config.groupThreshold) { mutableFloatStateOf(config.groupThreshold) }
                var maxChars by remember(config.maxChars) { mutableStateOf(config.maxChars.toString()) }
                val endpoint = AttributionClient.endpoint(url)
                val limit = maxChars.toIntOrNull()
                val keepKey = config.hasKey && url.trim() == config.baseUrl
                OutlinedTextField(url, { url = it }, label = { Text("OpenAI 兼容接口地址（HTTPS）") },
                    singleLine = true, isError = endpoint == null, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(model, { model = it }, label = { Text("文本模型名") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(key, { key = it }, label = { Text(if (keepKey) "API Key（留空保留）" else "AI 专用 API Key") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                if (config.hasKey && !keepKey) Text("更换地址时请重新填写 Key，留空将移除原 Key。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("只处理未归属的句子", Modifier.weight(1f))
                    Switch(onlyUnknown, { onlyUnknown = it })
                }
                Text("具名角色最低置信度 ${(threshold * 100).roundToInt()}%")
                Slider(threshold, { threshold = (it * 100).roundToInt() / 100f }, steps = 99)
                Text("群演最低置信度 ${(groupThreshold * 100).roundToInt()}%")
                Slider(groupThreshold, { groupThreshold = (it * 100).roundToInt() / 100f }, steps = 99)
                OutlinedTextField(maxChars, { maxChars = it }, label = { Text("单次最大字符数（1000–100000）") },
                    isError = limit == null || limit !in 1000..100000, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row {
                    Button(enabled = !saving && endpoint != null && model.isNotBlank() &&
                        limit != null && limit in 1000..100000, onClick = {
                        val updated = config.copy(baseUrl = url.trim(), model = model.trim(), onlyUnknown = onlyUnknown,
                            threshold = threshold, groupThreshold = groupThreshold, maxChars = maxChars.toInt())
                        saving = true
                        scope.launch {
                            status = saveSettings(settings, updated, key.takeIf { it.isNotBlank() })
                            key = ""
                            saving = false
                        }
                    }) { Text("保存配置") }
                    if (config.hasKey) TextButton(enabled = !saving, onClick = {
                        saving = true
                        scope.launch {
                            status = saveSettings(settings, config.copy(enabled = false), "")
                            key = ""
                            saving = false
                        }
                    }) { Text("清除 Key 并关闭") }
                }
            }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private suspend fun saveSettings(settings: SettingsRepository, config: AttributionSettings, key: String?): String =
    withContext(Dispatchers.IO) {
        try {
            settings.saveAttribution(config, key)
            "已保存"
        } catch (_: Exception) {
            "配置保存失败，请检查设备密钥库后重试"
        }
    }
