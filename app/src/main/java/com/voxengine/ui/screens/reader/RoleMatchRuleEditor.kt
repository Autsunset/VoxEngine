package com.voxengine.ui.screens.reader

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.voxengine.reader.DialogueKind
import com.voxengine.reader.RoleMatchRule
import com.voxengine.reader.ReaderSpeechPlanner
import com.voxengine.reader.RoleProfile
import com.voxengine.reader.RoleProfileJson
import com.voxengine.reader.SpeakerPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RoleMatchRuleEditor(
    profile: RoleProfile,
    voices: List<com.voxengine.engine.VoiceInfo>,
    onRulesChange: (List<RoleMatchRule>) -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit
) {
    var editing by remember { mutableStateOf<Int?>(null) }
    var previewOpen by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text("角色匹配规则（${profile.matchRules.size}） · ${if (expanded) "收起" else "展开"}")
    }
    if (expanded) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索角色或正则（按原顺序匹配）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        val roles = remember(profile.matchRules) { profile.matchRules.map { it.character }.distinct() }
        val selected = filter?.takeIf { it in roles }
        if (roles.isNotEmpty()) Box {
            TextButton({ choosing = true }) { Text("筛选角色 · ${selected ?: "全部"}") }
            DropdownMenu(choosing, { choosing = false }, Modifier.heightIn(max = 280.dp)) {
                DropdownMenuItem({ Text("全部角色") }, { filter = null; choosing = false })
                roles.forEach { name ->
                    DropdownMenuItem({ Text(name) }, { filter = name; choosing = false })
                }
            }
        }
        val matches = remember(profile.matchRules, query, selected) {
            profile.matchRules.withIndex().filter { (_, rule) ->
                (selected == null || selected == rule.character) &&
                    (rule.character.contains(query, true) || rule.pattern.contains(query, true) ||
                        rule.notPattern.orEmpty().contains(query, true))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
            items(matches, key = { it.index }) { (index, rule) ->
                Row {
                    TextButton(onClick = { editing = index }, modifier = Modifier.weight(1f)) {
                        Text("${index + 1}. ${rule.character} · ${if (rule.afterDialogue) "对话后" else "对话前"}")
                    }
                    Switch(rule.enabled, { enabled ->
                        onRulesChange(profile.matchRules.toMutableList().apply {
                            set(index, rule.copy(enabled = enabled))
                        })
                    })
                    TextButton(onClick = {
                        onRulesChange(profile.matchRules.toMutableList().apply { removeAt(index) })
                    }) { Text("删除") }
                }
            }
        }
        Row {
            OutlinedButton(
                onClick = { editing = profile.matchRules.size },
                enabled = profile.characters.isNotEmpty() && profile.matchRules.size < RoleProfileJson.MAX_RULES
            ) { Text("添加匹配规则") }
            TextButton(onClick = { previewOpen = true }) { Text("试运行") }
        }
    }
    if (previewOpen) {
        RulePreviewDialog(profile, voices, onDismiss = { previewOpen = false })
    }
    Row {
        TextButton(onClick = onImport) { Text("导入角色与规则") }
        TextButton(onClick = onExport) { Text("导出角色与规则") }
    }
    editing?.let { index ->
        val original = profile.matchRules.getOrNull(index) ?: RoleMatchRule()
        var character by remember(index) { mutableStateOf(original.character) }
        var pattern by remember(index) { mutableStateOf(original.pattern) }
        var exclude by remember(index) { mutableStateOf(original.notPattern.orEmpty()) }
        var after by remember(index) { mutableStateOf(original.afterDialogue) }
        val rule = RoleMatchRule(character.trim(), pattern, after, original.enabled, exclude.ifEmpty { null })
        val error = runCatching {
            rule.validate()
            require(rule.character in profile.characters) { "目标角色需先添加音色" }
        }.exceptionOrNull()?.message
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("编辑匹配规则") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(character, { character = it }, label = { Text("目标角色名") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(pattern, { pattern = it }, label = { Text("正则表达式") }, placeholder = { Text("例如：(小张|张公子).*笑道") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = exclude,
                        onValueChange = { exclude = it },
                        label = { Text("排除正则（可选）") },
                        placeholder = { Text("例如：听到陈离|对着陈离") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row {
                        Text("匹配对话后的旁白", modifier = Modifier.weight(1f))
                        Switch(after, { after = it })
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(enabled = error == null, onClick = {
                onRulesChange(profile.matchRules.toMutableList().apply { if (index < size) set(index, rule) else add(rule) })
                editing = null
            }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun RulePreviewDialog(profile: RoleProfile, voices: List<com.voxengine.engine.VoiceInfo>, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var report by remember(profile) { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("角色匹配试运行") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it.take(5000)
                        report = ""
                    },
                    enabled = !running,
                    label = { Text("粘贴旁白与对白（最多 5000 字）") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (report.isNotEmpty()) Text(report)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running && text.isNotBlank(),
                onClick = {
                    running = true
                    scope.launch {
                        try {
                            report = withContext(Dispatchers.Default) {
                                val metadata = com.voxengine.reader.AttributionRoster(profile, voices).metadata
                                ReaderSpeechPlanner.preview(text, profile, metadata).display(profile)
                            }
                        } finally {
                            running = false
                        }
                    }
                },
            ) { Text(if (running) "识别中…" else "试运行") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private fun SpeakerPreview.display(profile: RoleProfile): String = buildString {
    if (rows.isEmpty()) return "未检测到对白"
    appendLine("归属覆盖率 $coverage%（$assigned/${rows.size}） · 未识别 ${rows.size - assigned} · 专属音色 $voiced")
    if (ruleHits.isNotEmpty()) {
        appendLine("规则命中")
        appendLine(ruleHits.entries.joinToString("  ") { (i, count) -> "#${i + 1} × $count" })
    }
    for ((turn, match) in rows) {
        appendLine()
        appendLine(turn.text)
        append(match.speaker ?: "未识别")
        when (match.kind) {
            DialogueKind.Crowd -> append(" · 群声")
            DialogueKind.Thought -> append(" · 心声")
            DialogueKind.Ordinary -> Unit
        }
        val voice = profile.characters[match.speaker]?.voice ?: profile.fallbackVoice(match.kind) ?: profile.dialogue.voice
        if (voice != null) append(" → $voice")
        when {
            match.ruleIndex != null -> append(" · #${match.ruleIndex + 1}")
            match.inferred -> append(" · 双人轮替")
            match.continuation -> append(" · 续句")
            match.speaker != null -> append(" · 旁白线索")
        }
        if (match.evidence.isNotBlank()) append(" · ${match.evidence}")
        appendLine()
    }
}
