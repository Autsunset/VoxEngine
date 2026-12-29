package com.voxengine.ui.screens.reader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.voxengine.data.AppDatabase
import com.voxengine.data.SettingsRepository
import com.voxengine.reader.*
import com.voxengine.ui.screens.ReaderUiState
import kotlinx.coroutines.*
import kotlin.math.roundToInt

private data class Estimate(val chapters: IntRange, val calls: Int, val chars: Long, val retryUnassigned: Boolean)

@Composable
internal fun AttributionDialog(
    book: String,
    state: ReaderUiState,
    saveProfile: suspend (String, RoleProfile, RoleProfile) -> Boolean,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val settings = remember { SettingsRepository(context) }
    val config by settings.attribution.collectAsState(initial = null)
    val saved = config ?: return
    val dao = remember { AppDatabase.getDatabase(context).attributionDao() }
    val roster = remember(state.roleProfile, state.voices) { AttributionRoster(state.roleProfile, state.voices) }
    val service = remember(book, saved, roster) { ChapterAttribution(dao, book, roster, saved) }
    val chapters = state.chapters
    var chapter by rememberSaveable(book) { mutableIntStateOf(state.chapterIndex) }
    val current = chapters.getOrNull(chapter) ?: return
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember(book, chapter, current) { mutableStateOf("") }
    var estimate by remember(service) { mutableStateOf<Estimate?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var review by remember(service, chapter, current) { mutableStateOf<ChapterReview?>(null) }
    var edit by remember(chapter) { mutableStateOf<Int?>(null) }
    var expanded by remember { mutableStateOf(true) }
    val busy = job != null
    DisposableEffect(book, saved) {
        onDispose { job?.cancel() }
    }
    LaunchedEffect(service, chapter, current, revision) {
        try {
            review = withContext(Dispatchers.Default) { service.review(chapter, current.content) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "读取归属失败"
        }
    }

    fun launchTask(block: suspend () -> Unit) {
        if (job != null) return
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: CancellationException) {
                message = "已取消，已完成的章节已保存"
                throw e
            } catch (e: AttributionFailure) {
                message = e.message.orEmpty()
            } catch (_: Exception) {
                message = "操作失败，请检查配置或存储空间"
            } finally {
                revision++
                job = null
            }
        }
        job?.start()
    }

    fun prepare(indices: IntRange, retryUnassigned: Boolean = false) = launchTask {
        if (roster.profile.characters.isEmpty() && roster.groups.isEmpty()) {
            throw AttributionFailure("请先添加角色或配置群演音色")
        }
        if (saved.model.isBlank() || !saved.hasKey) throw AttributionFailure("请在设置中填写模型和 AI API Key")
        var chars = 0L
        var calls = 0
        for (i in indices) {
            message = "估算中 ${i - indices.first + 1}/${indices.count()}"
            val prompts = withContext(Dispatchers.Default) { service.plan(i, chapters[i].content, retryUnassigned) }
            calls += prompts.size
            chars += prompts.sumOf { it.chars.toLong() }
        }
        message = when {
            calls > 0 -> ""
            retryUnassigned -> "本章没有需要补跑的对白"
            else -> "已缓存或没有待归属的对白"
        }
        if (calls > 0) estimate = Estimate(indices, calls, chars, retryUnassigned)
    }

    fun runBatch(plan: Estimate) = launchTask {
        val indices = plan.chapters
        val key = withContext(Dispatchers.IO) {
            runCatching { settings.attributionKey(saved) }.getOrNull()
        } ?: throw AttributionFailure("请重新保存 AI API Key")
        var failures = 0
        var reason = ""
        var requests = 0
        for (i in indices) {
            message = "归属中 ${i - indices.first + 1}/${indices.count()} · 已请求 $requests 次 · 失败 $failures 章"
            try {
                requests += withContext(Dispatchers.IO) {
                    service.run(i, chapters[i].content, plan.retryUnassigned) { prompt ->
                        AttributionClient.assign(saved, key, prompt)
                    }
                }
                if (i == chapter) revision++
            } catch (e: AttributionFailure) {
                failures++
                reason = e.message.orEmpty()
                if (e.stopBatch) throw e
            }
        }
        message = if (failures == 0) "归属完成 · 已请求 $requests 次"
            else "$failures 章失败（$reason），再次运行可补齐"
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) launchTask {
            val count = withContext(Dispatchers.IO) {
                val samples = JsonArray()
                for (item in dao.samples(book)) {
                    samples.add(JsonObject().apply {
                        addProperty("chapterIndex", item.chapterIndex)
                        addProperty("contentHash", item.contentHash)
                        addProperty("i", item.turn)
                        addProperty("quote", item.quote)
                        addProperty("speaker", item.speaker.takeIf { item.groupId == null })
                        item.groupId?.let { addProperty("group", it) }
                        addProperty("source", if (item.groupId == null) "manual" else "manual_group")
                    })
                }
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                    it.write(samples.toString())
                }
                samples.size()
            }
            message = "已导出 $count 条人工标注"
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("对白归属") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 540.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ chapter-- }, enabled = chapter > 0 && !busy) { Text("上章") }
                        Text(current.title, Modifier.weight(1f), maxLines = 2)
                        TextButton({ chapter++ }, enabled = chapter < chapters.lastIndex && !busy) { Text("下章") }
                    }
                    if (saved.enabled) {
                        val cached = review?.assignments?.ai != null
                        Row {
                            TextButton({ prepare(chapter..chapter, retryUnassigned = cached) }, enabled = !busy) {
                                Text(if (cached) "补跑本章未识别" else "本章 AI 归属")
                            }
                            TextButton({ prepare(chapters.indices) }, enabled = !busy) { Text("全书批量") }
                        }
                    } else Text("可在设置中开启 AI 角色归属。")
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (message.isNotBlank()) Text(message)
                    val data = review
                    if (data != null) {
                        val manual = data.assignments.manual
                        val assigned = data.preview.rows.count { (turn, _) ->
                            turn.ordinal !in manual && turn.ordinal in data.assignments.predicted
                        }
                        val total = data.preview.dialogueCount
                        TextButton({ expanded = !expanded }) {
                            Text("AI 归属 $assigned/$total · 人工 ${manual.size} · ${if (expanded) "收起" else "展开"}")
                        }
                        Text("总覆盖率 ${data.preview.coverage}% · 点击对白修改，重新开始朗读后生效。", style = MaterialTheme.typography.bodySmall)
                        val named = data.preview.rows.count { it.second.speaker != null }
                        val extras = data.preview.rows.count { it.second.group != null }
                        Text("具名 $named · 通用 $extras · 未识别 ${total - named - extras}", style = MaterialTheme.typography.bodySmall)
                        data.evaluation?.let { score ->
                            val precision = score.precision?.let { "$it%" } ?: "—"
                            Text("本章人工样本 ${score.labeled} 条 · 自动归属精确率 $precision · 召回率 ${score.recall}% · F1 ${score.f1}%",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row {
                        TextButton({ export.launch("speaker-corrections.json") }, enabled = !busy) { Text("导出纠错样本") }
                        TextButton({
                            launchTask {
                                service.clear()
                                message = "已清除本书 AI 缓存，人工标注已保留"
                            }
                        }, enabled = !busy) { Text("清本书 AI 缓存") }
                    }
                }
                val data = review
                if (expanded && data != null) {
                    if (data.proposals.isNotEmpty()) item {
                        Text("创建后，本书缓存中达到置信度的同名建议会一起生效，手动标注优先。", style = MaterialTheme.typography.bodySmall)
                    }
                    items(data.proposals) { proposal ->
                        val suggestion = proposal.suggestion
                        val voice = suggestion.voice(roster.profile) ?: state.selectedVoiceId
                        val display = state.voices.find { it.id == voice }?.name ?: voice
                        Text("建议新增角色：${suggestion.label}（本章 ${proposal.count} 处）")
                        TextButton(enabled = !busy, onClick = {
                            launchTask {
                                service.confirmSuggestion(data, proposal.turn, state.selectedVoiceId) { updated ->
                                    saveProfile(book, roster.profile, updated)
                                }
                                message = "已创建 ${suggestion.name} · $display，已应用本书同名建议"
                            }
                        }) { Text("创建并绑定 $display") }
                    }
                    itemsIndexed(data.preview.rows) { i, (turn, decision) ->
                        val ai = data.assignments.ai?.get(turn.ordinal)
                        val manual = turn.ordinal in data.assignments.manual
                        val label = decision.speaker ?: decision.group?.let { roster.profile.group(it).label }
                            ?: when (decision.kind) {
                                DialogueKind.Crowd -> "群杂"
                                DialogueKind.Thought -> "心声"
                                DialogueKind.Ordinary -> if (turn.soundEffect) "拟声" else "未识别"
                            }
                        val source = when {
                            manual -> "人工"
                            ai?.target != null -> "AI ${(ai.confidence * 100).roundToInt()}%"
                            decision.ruleIndex != null -> "规则 #${decision.ruleIndex + 1}"
                            decision.inferred -> "双人轮替"
                            decision.continuation -> "续句"
                            decision.speaker != null -> "旁白线索"
                            else -> "兜底"
                        }
                        Column(Modifier.fillMaxWidth().clickable(enabled = !busy) { edit = i }.padding(vertical = 6.dp)) {
                            Text(turn.text)
                            Text("→ $label · $source", color = MaterialTheme.colorScheme.primary)
                        }
                        if (!manual) ai?.suggestion?.let { suggestion ->
                            Text("待确认：${suggestion.name}（${(ai.confidence * 100).roundToInt()}%）", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (busy) TextButton({ job?.cancel() }) { Text("取消任务") }
            else TextButton(dismiss) { Text("关闭") }
        },
    )
    val data = review
    val turn = edit
    if (turn != null && data != null) {
        var query by remember { mutableStateOf("") }
        fun select(name: String?, slot: RoleGroup? = null) {
            edit = null
            launchTask {
                service.correct(data, turn, name, slot?.id)
                val label = name ?: slot?.label
                message = if (label == null) "已恢复自动归属" else "已标注为 $label"
            }
        }
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text("修改说话人") },
            text = {
                Column {
                    Text(data.preview.rows[turn].first.text, maxLines = 4)
                    var showGroups by remember { mutableStateOf(data.preview.rows[turn].second.group != null) }
                    Row {
                        TextButton({ showGroups = false }, enabled = showGroups) { Text("具名角色") }
                        TextButton({ showGroups = true }, enabled = !showGroups) { Text("通用音色") }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("查找角色、别名或通用音色") }, singleLine = true)
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        if (showGroups) items(RoleGroup.slots.keys.map(roster.profile::group).filter { slot ->
                            slot.label.contains(query, true) || slot.tags.any { it.contains(query, true) }
                        }) { slot ->
                            TextButton({ select(null, slot) }) { Text("${slot.label} · ${slot.voice ?: "默认"}") }
                        } else items(roster.profile.characters.filter { (name, style) ->
                            name.contains(query, true) || style.aliases.orEmpty().contains(query, true)
                        }.keys.toList()) { name ->
                            TextButton({ select(name) }) { Text("$name · ${roster.profile.characters[name]?.voice ?: "默认"}") }
                        }
                    }
                }
            },
            confirmButton = { TextButton({ edit = null }) { Text("取消") } },
            dismissButton = { TextButton({ select(null) }) { Text("恢复自动归属") } },
        )
    }
    estimate?.let { plan ->
        AlertDialog(
            onDismissRequest = { estimate = null },
            title = { Text(if (plan.retryUnassigned) "补跑本章未识别对白" else "确认 AI 归属") },
            text = { Text("预计发送 ${plan.chars} 个字符，约 ${plan.chars / 2}–${plan.chars} 个输入 token，分 ${plan.calls} 次请求。实际费用按接口计费。\n${saved.baseUrl}\n${saved.model}") },
            confirmButton = { TextButton({ estimate = null; runBatch(plan) }) { Text("发送并归属") } },
            dismissButton = { TextButton({ estimate = null }) { Text("取消") } },
        )
    }
}
