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

private data class Estimate(val chapters: IntRange, val calls: Int, val chars: Long)

@Composable
internal fun AttributionDialog(book: String, state: ReaderUiState, dismiss: () -> Unit) {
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
    var message by remember { mutableStateOf("") }
    var estimate by remember(service) { mutableStateOf<Estimate?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var review by remember(service, chapter, current) { mutableStateOf<ChapterReview?>(null) }
    var edit by remember(chapter) { mutableStateOf<Int?>(null) }
    var expanded by remember { mutableStateOf(true) }
    val busy = job != null
    DisposableEffect(service) {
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

    fun prepare(indices: IntRange) = launchTask {
        if (roster.profile.characters.isEmpty()) throw AttributionFailure("请先添加角色音色")
        if (saved.model.isBlank() || !saved.hasKey) throw AttributionFailure("请在设置中填写模型和 AI API Key")
        var chars = 0L
        var calls = 0
        for (i in indices) {
            message = "估算中 ${i - indices.first + 1}/${indices.count()}"
            val prompts = withContext(Dispatchers.Default) { service.plan(i, chapters[i].content) }
            calls += prompts.size
            chars += prompts.sumOf { it.chars.toLong() }
        }
        message = if (calls == 0) "已缓存或没有待归属的对白" else ""
        if (calls > 0) estimate = Estimate(indices, calls, chars)
    }

    fun runBatch(indices: IntRange) = launchTask {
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
                    service.run(i, chapters[i].content) { prompt -> AttributionClient.assign(saved, key, prompt) }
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
                        addProperty("speaker", item.speaker)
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
                        Row {
                            TextButton({ prepare(chapter..chapter) }, enabled = !busy) { Text("本章 AI 归属") }
                            TextButton({ prepare(chapters.indices) }, enabled = !busy) { Text("全书批量") }
                        }
                    } else Text("可在设置中开启 AI 角色归属。")
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (message.isNotBlank()) Text(message)
                    val data = review
                    if (data != null) {
                        val manual = data.assignments.manual
                        val assigned = data.assignments.ai.orEmpty().keys.count { it !in manual }
                        val total = data.preview.rows.size
                        TextButton({ expanded = !expanded }) {
                            Text("AI 归属 $assigned/$total · 人工 ${manual.size} · ${if (expanded) "收起" else "展开"}")
                        }
                        Text("总覆盖率 ${data.preview.coverage}% · 点击对白修改，重新开始朗读后生效。", style = MaterialTheme.typography.bodySmall)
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
                    itemsIndexed(data.preview.rows) { i, (turn, decision) ->
                        val ai = data.assignments.ai?.get(i)
                        val source = when {
                            i in data.assignments.manual -> "人工"
                            ai != null -> "AI ${(ai.confidence * 100).roundToInt()}%"
                            decision.ruleIndex != null -> "规则 #${decision.ruleIndex + 1}"
                            decision.inferred -> "双人轮替"
                            decision.speaker != null -> "旁白线索"
                            else -> "兜底"
                        }
                        Column(Modifier.fillMaxWidth().clickable(enabled = !busy) { edit = i }.padding(vertical = 6.dp)) {
                            Text(turn.text)
                            Text("→ ${decision.speaker ?: "未识别"} · $source", color = MaterialTheme.colorScheme.primary)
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
        fun select(name: String?) {
            edit = null
            launchTask {
                service.correct(data, turn, name)
                message = if (name == null) "已恢复自动归属" else "已标注为 $name"
            }
        }
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text("修改说话人") },
            text = {
                Column {
                    Text(data.preview.rows[turn].first.text, maxLines = 4)
                    OutlinedTextField(query, { query = it }, label = { Text("查找角色或别名") }, singleLine = true)
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(roster.profile.characters.filter { (name, style) ->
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
            title = { Text("确认 AI 归属") },
            text = { Text("预计发送 ${plan.chars} 个字符，约 ${plan.chars / 2}–${plan.chars} 个输入 token，分 ${plan.calls} 次请求。实际费用按接口计费。\n${saved.baseUrl}\n${saved.model}") },
            confirmButton = { TextButton({ estimate = null; runBatch(plan.chapters) }) { Text("发送并归属") } },
            dismissButton = { TextButton({ estimate = null }) { Text("取消") } },
        )
    }
}
