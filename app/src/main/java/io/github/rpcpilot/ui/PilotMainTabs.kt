package io.github.rpcpilot.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rpcpilot.app.HookClient
import io.github.rpcpilot.app.PilotKeepAlive
import io.github.rpcpilot.app.PilotRootRunner
import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.StepNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun OverviewTab(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    var nowTick by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { nowTick = System.currentTimeMillis(); delay(500L) } }

    val bridgeOk = ui.status?.optBoolean("bridgeReady") == true
    val healthy = ui.online && bridgeOk
    val cs = MaterialTheme.colorScheme
    val isDarkBg = cs.background.luminance() < 0.4f
    val bannerBg = when {
        healthy -> cs.primaryContainer
        ui.online -> cs.tertiaryContainer
        isDarkBg -> androidx.compose.ui.graphics.Color(0xFF3A1C1C)
        else -> cs.errorContainer
    }
    val bannerFg = when {
        healthy -> cs.onPrimaryContainer
        ui.online -> cs.onTertiaryContainer
        isDarkBg -> androidx.compose.ui.graphics.Color(0xFFFFDAD6)
        else -> cs.onErrorContainer
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Surface(color = bannerBg, shape = MaterialTheme.shapes.extraLarge) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (!ui.online) "模块未连接" else if (healthy) "运行正常" else "桥初始化中", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = bannerFg)
                        PTag(if (ui.online) "已注入" else "离线", if (healthy) "green" else "red")
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (ui.online) "PID ${ui.status?.optInt("pid")} · 目标应用后台存活即可，无需保持前台" else "请确认模块已启用，目标应用退到后台也能保持连接",
                        fontSize = 11.5.sp, color = bannerFg, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    PButton("唤醒目标应用", "tonal") {
                        scope.launchSafe {
                            val ok = withContext(Dispatchers.IO) { PilotKeepAlive.ensureOnline(ui.context, 0, 12000L) }
                            ui.toast(if (ok) "目标应用已在线" else "暂未拉起，可手动打开目标应用")
                            ui.refreshStatus()
                        }
                    }
                }
            }
        }

        item {
            val schedArr = ui.status?.optJSONArray("schedules")
            var nextObj: JSONObject? = null
            var nextMs = Long.MAX_VALUE
            if (schedArr != null) {
                for (i in 0 until schedArr.length()) {
                    val o = schedArr.getJSONObject(i)
                    if (o.optBoolean("enabled") && o.optLong("nextMs") > nowTick && o.optLong("nextMs") < nextMs) {
                        nextMs = o.optLong("nextMs"); nextObj = o
                    }
                }
            }
            PCard {
                Text("下一次定时", fontSize = 11.5.sp, color = cs.onSurfaceVariant)
                if (nextObj != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(nextObj.optString("name"), fontWeight = FontWeight.SemiBold, fontSize = 14.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(io.github.rpcpilot.model.PilotTime.formatMs(nextMs), fontFamily = FontFamily.Monospace, fontSize = 18.sp, color = cs.primary, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 3.dp))
                    val rem = (nextMs - nowTick).coerceAtLeast(0L)
                    Text("倒计时 ${rem / 3600000}h ${(rem % 3600000) / 60000}m ${(rem % 60000) / 1000}s", fontSize = 11.5.sp, color = cs.onSurfaceVariant)
                } else {
                    Text("暂无定时任务", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(vertical = 6.dp))
                }
                Spacer(Modifier.height(8.dp))
                PTagFlow {
                    PTag(if (ui.online) "模块 ✓" else "模块 ✕", if (ui.online) "green" else "red")
                    PTag(if (bridgeOk) "RPC 桥 ✓" else "RPC 桥 ✕", if (bridgeOk) "green" else "amber")
                    PTag("抓包 ${if (ui.captureConfig?.optBoolean("captureEnabled") != false) "开" else "关"}")
                }
            }
        }

        val running = ui.runs.filter { it.optBoolean("running") }
        if (running.isNotEmpty()) {
            item {
                val r = running.first()
                PCard(onClick = { ui.openRunDetail(r.optString("runId")); scope.launchSafe { ui.fetchRunDetail(r.optString("runId")) } }) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("正在执行：${r.optString("scriptName")}", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Text("查看", fontSize = 12.sp, color = cs.primary)
                    }
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    Text("已尝试 ${r.optInt("attempts")} 次 · ${r.optLong("elapsedMs")} ms", fontSize = 12.sp)
                    Text(r.optString("lastPreview"), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
                }
            }
        }

        val allRuns = ui.allRuns()
        item {
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("最近执行", fontWeight = FontWeight.SemiBold, fontSize = 14.5.sp)
                Spacer(Modifier.width(8.dp))
                if (allRuns.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { ui.showClearRunsConfirm = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 32.dp),
                    ) { Text("清空全部", fontSize = 11.5.sp, color = cs.error) }
                }
                Spacer(Modifier.weight(1f))
                Surface(
                    color = cs.primaryContainer.copy(alpha = 0.6f), shape = RoundedCornerShape(999.dp),
                    onClick = { ui.page = "runsAll" },
                ) {
                    Text("查看全部（${allRuns.size}）", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = cs.onPrimaryContainer, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }
        if (allRuns.isEmpty()) {
            item { PCard(modifier = Modifier.fillMaxWidth()) { Text("暂无执行记录。运行或演练脚本后，点击卡片即可查看完整执行详情。", fontSize = 12.sp, color = cs.onSurfaceVariant) } }
        } else {
            items(allRuns.take(3), key = { it.optString("runId") + "_" + it.optLong("startMs") }) { r ->
                PCard(onClick = {
                    ui.openRunDetail(r.optString("runId"))
                    scope.launchSafe { ui.fetchRunDetail(r.optString("runId")) }
                }) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(r.optString("scriptName"), fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(6.dp))
                        OutcomeBadge(r.optString("outcome"), r.optBoolean("running"))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("${r.optInt("attempts")} 次尝试 · ${r.optLong("elapsedMs")} ms · ${fmtTime(r.optLong("startMs"), "MM-dd HH:mm:ss")}", fontSize = 11.sp, color = cs.onSurfaceVariant)
                    Text(r.optString("lastPreview").ifBlank { r.optString("detail") }, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    Text("查看执行详情", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = cs.primary, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }

        item {
            PCard {
                Text("快捷工具", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.padding(bottom = 10.dp))
                ButtonGrid(3, listOf(
                    GridBtnItem("RPC 调试", "tonal") { ui.page = "rpcDebug" },
                    GridBtnItem("粘贴脚本", "outline") { scope.launchSafe { ui.pasteScriptFromClipboard() } },
                    GridBtnItem("演练首脚本", "outline") {
                        val first = ui.scripts.firstOrNull()
                        if (first == null) ui.toast("暂无脚本") else scope.launchSafe { ui.runScript(first, dryRun = true) }
                    },
                ))
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
fun ScriptsTab(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            ButtonGrid(2, listOf(
                GridBtnItem("新建直达脚本", "tonal") {
                    val s = PilotScript(name = "新建直达脚本", steps = listOf(StepNode(title = "RPC 调用", method = "", dataJson = "{\"bizCode\":\"\",\"params\":{}}")))
                    ui.editScript = s
                    scope.launchSafe { ui.saveScripts(ui.scripts + s, quiet = true); ui.page = "edit" }
                },
                GridBtnItem("粘贴剪贴板脚本", "outline") { scope.launchSafe { ui.pasteScriptFromClipboard() } },
            ))
            Text("支持粘贴 {methodName, requestData} 接口配置或完整脚本 JSON 一键导入", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, start = 2.dp))
        }

        if (ui.scripts.isEmpty()) {
            item { PCard(modifier = Modifier.fillMaxWidth()) { Text("暂无脚本。可从「抓包」页一键生成，或点上方新建 / 粘贴导入。", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        }

        items(ui.scripts, key = { it.id }) { s ->
            PCard {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(s.name, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        PTagFlow {
                            PTag(if (s.schedule.mode == "BURST") "定点触发" else s.schedule.mode, if (s.schedule.mode == "BURST") "green" else "blue")
                            if (s.dryRun) PTag("演练中", "amber")
                            PTag("${s.steps.size} 步")
                        }
                    }
                    Switch(checked = s.enabled, onCheckedChange = { on ->
                        val updated = ui.scripts.map { if (it.id == s.id) it.copy(enabled = on) else it }
                        scope.launchSafe { ui.saveScripts(updated, quiet = true) }
                    })
                }
                Text(s.schedule.describe(), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (s.steps.isNotEmpty()) {
                    Text(s.steps.joinToString(" → ") { it.title }, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ButtonGrid(3, listOf(
                        GridBtnItem("运行", "tonal") { scope.launchSafe { ui.runScript(s, dryRun = false) } },
                        GridBtnItem("演练", "outline") { scope.launchSafe { ui.runScript(s, dryRun = true) } },
                        GridBtnItem("编辑", "outline") { ui.editScript = s; ui.expandedStepId = null; ui.page = "edit" },
                    ))
                    ButtonGrid(3, listOf(
                        GridBtnItem("复制JSON", "outline") { ui.copyScriptJson(s) },
                        GridBtnItem("复制副本", "outline") {
                            val copy = s.copy(id = java.util.UUID.randomUUID().toString(), name = s.name + " 副本")
                            scope.launchSafe { ui.saveScripts(ui.scripts + copy); ui.toast("已生成副本「${copy.name}」") }
                        },
                        GridBtnItem("删除", "outline") {
                            scope.launchSafe { ui.saveScripts(ui.scripts.filter { it.id != s.id }); ui.toast("已删除脚本") }
                        },
                    ))
                }
            }
        }
        item { Spacer(Modifier.height(18.dp)) }
    }
}

@Composable
fun CaptureTab(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    val cs = MaterialTheme.colorScheme
    val enabled = ui.captureConfig?.optBoolean("captureEnabled", true) ?: true

    val exportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launchSafe {
                val text = withContext(Dispatchers.IO) { HookClient.get(ui.port, "/captureExport", 8000) }
                runCatching {
                    ui.context.contentResolver.openOutputStream(uri)?.use { out -> out.write((text ?: "{}").toByteArray(Charsets.UTF_8)) }
                    ui.toast("抓包日志已保存")
                }.onFailure { ui.toast("保存失败：${it.message}") }
            }
        }
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PCard {
                PSwitchRow("RPC 实时抓包", "仅采集小程序 RPC 接口请求与响应，已合并为单条记录", enabled) { on ->
                    scope.launchSafe { ui.updateCaptureConfig(enabled = on) }
                }
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    singleLine = true, placeholder = { Text("搜索接口名 / 参数 / 返回关键字", fontSize = 12.sp) },
                    shape = RoundedCornerShape(12.dp),
                )
                Spacer(Modifier.height(10.dp))
                ButtonGrid(3, listOf(
                    GridBtnItem("导出日志", "tonal") { exportLauncher.launch("rpc_capture_${System.currentTimeMillis()}.json") },
                    GridBtnItem("清空", "outline") {
                        scope.launchSafe {
                            withContext(Dispatchers.IO) { HookClient.post(ui.port, "/captureClear", "{}", 2000) }
                            ui.captureItems = emptyList(); ui.windowItems = emptyList()
                            ui.toast("抓包日志已清空")
                        }
                    },
                    GridBtnItem("录制点击", "outline") {
                        scope.launchSafe {
                            withContext(Dispatchers.IO) { HookClient.post(ui.port, "/captureWindow", JSONObject().put("ms", 3000).toString(), 2000) }
                            ui.windowCapturingUntil = System.currentTimeMillis() + 3000L
                            ui.toast("3 秒录制已开始，请去目标应用点一下目标按钮")
                        }
                    },
                ))
            }
        }

        if (ui.windowItems.isNotEmpty()) {
            item {
                val rem = (ui.windowCapturingUntil - System.currentTimeMillis()).coerceAtLeast(0L)
                PCard {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (rem > 0) "正在录制… ${(rem + 999) / 1000}s" else "本次录制捕获（${ui.windowItems.size} 条）", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text("点击生成脚本", fontSize = 11.sp, color = cs.primary)
                    }
                    Spacer(Modifier.height(6.dp))
                    ui.windowItems.takeLast(5).reversed().forEach { w ->
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = cs.primaryContainer.copy(alpha = 0.5f),
                            onClick = {
                                val s = PilotScript.directSubmitTemplate(w.optString("method"), StepNode.cleanCapturePayload(w.optString("request")))
                                ui.editScript = s
                                scope.launchSafe { ui.saveScripts(ui.scripts + s, quiet = true); ui.page = "edit" }
                            },
                        ) { Text(w.optString("method"), fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("all" to "全部", "ok" to "成功响应", "biz" to "业务未达成").forEach { (k, label) ->
                    FilterChip(selected = filter == k, onClick = { filter = k }, label = { Text(label, fontSize = 11.5.sp) })
                }
            }
        }

        val shown = ui.captureItems.filter { it.optString("type") == "ariver" }.filter { c ->
            val st = c.optString("status")
            val passFilter = when (filter) { "ok" -> st == "success" || st == "SUCCESS"; "biz" -> st != "success" && st != "SUCCESS"; else -> true }
            val passQuery = query.isBlank() || c.optString("method").contains(query, true) || c.optString("request").contains(query, true) || c.optString("response").contains(query, true)
            passFilter && passQuery
        }.asReversed()

        if (shown.isEmpty()) {
            item { PCard(modifier = Modifier.fillMaxWidth()) { Text(if (!ui.online) "目标应用模块未连接。确认模块已勾选目标应用后重启目标应用即可。" else "暂无 RPC 抓包记录。在目标应用里打开对应小程序操作后，这里会实时显示。", fontSize = 12.sp, color = cs.onSurfaceVariant, lineHeight = 18.sp) } }
        } else {
            items(shown.take(100), key = { it.optLong("id") }) { c ->
                val st = c.optString("status")
                PCard(onClick = { ui.selectedCap = c; ui.page = "capDetail" }) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(c.optString("method"), fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(6.dp))
                        PTag(st, when { st == "STOCK_INSUFFICIENT" -> "amber"; st == "success" || st == "SUCCESS" -> "green"; st == "fail" || st == "exception" -> "red"; else -> "grey" })
                    }
                    if (c.optString("response").isNotBlank()) {
                        Text(deepPrettyJson(c.optString("response")).replace("\n", " ").take(90), fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("${fmtTime(c.optLong("timeMs"))} · ${c.optLong("elapsedMs")}ms   点击看完整报文", fontSize = 10.5.sp, color = cs.primary)
                }
            }
        }
        item { Spacer(Modifier.height(18.dp)) }
    }
}

@Composable
fun CaptureDetailScreen(ui: PilotUiState, item: JSONObject) {
    val scope = rememberCoroutineScope()
    val live = ui.captureItems.firstOrNull { it.optLong("id") == item.optLong("id") } ?: item
    var tab by remember { mutableStateOf("req") }
    var formatted by remember { mutableStateOf(true) }

    val content = if (tab == "req") live.optString("request") else live.optString("response")
    val prettyText = remember(content) { deepPrettyJson(content) }
    val compactText = remember(content) { tryCompactJson(content) ?: content }
    val shown = if (formatted) prettyText else compactText

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PCard {
                Text(live.optString("method"), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                Spacer(Modifier.height(8.dp))
                PTagFlow {
                    PTag("耗时 ${live.optLong("elapsedMs")} ms", "green")
                    PTag(live.optString("status"))
                    PTag(fmtTime(live.optLong("timeMs"), "MM-dd HH:mm:ss"))
                }
            }
        }
        item {
            PCard {
                PChoiceRow(listOf("请求参数" to "req", "响应内容" to "res"), tab) { tab = it }
                Spacer(Modifier.height(6.dp))
                ButtonGrid(3, listOf(
                    GridBtnItem(if (formatted) "紧凑单行" else "美化格式化", if (formatted) "outline" else "tonal") { formatted = !formatted },
                    GridBtnItem("复制内容", "outline") { copyText(ui.context, shown) },
                    GridBtnItem("放大全屏", "tonal") { ui.openFullJson(if (tab == "req") "请求参数" else "响应内容", content) },
                ))
                if (formatted) Text("已美化：${shown.lines().size} 行", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
                else Text("紧凑单行（${shown.length} 字符）", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                PrettyJsonBox(raw = content, compact = !formatted, showLineNumbers = formatted, maxLines = 80)
            }
        }
        item {
            val cleaned = StepNode.cleanCapturePayload(live.optString("request"))
            PCard(modifier = Modifier.fillMaxWidth()) {
                Text("生成脚本", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.padding(bottom = 8.dp))
                PrettyJsonBox(raw = cleaned, showLineNumbers = false, maxLines = 8)
                Spacer(Modifier.height(10.dp))
                ButtonGrid(1, listOf(
                    GridBtnItem("转为直达提交脚本（无前置校验）", "filled") {
                        val s = PilotScript.directSubmitTemplate(live.optString("method"), cleaned)
                        ui.editScript = s
                        scope.launchSafe { ui.saveScripts(ui.scripts + s, quiet = true); ui.page = "edit" }
                    },
                    GridBtnItem("复制清洗后的业务参数 JSON", "outline") { copyText(ui.context, cleaned) },
                ))
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
fun LogsTab(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    val isScript = ui.logTab == "script"
    val logs = if (isScript) ui.scriptLogs else ui.runtimeLogs

    var textState by remember(ui.logTab) {
        mutableStateOf(buildLogBoxText(if (ui.logTab == "script") ui.scriptLogs else ui.runtimeLogs, true, ui.logTab == "script"))
    }
    var prettyMode by remember(ui.logTab) { mutableStateOf(true) }
    var autoSync by remember(ui.logTab) { mutableStateOf(true) }
    var editedByUser by remember(ui.logTab) { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var showClearLogConfirm by remember { mutableStateOf(false) }

    // 日志拉取后自动刷新到文本框（除非用户手动改过文本、点过格式化，或关闭了自动同步）
    LaunchedEffect(ui.runtimeLogs, ui.scriptLogs, ui.logTab, autoSync) {
        if (autoSync && !editedByUser) {
            textState = buildLogBoxText(if (ui.logTab == "script") ui.scriptLogs else ui.runtimeLogs, true, ui.logTab == "script")
        }
    }

    // 首次进入也立即触发一次拉取
    LaunchedEffect(Unit) { ui.refreshLogs() }

    fun doFormat(pretty: Boolean) {
        prettyMode = pretty
        textState = formatLogTextContent(textState, pretty)
        editedByUser = true // 防止后台轮询把刚格式化好的文本刷回
        ui.toast(if (pretty) "已格式化日志文本（${textState.lines().size} 行）" else "已压缩为紧凑格式（${textState.length} 字符）")
    }

    val saveLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) runCatching {
            ui.context.contentResolver.openOutputStream(uri)?.use { it.write(textState.toByteArray(Charsets.UTF_8)) }
            ui.toast("日志已保存到文件")
        }.onFailure { ui.toast("保存失败：${it.message}") }
    }

    Column(modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 14.dp, vertical = 10.dp)) {
        // 顶部控制卡片
        PCard {
            PChoiceRow(listOf("运行日志" to "runtime", "执行日志" to "script"), ui.logTab) { ui.logTab = it }
            Spacer(Modifier.height(8.dp))
            ButtonGrid(3, listOf(
                GridBtnItem("一键格式化", "tonal") { doFormat(true) },
                GridBtnItem("紧凑单行", "outline") { doFormat(false) },
                GridBtnItem("重新加载", "outline") {
                    scope.launchSafe {
                        editedByUser = false
                        ui.refreshLogs()
                        textState = buildLogBoxText(if (isScript) ui.scriptLogs else ui.runtimeLogs, true, isScript)
                        editedByUser = false
                        ui.toast("已从日志库重新加载")
                    }
                },
            ))
            Spacer(Modifier.height(8.dp))
            ButtonGrid(3, listOf(
                GridBtnItem("复制全部", "outline") {
                    copyText(ui.context, textState)
                    ui.toast("已复制 ${textState.length} 字符")
                },
                GridBtnItem("分享日志", "outline") { shareText(ui.context, if (isScript) "脚本执行日志" else "软件运行日志", textState) },
                GridBtnItem("保存文件", "outline") {
                    saveLauncher.launch("${if (isScript) "script" else "runtime"}_log_${System.currentTimeMillis()}.txt")
                },
            ))
            Spacer(Modifier.height(8.dp))
            ButtonGrid(3, listOf(
                GridBtnItem("放大编辑", "tonal") { fullscreen = true },
                GridBtnItem("清空输入框", "outline") { textState = ""; editedByUser = true; ui.toast("已清空当前文本框（未删除日志库，可点重新加载恢复）") },
                GridBtnItem("清空日志", "outline") { showClearLogConfirm = true },
            ))
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Log 文本（${textState.length} 字符）", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(
                if (autoSync && !editedByUser) "自动同步" else "自由编辑",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
            )
        }

        // 单个完整 log 文本框（可滚动、可长按全选复制、可直接粘贴/修改）
        OutlinedTextField(
            value = textState,
            onValueChange = { textState = it; editedByUser = true },
            modifier = Modifier.fillMaxWidth().weight(1f),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 17.sp),
            shape = RoundedCornerShape(12.dp),
        )
        Spacer(Modifier.height(6.dp))
    }

    // 全屏放大编辑弹窗
    if (fullscreen) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { fullscreen = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(14.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (isScript) "脚本执行日志 · 放大编辑" else "运行日志 · 放大编辑", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { fullscreen = false }) { Text("完成", fontWeight = FontWeight.Bold) }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { doFormat(true) }, modifier = Modifier.weight(1f)) { Text("一键格式化", fontSize = 12.sp) }
                        OutlinedButton(onClick = { doFormat(false) }, modifier = Modifier.weight(1f)) { Text("紧凑单行", fontSize = 12.sp) }
                        OutlinedButton(onClick = { copyText(ui.context, textState); ui.toast("已复制") }, modifier = Modifier.weight(1f)) { Text("复制", fontSize = 12.sp) }
                    }
                    OutlinedTextField(
                        value = textState,
                        onValueChange = { textState = it; editedByUser = true },
                        modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 18.sp),
                    )
                }
            }
        }
    }

    if (showClearLogConfirm) {
        AlertDialog(
            onDismissRequest = { showClearLogConfirm = false },
            title = { Text("确认清空日志？", fontWeight = FontWeight.Bold) },
            text = { Text("将清空「${if (isScript) "脚本执行日志" else "软件运行日志"}」在本地仓库与模块侧的所有历史日志，清空后不可恢复。", lineHeight = 20.sp) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearLogConfirm = false
                        scope.launchSafe {
                            ui.clearLogs(if (isScript) "script" else "runtime")
                            textState = ""
                            editedByUser = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text("确认清空") }
            },
            dismissButton = { OutlinedButton(onClick = { showClearLogConfirm = false }) { Text("取消") } },
        )
    }
}

@Composable
fun SettingsTab(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    var wakingTarget by remember { mutableStateOf(false) }
    // 进入设置页自动检测 Root 状态，无需手动点按钮
    LaunchedEffect(Unit) {
        if (ui.rootText == "未检测") {
            val has = withContext(Dispatchers.IO) { PilotRootRunner.hasRoot() }
            ui.rootText = if (has) "已授权 (uid=0)" else "未授权（请在 Root 管理器允许）"
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PCard {
                Text("Root 与后台保活", fontWeight = FontWeight.Bold, fontSize = 14.5.sp, modifier = Modifier.padding(bottom = 4.dp))
                PInfoRow("Root 权限", ui.rootText, valueGreen = ui.rootText.contains("已授权"))
                var keepAliveOn by remember { mutableStateOf(PilotKeepAlive.isKeepAliveEnabled(ui.context)) }
                PSwitchRow("后台保活巡检", "每 3 分钟检查一次；断开时自动唤醒拉起（目标应用无需前台）", keepAliveOn) { on ->
                    keepAliveOn = on
                    PilotKeepAlive.setKeepAliveEnabled(ui.context, on)
                }
                Spacer(Modifier.height(8.dp))
                ButtonGrid(2, listOf(
                    GridBtnItem("一键写入后台白名单", "tonal") {
                        scope.launchSafe {
                            val has = withContext(Dispatchers.IO) { PilotRootRunner.hasRoot() }
                            ui.rootText = if (has) "已授权 (uid=0)" else "未授权（请在 Root 管理器允许）"
                            if (has) ui.toast(withContext(Dispatchers.IO) { PilotRootRunner.setupWhitelists("io.github.rpcpilot.app") })
                            else ui.toast("未获取到 Root，请在 KernelSU 中允许本应用")
                        }
                    },
                    GridBtnItem(if (wakingTarget) "唤醒中…" else "唤醒目标应用", "outline") {
                        if (!wakingTarget) scope.launchSafe {
                            wakingTarget = true
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    PilotKeepAlive.ensureOnline(ui.context, 0, 10000L)
                                }
                                ui.refreshStatus()
                                ui.toast(if (ok) "目标应用已在线" else "已发送唤醒指令（后台冷启动可能需要稍等片刻）")
                            } finally {
                                wakingTarget = false
                            }
                        }
                    },
                ))
            }
        }

        item {
            PCard {
                Text("定时可靠性测试", fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                Text("预约 1 分钟后触发一次系统闹钟演练，到点推送带「实际偏差毫秒数」的系统通知。可锁屏测试无人值守唤醒精度。", fontSize = 11.5.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                PButton("预约 1 分钟后唤醒演练", "tonal", Modifier.fillMaxWidth()) {
                    scope.launchSafe {
                        val r = withContext(Dispatchers.IO) { HookClient.post(ui.port, "/testWake", JSONObject().put("scriptId", "wake_${System.currentTimeMillis()}").toString(), 3000) }
                        ui.toast(if (r != null) "已预约，请锁屏等待系统通知" else "预约失败：模块未连接")
                    }
                }
            }
        }

        item {
            PCard {
                Text("外观与调试工具", fontWeight = FontWeight.Bold, fontSize = 14.5.sp, modifier = Modifier.padding(bottom = 6.dp))
                PSwitchRow("深色主题", "切换深色 / 浅色外观，立即生效", ui.dark) { ui.applyDark(it) }
                Spacer(Modifier.height(8.dp))
                PButton("打开 RPC 调试工具", "outline", Modifier.fillMaxWidth()) { ui.page = "rpcDebug" }
            }
        }

        item {
            PCard {
                Text("关于 RPC 脚本助手", fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                Text("版本 1.0.0\n• 运行于 LSPosed (libxposed API 102)，直接调用宿主原生 RPC 桥完成接口调用。\n• 同一时间请勿开启其他同类 RPC 模块。", fontSize = 11.5.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
fun RpcDebugScreen(ui: PilotUiState) {
    val scope = rememberCoroutineScope()
    var method by remember { mutableStateOf("") }
    var data by remember { mutableStateOf("{\n  \"bizCode\": \"\",\n  \"params\": {}\n}") }
    var result by remember { mutableStateOf("") }
    var elapsed by remember { mutableStateOf(0L) }
    var conc by remember { mutableStateOf("1") }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PCard {
                Text("接口名 method", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
                OutlinedTextField(value = method, onValueChange = { method = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("请输入接口名 method", fontSize = 12.sp) }, textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp))
                JsonInputField("请求参数 JSON（业务内层参数）", data, { data = it }, ui.context, minLines = 4)
                Spacer(Modifier.height(8.dp))
                Text("并发包数（1~5）", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PChoiceRow(listOf("1" to "1", "2" to "2", "3" to "3", "4" to "4", "5" to "5"), conc) { conc = it }
                Spacer(Modifier.height(10.dp))
                ButtonGrid(2, listOf(
                    GridBtnItem(if (ui.busy) "调用中…" else "立即调用", "filled") {
                        if (!ui.busy) scope.launchSafe {
                            ui.busy = true
                            val body = JSONObject().apply { put("method", method); put("data", data); put("timeoutMs", 6000L); put("concurrency", conc.toIntOrNull() ?: 1) }
                            val res = withContext(Dispatchers.IO) { HookClient.post(ui.port, "/runRpc", body.toString(), 18000) }
                            ui.busy = false
                            if (res != null) { val o = JSONObject(res); result = o.optString("raw").ifBlank { o.optString("error") }; elapsed = o.optLong("elapsedMs") }
                            else result = "模块未连接（请检查 LSPosed 是否已勾选目标应用并重启目标应用）"
                        }
                    },
                    GridBtnItem("保存为直达脚本", "tonal") {
                        val s = PilotScript.directSubmitTemplate(method.trim(), data)
                        ui.editScript = s
                        scope.launchSafe { ui.saveScripts(ui.scripts + s, quiet = true); ui.page = "edit" }
                    },
                ))
            }
        }
        if (result.isNotBlank()) {
            item {
                PCard(onClick = { ui.openFullJson("调试返回结果", result) }) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("返回结果（点击放大查看）", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        PTag("${elapsed} ms", "green")
                    }
                    PrettyJsonBox(raw = result, maxLines = 40)
                    Spacer(Modifier.height(8.dp))
                    ButtonGrid(2, listOf(
                        GridBtnItem("复制结果", "outline") { copyText(ui.context, result) },
                        GridBtnItem("全屏查看", "tonal") { ui.openFullJson("调试返回结果", result) },
                    ))
                }
            }
        }
        item { Spacer(Modifier.height(18.dp)) }
    }
}
