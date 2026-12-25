package io.github.rpcpilot.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rpcpilot.ui.theme.AppTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PilotMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        io.github.rpcpilot.app.PilotKeepAlive.schedulePeriodicKeepAlive(this)
        // 自动写入电池/后台白名单（Root），防止 ColorOS 冻结后台的目标应用进程导致连接断开
        Thread {
            runCatching {
                if (io.github.rpcpilot.app.PilotRootRunner.hasRoot()) {
                    io.github.rpcpilot.app.PilotRootRunner.setupWhitelists("io.github.rpcpilot.app")
                }
            }
        }.start()
        setContent {
            val ui = remember { PilotUiState(applicationContext) }
            // 状态栏/导航栏图标颜色随主题切换：浅色背景用深色图标，避免白底白字看不见时间电量
            LaunchedEffect(ui.dark) {
                runCatching {
                    val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !ui.dark
                    controller.isAppearanceLightNavigationBars = !ui.dark
                }
            }
            AppTheme(darkTheme = ui.dark, dynamicColor = false) { PilotAppRoot(ui) }
        }
    }
}

fun kotlinx.coroutines.CoroutineScope.launchSafe(block: suspend () -> Unit) {
    this.launch { runCatching { block() } }
}

fun copyText(context: android.content.Context, text: String) {
    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    cm.setPrimaryClip(android.content.ClipData.newPlainText("rpcpilot", text))
    android.widget.Toast.makeText(context, "已复制", android.widget.Toast.LENGTH_SHORT).show()
}

fun shareText(context: android.content.Context, title: String, text: String) {
    runCatching {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_SUBJECT, title)
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "分享日志").apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) })
    }.onFailure { copyText(context, text) }
}

fun fmtTime(ms: Long, pattern: String = "HH:mm:ss.SSS"): String =
    if (ms <= 0L) "-" else SimpleDateFormat(pattern, Locale.CHINA).format(Date(ms))

@Composable
fun PilotAppRoot(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    val page = ui.page

    LaunchedEffect(ui.tab, ui.page) {
        // 切到日志页先用本地仓库秒显（不等待任何回环请求）
        if (ui.tab == 3) {
            runCatching { ui.refreshLogs() }
        }
        ui.refreshScripts()
        ui.refreshStatus()
        while (true) {
            if (ui.tab == 2 || ui.page == "capDetail") ui.refreshCaptures()
            if (ui.tab == 0 || ui.page == "runDetail" || ui.tab == 1) ui.refreshStatus()
            if (ui.tab == 3) ui.refreshLogs()
            delay(if (ui.tab == 2 || ui.page == "capDetail") 1200L else 2000L)
        }
    }

    LaunchedEffect(page, ui.runDetail?.optString("runId")) {
        val rid = ui.runDetail?.optString("runId")
        if (page == "runDetail" && !rid.isNullOrBlank()) {
            ui.fetchRunDetail(rid)
            while (ui.page == "runDetail" && ui.runDetail?.optBoolean("running") == true) {
                delay(1500L)
                ui.fetchRunDetail(rid)
            }
        }
    }

    BackHandler(enabled = ui.page != null) {
        ui.page = when (ui.page) {
            "schedule" -> "edit"
            "fullJson" -> ui.prevPageBeforeFull ?: "runDetail"
            "runDetail" -> ui.prevPageBeforeRun
            else -> null
        }
    }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            val topBar: @Composable () -> Unit = {
                when (page) {
                    "edit" -> PTopBar("编辑脚本", ui.editScript?.name, onBack = { ui.page = null }) {
                        HeaderPill("保存", primary = true) {
                            ui.editScript?.let { s ->
                                val list = ui.scripts.filter { it.id != s.id } + s
                                scope.launchSafe { ui.saveScripts(list); ui.page = null }
                            }
                        }
                    }
                    "schedule" -> PTopBar("定时执行策略", "自动计算下次触发时间", onBack = { ui.page = "edit" }) {
                        HeaderPill("使用说明") { ui.showScheduleHelp = true }
                    }
                    "capDetail" -> PTopBar("抓包详情", onBack = { ui.page = null })
                    "runsAll" -> PTopBar("最近执行", "全部执行记录", onBack = { ui.page = null })
                    "runDetail" -> PTopBar("执行详情", onBack = { ui.page = ui.prevPageBeforeRun })
                    "fullJson" -> PTopBar(ui.fullJsonTitle, onBack = { ui.page = ui.prevPageBeforeFull ?: "runDetail" }) {
                        HeaderPill("复制") { copyText(ui.context, ui.fullJsonContent) }
                    }
                    "rpcDebug" -> PTopBar("RPC 调试", "敏感功能请谨慎操作避免风控", onBack = { ui.page = null })
                    else -> PTopBar(
                        title = when (ui.tab) { 0 -> "概览"; 1 -> "脚本"; 2 -> "抓包"; 3 -> "日志"; else -> "设置" },
                    ) {
                        when (ui.tab) {
                            0 -> HeaderPill("刷新", primary = false) { scope.launchSafe { ui.refreshStatus(); ui.refreshScripts() } }
                            1 -> HeaderPill("粘贴导入") { scope.launchSafe { ui.pasteScriptFromClipboard() } }
                            else -> {}
                        }
                    }
                }
            }
            topBar()

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (page) {
                    "edit" -> ui.editScript?.let { ScriptEditorScreen(ui, it) }
                    "schedule" -> ui.editScript?.let { ScheduleEditorScreen(ui, it) }
                    "capDetail" -> ui.selectedCap?.let { CaptureDetailScreen(ui, it) }
                    "runDetail" -> RunDetailScreen(ui)
                    "runsAll" -> AllRunsScreen(ui)
                    "fullJson" -> FullJsonScreen(ui)
                    "rpcDebug" -> RpcDebugScreen(ui)
                    else -> when (ui.tab) {
                        0 -> OverviewTab(ui)
                        1 -> ScriptsTab(ui)
                        2 -> CaptureTab(ui)
                        3 -> LogsTab(ui)
                        else -> SettingsTab(ui)
                    }
                }
            }

            // 仅一级页面（概览/脚本/抓包/日志/设置）显示底部导航；二级/三级页面隐藏
            if (page == null) {
                PBottomNav(current = ui.tab, onSelect = { idx -> ui.page = null; ui.tab = idx })
            }
        }
    }
}

@Composable
fun FullJsonScreen(ui: PilotUiState) {
    val raw = ui.fullJsonContent
    var pretty by remember(raw) { mutableStateOf(true) }
    val prettyText = remember(raw) { deepPrettyJson(raw) }
    val compactText = remember(raw) { tryCompactJson(raw) ?: raw.lines().joinToString(" ") { it.trim() }.replace(Regex("\\s+"), " ") }
    val isJsonLike = remember(raw) { formatJsonCompact(raw) != null || prettyText != raw }
    val text = if (pretty) prettyText else compactText
    Column(modifier = Modifier.fillMaxSize().imePadding().padding(14.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PButton("美化格式化", if (pretty) "tonal" else "outline", Modifier.weight(1f)) { pretty = true }
            PButton("紧凑单行", if (!pretty) "tonal" else "outline", Modifier.weight(1f)) { pretty = false }
            PButton("复制全部", "outline", Modifier.weight(1f)) { copyText(ui.context, text) }
        }
        if (!isJsonLike) {
            Text("当前内容不是标准 JSON，已按原文显示", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        } else {
            Text(if (pretty) "已美化：${text.lines().size} 行 · 自动展开嵌套 JSON" else "紧凑单行：${text.length} 字符", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(8.dp))
        // 美化后的语法高亮 JSON 视图（可上下/左右滑动，长按可选中复制）
        PrettyJsonBox(
            raw = raw, compact = !pretty, showLineNumbers = pretty,
            modifier = Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()),
        )
    }
}

/** 最近执行 · 全部记录页（概览页“查看全部”进入） */
@Composable
fun AllRunsScreen(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    val all = ui.allRuns()
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("共 ${all.size} 条执行记录", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("点击任意一条查看详情", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (all.isEmpty()) {
            item {
                PCard(modifier = Modifier.fillMaxWidth()) {
                    Text("暂无执行记录。去「脚本」页运行或演练后，这里会显示全部历史报告。", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 18.sp)
                }
            }
        } else {
            itemsIndexed(all, key = { _, r -> r.optString("runId") + "_" + r.optLong("startMs") }) { _, r ->
                PCard(modifier = Modifier.fillMaxWidth(), onClick = {
                    ui.openRunDetail(r.optString("runId"))
                    scope.launchSafe { ui.fetchRunDetail(r.optString("runId")) }
                }) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(r.optString("scriptName").ifBlank { "未命名脚本" }, fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Spacer(Modifier.width(6.dp))
                        if (r.optBoolean("dryRun")) { PTag("演练", "blue"); Spacer(Modifier.width(4.dp)) }
                        OutcomeBadge(r.optString("outcome"), r.optBoolean("running"))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("${r.optInt("attempts")} 次尝试 · ${r.optLong("elapsedMs")} ms · ${fmtTime(r.optLong("startMs"), "yyyy-MM-dd HH:mm:ss")}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val preview = r.optString("lastPreview").ifBlank { r.optString("detail") }.ifBlank { r.optString("triggeredBy") }
                    if (preview.isNotBlank()) Text(preview, fontSize = 11.5.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    Text("查看执行详情", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        item { Spacer(Modifier.height(18.dp)) }
    }
}

@Composable
fun OutcomeBadge(outcome: String, running: Boolean = false) {
    if (running) { PTag("执行中", "blue"); return }
    when (outcome) {
        "SUCCESS" -> PTag("达成目标", "green")
        "BUSINESS" -> PTag("业务未达成", "amber")
        else -> PTag("执行异常", "red")
    }
}

@Composable
fun RunDetailScreen(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    val d = ui.runDetail ?: run {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("暂无数据") }
        return
    }
    val itemsArr = d.optJSONArray("items")
    val list = mutableListOf<org.json.JSONObject>()
    if (itemsArr != null) for (i in 0 until itemsArr.length()) list.add(itemsArr.getJSONObject(i))

    fun fullText(): String = d.toString(2)

    val saveLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) runCatching {
            ui.context.contentResolver.openOutputStream(uri)?.use { it.write(fullText().toByteArray(Charsets.UTF_8)) }
            ui.toast("报告已保存")
        }
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(d.optString("scriptName"), fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    OutcomeBadge(d.optString("outcome"), d.optBoolean("running"))
                }
                Spacer(Modifier.height(8.dp))
                Text("总尝试 ${d.optInt("attempts")} 次 · 耗时 ${d.optLong("elapsedMs")} ms · ${if (d.optBoolean("dryRun")) "演练" else "正式执行"}", fontSize = 12.sp)
                Text("时间 ${fmtTime(d.optLong("startMs"), "yyyy-MM-dd HH:mm:ss.SSS")}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
                val detail = d.optString("detail")
                if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(12.dp))
                ButtonGrid(2, listOf(
                    GridBtnItem("复制报告", "tonal") { copyText(ui.context, fullText()) },
                    GridBtnItem("分享报告", "outline") { shareText(ui.context, "执行报告 - " + d.optString("scriptName"), fullText()) },
                    GridBtnItem("保存报告文件", "outline") { saveLauncher.launch("run_${d.optLong("startMs")}.txt") },
                    GridBtnItem("全部步骤报文全屏看", "outline") {
                        val sb = StringBuilder()
                        list.forEachIndexed { i, it -> sb.append("【${i + 1}】${it.optString("title")} (${it.optString("ts")})\n请求：${it.optString("request")}\n响应：${it.optString("response")}\n\n") }
                        ui.openFullJson("全部执行明细", sb.toString())
                    },
                ))
            }
        }
        itemsIndexed(list, key = { i, _ -> "$i" }) { _, item ->
            var exp by remember(item) { mutableStateOf(false) }
            PCard(onClick = { exp = !exp }) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(item.optString("title").ifBlank { item.optString("kind") }, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (item.has("ms")) { Spacer(Modifier.width(6.dp)); PTag("${item.optLong("ms")} ms") }
                }
                val note = item.optString("note")
                if (note.isNotBlank()) Text(note, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                Text(fmtTime(item.optLong("ts")), fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
                if (exp) {
                    val req = item.optString("request")
                    val resp = item.optString("response")
                    if (req.isNotBlank()) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("请求参数", fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                            Text("复制 / 全屏", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { ui.openFullJson("请求参数", req) }.padding(horizontal = 6.dp))
                        }
                        PrettyJsonBox(raw = req, maxLines = 60)
                    }
                    if (resp.isNotBlank()) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("响应内容", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                            Text("复制 / 全屏", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { ui.openFullJson("响应内容", resp) }.padding(horizontal = 6.dp))
                        }
                        PrettyJsonBox(raw = resp, maxLines = 60)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }
}
