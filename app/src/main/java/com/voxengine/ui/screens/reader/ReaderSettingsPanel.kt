package com.voxengine.ui.screens.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxengine.engine.VoiceInfo
import com.voxengine.reader.DialogueKind
import com.voxengine.reader.RoleProfile
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderSettingsPanel(
    selectedVoiceName: String,
    selectedStyle: String,
    voices: List<VoiceInfo>,
    voiceExpanded: Boolean,
    onVoiceExpandedChange: (Boolean) -> Unit,
    onVoiceSelected: (VoiceInfo) -> Unit,
    onStyleChange: (String) -> Unit,
    roleEnabled: Boolean,
    onRoleEnabledChange: (Boolean) -> Unit,
    roleProfile: RoleProfile,
    onNarrationVoiceChange: (VoiceInfo?) -> Unit,
    onNarrationStyleChange: (String) -> Unit,
    onDialogueVoiceChange: (VoiceInfo?) -> Unit,
    onDialogueStyleChange: (String) -> Unit,
    onFallbackVoiceChange: (DialogueKind, VoiceInfo?) -> Unit,
    onCharacterSave: (String, String, String, String) -> Unit,
    onCharacterRemove: (String) -> Unit,
    onRulesChange: (List<com.voxengine.reader.RoleMatchRule>) -> Unit,
    onRoleImport: () -> Unit,
    onRoleExport: () -> Unit,
    onAttribution: () -> Unit,
    synthesisOptions: com.voxengine.reader.ReaderSynthesisOptions,
    onSynthesisOptionsChange: (com.voxengine.reader.ReaderSynthesisOptions) -> Unit,
    onCacheChapters: () -> Unit,
    canCache: Boolean,
    readerGapMs: Int,
    readerStopAfterChapters: Int,
    conservativeRequestIntervalMs: Int,
    retryCount: Int,
    retryBaseDelayMs: Int,
    onGapChange: (Int) -> Unit,
    onStopAfterChaptersChange: (Int) -> Unit,
    onConservativeRequestIntervalChange: (Int) -> Unit,
    onRetryCountChange: (Int) -> Unit,
    onRetryBaseDelayChange: (Int) -> Unit,
    onGapChangeFinished: () -> Unit,
    onStopAfterChaptersChangeFinished: () -> Unit,
    onConservativeRequestIntervalChangeFinished: () -> Unit,
    onRetryCountChangeFinished: () -> Unit,
    onRetryBaseDelayChangeFinished: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth().fillMaxHeight(0.48f).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("听书设置", style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        }
        ExposedDropdownMenuBox(expanded = voiceExpanded, onExpandedChange = onVoiceExpandedChange) {
            OutlinedTextField(
                value = selectedVoiceName,
                onValueChange = {},
                readOnly = true,
                label = { Text("音色") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(voiceExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
            )
            ExposedDropdownMenu(expanded = voiceExpanded, onDismissRequest = { onVoiceExpandedChange(false) }) {
                voices.forEach { voice ->
                    DropdownMenuItem(
                        text = { Text("${voice.name} - ${voice.description}") },
                        onClick = { onVoiceSelected(voice) }
                    )
                }
            }
        }
        OutlinedTextField(
            value = selectedStyle,
            onValueChange = onStyleChange,
            label = { Text("风格") },
            placeholder = { Text("如：温柔、粤语、四川话") },
            modifier = Modifier.fillMaxWidth()
        )
        // ---- 分角色朗读 ----
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("分角色朗读", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "旁白与对话使用不同音色",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = roleEnabled, onCheckedChange = onRoleEnabledChange)
        }
        if (roleEnabled) {
            androidx.compose.material3.OutlinedButton(onClick = onAttribution, modifier = Modifier.fillMaxWidth()) {
                Text("对白纠错与 AI 角色归属")
            }
            RoleVoicePicker(
                label = "旁白音色",
                selectedName = roleProfile.narration.voice ?: "默认（同主音色）",
                voices = voices,
                onSelected = onNarrationVoiceChange
            )
            OutlinedTextField(
                value = roleProfile.narration.style ?: "",
                onValueChange = onNarrationStyleChange,
                label = { Text("旁白风格（可选）") },
                placeholder = { Text("留空用默认风格") },
                modifier = Modifier.fillMaxWidth()
            )
            RoleVoicePicker(
                label = "对话音色",
                selectedName = roleProfile.dialogue.voice ?: "默认（同主音色）",
                voices = voices,
                onSelected = onDialogueVoiceChange
            )
            OutlinedTextField(
                value = roleProfile.dialogue.style ?: "",
                onValueChange = onDialogueStyleChange,
                label = { Text("对话风格（可选）") },
                placeholder = { Text("留空用默认风格") },
                modifier = Modifier.fillMaxWidth()
            )
            for (kind in DialogueKind.entries) {
                val (label, selected) = when (kind) {
                    DialogueKind.Ordinary -> "未识别对白" to roleProfile.unknownVoice
                    DialogueKind.Crowd -> "群声" to roleProfile.crowdVoice
                    DialogueKind.Thought -> "心声" to roleProfile.thoughtVoice
                }
                val defaultLabel = if (kind == DialogueKind.Ordinary) "跟随对话音色" else "跟随未识别对白"
                RoleVoicePicker(
                    label = label,
                    selectedName = voices.firstOrNull { it.id == selected }?.name ?: selected ?: defaultLabel,
                    voices = voices,
                    defaultLabel = defaultLabel,
                    onSelected = { onFallbackVoiceChange(kind, it) }
                )
            }
            CharacterVoiceEditor(
                roleProfile = roleProfile,
                voices = voices,
                onSave = onCharacterSave,
                onRemove = onCharacterRemove
            )
        }
        RoleMatchRuleEditor(roleProfile, voices, onRulesChange, onRoleImport, onRoleExport)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("段落上下文（MiMo）", modifier = Modifier.weight(1f))
            Switch(synthesisOptions.contextEnabled, { onSynthesisOptionsChange(synthesisOptions.copy(contextEnabled = it)) })
        }
        Text("仅预设音色根据上下文推断情绪。克隆音色沿用参考录音和手动指定的风格。", style = MaterialTheme.typography.bodySmall)
        Text("提前缓冲：${synthesisOptions.bufferPages} 页", style = MaterialTheme.typography.bodySmall)
        Slider(synthesisOptions.bufferPages.toFloat(), { onSynthesisOptionsChange(synthesisOptions.copy(bufferPages = it.roundToInt())) }, valueRange = 1f..20f, steps = 18)
        Text("单次合成上限：${synthesisOptions.chunkChars} 字（角色切换处仍分段）", style = MaterialTheme.typography.bodySmall)
        Slider(synthesisOptions.chunkChars.toFloat(), { onSynthesisOptionsChange(synthesisOptions.copy(chunkChars = it.roundToInt())) }, valueRange = 180f..1800f)
        Text("预缓存：从当前章开始 ${synthesisOptions.cacheChapters} 章", style = MaterialTheme.typography.bodySmall)
        Slider(synthesisOptions.cacheChapters.toFloat(), { onSynthesisOptionsChange(synthesisOptions.copy(cacheChapters = it.roundToInt())) }, valueRange = 1f..100f, steps = 98)
        androidx.compose.material3.OutlinedButton(onClick = onCacheChapters, enabled = canCache) { Text("开始预缓存") }
        Text("预缓存使用当前音色、规则和上下文设置，会调用语音服务。音频保留 30 天，最多 2 GB；在通知栏可暂停或停止。修改音色或合成参数后需重新缓存。", style = MaterialTheme.typography.bodySmall)
        Text("段间间隔: ${readerGapMs}ms", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = readerGapMs.toFloat(),
            onValueChange = { onGapChange(it.roundToInt()) },
            onValueChangeFinished = onGapChangeFinished,
            valueRange = 0f..3000f
        )
        Text("克隆/设计请求间隔: ${conservativeRequestIntervalMs}ms", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = conservativeRequestIntervalMs.toFloat(),
            onValueChange = { onConservativeRequestIntervalChange(it.roundToInt()) },
            onValueChangeFinished = onConservativeRequestIntervalChangeFinished,
            valueRange = 500f..30000f
        )
        Text("失败重试次数: ${retryCount}次", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = retryCount.toFloat(),
            onValueChange = { onRetryCountChange(it.roundToInt()) },
            onValueChangeFinished = onRetryCountChangeFinished,
            valueRange = 0f..8f,
            steps = 7
        )
        Text("重试基础等待: ${retryBaseDelayMs}ms", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = retryBaseDelayMs.toFloat(),
            onValueChange = { onRetryBaseDelayChange(it.roundToInt()) },
            onValueChangeFinished = onRetryBaseDelayChangeFinished,
            valueRange = 500f..15000f
        )
        Text("播放章数后停止: " + if (readerStopAfterChapters == 0) "关闭" else "${readerStopAfterChapters}章", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = readerStopAfterChapters.toFloat(),
            onValueChange = { onStopAfterChaptersChange(it.roundToInt()) },
            onValueChangeFinished = onStopAfterChaptersChangeFinished,
            valueRange = 0f..20f,
            steps = 19
        )
        Spacer(Modifier.height(12.dp))
    }
}
