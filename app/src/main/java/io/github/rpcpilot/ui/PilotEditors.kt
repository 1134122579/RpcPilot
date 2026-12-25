package io.github.rpcpilot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rpcpilot.app.HookClient
import io.github.rpcpilot.core.CronUtil
import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.ScheduleRule
import io.github.rpcpilot.model.StepNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
private fun NumField(label: String, value: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    Column(modifier = modifier) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(bottom = 4.dp))
        OutlinedTextField(
            value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth(),
            singleLine = true, shape = RoundedCornerShape(10.dp),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        )
    }
}

/* ==================== 脚本编辑器 ==================== */

@Composable
fun ScriptEditorScreen(ui: PilotUiState, initial: PilotScript) {
    val scope = rememberCoroutineScope()
    var s by remember(initial.id) { mutableStateOf(initial) }
    var showRuleCfg by remember { mutableStateOf(false) }

    fun update(list: List<StepNode>) {
        s = s.copy(steps = list)
        ui.editScript = s
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            PCard {
                Text("脚本名称", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = s.name, onValueChange = { s = s.copy(name = it); ui.editScript = s }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(10.dp))
                Spacer(Modifier.height(8.dp))
                PSwitchRow("演练模式（拦截写请求）", "开启后消耗型接口只打印参数，不真实发送", s.dryRun) { v -> s = s.copy(dryRun = v); ui.editScript = s }
                Spacer(Modifier.height(6.dp))
                ButtonGrid(3, listOf(
                    GridBtnItem("定时策略", "tonal") { ui.editScript = s; ui.page = "schedule" },
                    GridBtnItem("演练", "outline") { scope.launchSafe { ui.runScript(s, dryRun = true) } },
                    GridBtnItem("运行", "filled") { scope.launchSafe { ui.runScript(s, dryRun = false) } },
                ))
                Spacer(Modifier.height(8.dp))
                ButtonGrid(2, listOf(
                    GridBtnItem("复制脚本 JSON", "outline") { ui.copyScriptJson(s) },
                    GridBtnItem("复制脚本副本", "outline") {
                        val copy = s.copy(id = java.util.UUID.randomUUID().toString(), name = s.name + " 副本")
                        scope.launchSafe { ui.saveScripts(ui.scripts + copy); ui.toast("已生成副本"); ui.editScript = copy; s = copy }
                    },
                ))
            }
        }

        item {
            PCard(onClick = { showRuleCfg = !showRuleCfg }) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("成功与终止判定规则", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(if (showRuleCfg) "收起" else "修改", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                if (showRuleCfg) {
                    NumField("成功字段路径（如 resultData.success 或 promotion.vouchers[0].actionUrl）", s.successPath) { s = s.copy(successPath = it); ui.editScript = s }
                    NumField("成功字段期望值（留空表示值非空即为成功）", s.successValue) { s = s.copy(successValue = it); ui.editScript = s }
                    NumField("成功文本匹配（未填路径时生效）", s.successText) { s = s.copy(successText = it); ui.editScript = s }
                    NumField("终止关键词（逗号分隔，命中即停）", s.stopKeywords) { s = s.copy(stopKeywords = it); ui.editScript = s }
                }
            }
        }

        item {
            Text("步骤列表（${s.steps.size} 步）· 点击卡片就地展开", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 2.dp))
        }

        items(s.steps, key = { it.id }) { step ->
            StepEditorCard(
                ui = ui, step = step, script = s,
                expanded = ui.expandedStepId == step.id,
                onToggle = { ui.expandedStepId = if (ui.expandedStepId == step.id) null else step.id },
                onChanged = { u -> update(s.steps.map { if (it.id == step.id) u else it }) },
                onDelete = { update(s.steps.filter { it.id != step.id }) },
                onMoveUp = {
                    val idx = s.steps.indexOfFirst { it.id == step.id }
                    if (idx > 0) { val l = s.steps.toMutableList(); val t = l[idx - 1]; l[idx - 1] = l[idx]; l[idx] = t; update(l) }
                },
                onMoveDown = {
                    val idx = s.steps.indexOfFirst { it.id == step.id }
                    if (idx >= 0 && idx < s.steps.size - 1) { val l = s.steps.toMutableList(); val t = l[idx + 1]; l[idx + 1] = l[idx]; l[idx] = t; update(l) }
                },
                onDuplicate = {
                    val fresh = step.copy(id = java.util.UUID.randomUUID().toString(), title = step.title + " 副本")
                    val idx = s.steps.indexOfFirst { it.id == step.id }
                    val l = s.steps.toMutableList()
                    if (idx >= 0) l.add(idx + 1, fresh) else l.add(fresh)
                    update(l); ui.toast("已复制该步骤")
                },
            )
        }

        item {
            Text("添加步骤", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 2.dp, bottom = 4.dp))
            ButtonGrid(2, listOf(
                GridBtnItem("RPC 调用", "tonal") {
                    val st = StepNode(title = "RPC 调用", method = "", dataJson = "{}")
                    update(s.steps + st); ui.expandedStepId = st.id
                },
                GridBtnItem("条件判断", "outline") {
                    val st = StepNode(type = "CONDITION", title = "条件判断", condLeft = "response", condOp = "contains", condRight = "success")
                    update(s.steps + st); ui.expandedStepId = st.id
                },
                GridBtnItem("延时", "outline") {
                    val st = StepNode(type = "DELAY", title = "延时", delayMs = 500L)
                    update(s.steps + st); ui.expandedStepId = st.id
                },
                GridBtnItem("循环块", "outline") {
                    val st = StepNode(type = "LOOP", title = "循环重试块", loopIntervalMs = 120L, loopMaxMs = 20000L, loopMaxCount = 100)
                    update(s.steps + st); ui.expandedStepId = st.id
                },
            ))
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StepEditorCard(
    ui: PilotUiState, step: StepNode, script: PilotScript,
    expanded: Boolean, onToggle: () -> Unit, onChanged: (StepNode) -> Unit,
    onDelete: () -> Unit, onMoveUp: () -> Unit, onMoveDown: () -> Unit, onDuplicate: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var showAdv by remember(step.id) { mutableStateOf(false) }
    var pickField by remember { mutableStateOf<Pair<String, String>?>(null) }
    val testObj = ui.stepTestResults[step.id]
    val testRaw = testObj?.optString("response")

    PCard {
        Column {
            Row(modifier = Modifier.fillMaxWidth().clickable { onToggle() }, verticalAlignment = Alignment.CenterVertically) {
                Surface(color = if (step.type == "RPC") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(10.dp)) {
                    Text(when (step.type) { "RPC" -> "RPC"; "CONDITION" -> "IF"; "LOOP" -> "↻"; else -> "⏱" }, fontWeight = FontWeight.Bold, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(step.title.ifBlank { step.type }, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(
                        when (step.type) {
                            "RPC" -> step.method.ifBlank { "未填写接口名" }
                            "LOOP" -> "间隔 ${step.loopIntervalMs}ms · ${step.loopMaxMs}ms · ${step.loopMaxCount} 次"
                            "CONDITION" -> "${step.condLeft} ${step.condOp} ${step.condRight}"
                            else -> "延时 ${step.delayMs}ms"
                        },
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(if (expanded) "收起" else "编辑", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }

            if (step.isWrite && step.type == "RPC") {
                Spacer(Modifier.height(6.dp))
                PTagFlow { PTag("写操作", "amber"); PTag(if (step.lockOnSuccess) "成功最多 1 次" else "未锁", if (step.lockOnSuccess) "green" else "red") }
            }

            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f))
                when (step.type) {
                    "RPC" -> {
                        NumField("步骤标题", step.title) { onChanged(step.copy(title = it)) }
                        NumField("接口名 method", step.method) { m -> onChanged(step.copy(method = m, isWrite = step.isWrite || StepNode.looksLikeWrite(m))) }
                        JsonInputField("请求参数（业务 JSON，支持 {{变量名}} 与 {{now}}）", step.dataJson, { onChanged(step.copy(dataJson = it, isWrite = step.isWrite || StepNode.looksLikeWrite(it))) }, ui.context, minLines = 4)
                        val suspicious = StepNode.findSuspiciousFields(step.dataJson)
                        if (suspicious.isNotEmpty()) Text("提示：含疑似时效字段 ${suspicious.joinToString("、")}，可改为 {{now}} 或前置步骤变量", fontSize = 11.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))

                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            NumField("重试窗口 (ms, 0=单次)", step.repeatMaxMs.toString(), Modifier.weight(1f)) { onChanged(step.copy(repeatMaxMs = it.toLongOrNull() ?: 0L)) }
                            NumField("重试间隔 (ms)", step.repeatIntervalMs.toString(), Modifier.weight(1f)) { onChanged(step.copy(repeatIntervalMs = it.toLongOrNull() ?: 120L)) }
                        }
                        PLabel("并发包数（1~5，任一成功取消其余）")
                        PChoiceRow(listOf("1" to "1", "2" to "2", "3" to "3", "4" to "4", "5" to "5"), step.concurrency.toString()) { onChanged(step.copy(concurrency = it.toIntOrNull() ?: 1)) }
                        PSwitchRow("成功后停止流程并锁定本步", "防止重复提交写请求（消耗型默认开启）", step.lockOnSuccess) { onChanged(step.copy(lockOnSuccess = it)) }

                        TextButton(onClick = { showAdv = !showAdv }) { Text(if (showAdv) "收起高级项" else "更多高级项（超时/提取变量/成功条件）", fontSize = 12.sp) }
                        if (showAdv) {
                            PSwitchRow("标记为写操作（演练时拦截）", "脚本演练模式下拦截本请求", step.isWrite) { onChanged(step.copy(isWrite = it)) }
                            NumField("超时时间 (ms)", step.timeoutMs.toString()) { onChanged(step.copy(timeoutMs = it.toLongOrNull() ?: 3000L)) }
                            NumField("本步成功字段路径（可选，覆盖脚本级）", step.successPath) { onChanged(step.copy(successPath = it)) }
                            NumField("本步成功期望值", step.successValue) { onChanged(step.copy(successValue = it)) }
                            PLabel("已提取变量（键 ← 字段路径，点击可删除）")
                            if (step.extractVars.isEmpty()) Text("暂无。可在下方试跑返回字段树中点选添加。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            step.extractVars.forEach { (k, p) ->
                                Surface(color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f), shape = RoundedCornerShape(8.dp), onClick = { onChanged(step.copy(extractVars = step.extractVars - k)); ui.toast("已移除变量 $k") }, modifier = Modifier.padding(bottom = 4.dp)) {
                                    Text("{{$k}} ← $p  ✕", fontSize = 11.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        PButton(if (ui.busy) "试跑中…" else "试跑此步", "tonal", Modifier.fillMaxWidth()) { scope.launchSafe { ui.testStep(step) } }

                        if (testRaw != null) {
                            Spacer(Modifier.height(8.dp))
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), shape = RoundedCornerShape(12.dp)) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("试跑结果（点击放大/查看详情）", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                                        Text("全屏查看", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { ui.openFullJson("试跑返回结果", testRaw) }.padding(4.dp))
                                    }
                                    PrettyJsonBox(raw = testRaw, maxLines = 16)
                                    Spacer(Modifier.height(6.dp))
                                    Text("点下方字段名可：存为提取变量 / 设为成功条件（自动穿透 resultData）：", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    val paths = remember(testRaw) { flattenPaths(testRaw).take(30) }
                                    paths.forEach { path ->
                                        val preview = io.github.rpcpilot.core.ScriptEngine.resolvePath(testRaw, path)?.take(60) ?: ""
                                        Row(modifier = Modifier.fillMaxWidth().clickable { pickField = path to preview }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(path, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                                                Text(preview, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                            }
                                            Text("选择", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    "CONDITION" -> {
                        NumField("左值（变量名 / 字段路径 / response）", step.condLeft) { onChanged(step.copy(condLeft = it)) }
                        PLabel("比较方式")
                        PChoiceRow(listOf("包含" to "contains", "等于" to "eq", "非空" to "exists"), step.condOp) { onChanged(step.copy(condOp = it)) }
                        NumField("右值", step.condRight) { onChanged(step.copy(condRight = it)) }
                        PLabel("成立时")
                        PChoiceRow(listOf("继续" to "CONTINUE", "跳出循环" to "BREAK_LOOP", "停止" to "STOP_RUN"), step.condOnTrue) { onChanged(step.copy(condOnTrue = it)) }
                        PLabel("不成立时")
                        PChoiceRow(listOf("继续" to "CONTINUE", "跳出循环" to "BREAK_LOOP", "停止" to "STOP_RUN"), step.condOnFalse) { onChanged(step.copy(condOnFalse = it)) }
                    }
                    "DELAY" -> NumField("延时毫秒", step.delayMs.toString()) { onChanged(step.copy(delayMs = it.toLongOrNull() ?: 500L)) }
                    "LOOP" -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumField("间隔 (ms)", step.loopIntervalMs.toString(), Modifier.weight(1f)) { onChanged(step.copy(loopIntervalMs = it.toLongOrNull() ?: 120L)) }
                            NumField("最长 (ms)", step.loopMaxMs.toString(), Modifier.weight(1f)) { onChanged(step.copy(loopMaxMs = it.toLongOrNull() ?: 20000L)) }
                        }
                        NumField("最大轮数", step.loopMaxCount.toString()) { onChanged(step.copy(loopMaxCount = it.toIntOrNull() ?: 100)) }
                        if (step.children.isNotEmpty()) {
                            PLabel("子步骤（${step.children.size}）")
                            step.children.forEachIndexed { idx, ch -> Text("${idx + 1}. ${ch.title} - ${ch.method}", fontSize = 11.5.sp, modifier = Modifier.padding(vertical = 2.dp), maxLines = 1) }
                        }
                        Spacer(Modifier.height(8.dp))
                        PButton("添加子 RPC", "outline", Modifier.fillMaxWidth()) { onChanged(step.copy(children = step.children + StepNode(title = "循环内 RPC"))) }
                    }
                }

                Spacer(Modifier.height(10.dp))
                ButtonGrid(4, listOf(
                    GridBtnItem("上移", "outline") { onMoveUp() },
                    GridBtnItem("下移", "outline") { onMoveDown() },
                    GridBtnItem("复制", "outline") { onDuplicate() },
                    GridBtnItem("删除", "outline") { onDelete() },
                ))
            }
        }
    }

    // 字段点选操作弹窗（大按钮竖排，绝不被挤扁）
    pickField?.let { (path, preview) ->
        AlertDialog(
            onDismissRequest = { pickField = null },
            title = { Text("选择字段", fontSize = 16.sp) },
            text = {
                Column {
                    Text(path, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    Text("当前值：$preview", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    Spacer(Modifier.height(14.dp))
                    val previewVarName = path.substringAfterLast('.').filter { it.isLetterOrDigit() || it == '_' }.take(16).ifBlank { "var1" }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PButton("存为提取变量（后续写 {{$previewVarName}} 引用）", "tonal", Modifier.fillMaxWidth()) {
                            val name = previewVarName
                            onChanged(step.copy(extractVars = step.extractVars + (name to path)))
                            ui.toast("已添加提取变量 {{$name}}"); pickField = null
                        }
                        PButton("设为本步骤成功条件", "outline", Modifier.fillMaxWidth()) {
                            onChanged(step.copy(successPath = path, successValue = if (preview == "true" || preview == "false") preview else "")); ui.toast("已设置成功条件：$path"); pickField = null
                        }
                        PButton("复制字段路径", "outline", Modifier.fillMaxWidth()) { copyText(ui.context, path); pickField = null }
                    }
                }
            },
            confirmButton = {},
        )
    }
}

private fun flattenPaths(raw: String): List<String> {
    val out = mutableListOf<String>()
    fun walk(v: Any?, prefix: String, depth: Int) {
        if (depth > 5 || out.size > 150) return
        when (v) {
            is JSONObject -> {
                val it = v.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val p = if (prefix.isEmpty()) k else "$prefix.$k"
                    val child = v.opt(k)
                    if (child is JSONObject || child is JSONArray || (child is String && (child.trim().startsWith("{") || child.trim().startsWith("[")))) walk(child, p, depth + 1)
                    else out.add(p)
                }
            }
            is JSONArray -> for (i in 0 until minOf(v.length(), 6)) walk(v.opt(i), "$prefix[$i]", depth + 1)
            is String -> {
                val t = v.trim()
                if (t.startsWith("{") || t.startsWith("[")) {
                    val inner = runCatching { if (t.startsWith("{")) JSONObject(t) else JSONArray(t) }.getOrNull()
                    if (inner != null) walk(inner, prefix, depth + 1) else out.add(prefix)
                } else out.add(prefix)
            }
            else -> if (prefix.isNotEmpty()) out.add(prefix)
        }
    }
    val parsed = runCatching { val t = raw.trim(); if (t.startsWith("{")) JSONObject(t) else JSONArray(t) }.getOrNull()
    walk(parsed ?: raw, "", 0)
    return out
}

/* ==================== 定时执行策略 ==================== */

@Composable
fun ScheduleEditorScreen(ui: PilotUiState, initial: PilotScript) {
    val scope = rememberCoroutineScope()
    var s by remember(initial.id) { mutableStateOf(initial) }
    var rule by remember(initial.id) { mutableStateOf(initial.schedule) }
    var showAdvanced by remember { mutableStateOf(false) }
    var previewList by remember { mutableStateOf<List<String>>(emptyList()) }
    var presetSelected by remember { mutableStateOf("") }
    val timePrefs = remember { ui.context.getSharedPreferences("rpcpilot_ui", android.content.Context.MODE_PRIVATE) }
    var recentTimes by remember {
        mutableStateOf(
            (timePrefs.getString("recent_times", null)?.split("|")?.filter { it.isNotBlank() }
                ?: listOf("10:00:00.000", "00:00:00.000", "12:00:00.000")).distinct().take(6)
        )
    }
    fun rememberTime(t: String) {
        val tt = t.trim()
        if (tt.isBlank()) return
        val next = (listOf(tt) + recentTimes.filter { it != tt }).distinct().take(6)
        recentTimes = next
        timePrefs.edit().putString("recent_times", next.joinToString("|")).apply()
    }

    fun commit(next: ScheduleRule) {
        rule = next; s = s.copy(schedule = next); ui.editScript = s
    }

    fun applyPreset(interval: Long, window: Long, conc: Int, preheat: Int) {
        presetSelected = "$interval-$conc"
        val st = s.steps
        val newSteps = if (st.isEmpty()) st else st.mapIndexed { i, x -> if (i == 0) x.copy(repeatIntervalMs = interval, repeatMaxMs = window, concurrency = conc) else x }
        s = s.copy(steps = newSteps); ui.editScript = s
        commit(rule.copy(mode = "BURST", preheatSec = preheat))
        ui.toast("已应用预设：间隔 ${interval}ms · 并发 $conc · 窗口 ${window / 1000}s")
    }

    LaunchedEffect(rule) {
        previewList = CronUtil.preview(rule, 3).map { io.github.rpcpilot.model.PilotTime.formatMs(it) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (rule.mode == "BURST") {
                item {
                    Text("一键档位预设（只改重试参数，保留你的接口与定时）", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 2.dp, bottom = 4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val items = listOf(
                            Triple("低速稳妥", "500ms · 并发1\n窗口60s", Triple(500L, 60000L, 1)),
                            Triple("均衡稳定", "120ms · 并发1\n窗口20s", Triple(120L, 20000L, 1)),
                            Triple("高速模式", "60ms · 并发3\n窗口15s", Triple(60L, 15000L, 3)),
                        )
                        items.forEach { (title, spec, v) ->
                            val selected = presetSelected == "${v.first}-${v.third}"
                            Surface(
                                modifier = Modifier.weight(1f).clickable { applyPreset(v.first, v.second, v.third, if (v.third > 1) 8 else 5) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = androidx.compose.foundation.BorderStroke(if (selected) 1.5.dp else 0.5.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
                            ) {
                                Column(modifier = Modifier.padding(vertical = 11.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                    Spacer(Modifier.height(4.dp))
                                    Text(spec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, lineHeight = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                        }
                    }
                }
            }

            item {
                PCard {
                    Text("调度方式", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Spacer(Modifier.height(6.dp))
                    PChoiceRow(listOf("定点触发" to "BURST", "每日" to "DAILY", "周计划" to "WEEKLY", "Cron" to "CRON"), rule.mode) { commit(rule.copy(mode = it)) }

                    PLabel("触发时刻（支持毫秒 .SSS）")
                    OutlinedTextField(value = rule.timeOfDay, onValueChange = { commit(rule.copy(timeOfDay = it)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(10.dp), textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 14.sp))
                    Spacer(Modifier.height(8.dp))
                    // 常用时刻：3 个一排；自动记住最近保存过的时刻（最多 6 个）
                    recentTimes.chunked(3).forEach { rowTimes ->
                        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            rowTimes.forEach { t ->
                                val sel = rule.timeOfDay.trim() == t
                                Surface(
                                    modifier = Modifier.weight(1f).clickable { commit(rule.copy(timeOfDay = t)) },
                                    color = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(
                                        t, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        maxLines = 1, modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
                                    )
                                }
                            }
                            repeat(3 - rowTimes.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }

                    if (rule.mode == "WEEKLY") {
                        PLabel("执行星期")
                        val days = listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            days.forEach { (d, l) ->
                                val on = d in rule.weekDays
                                Surface(
                                    modifier = Modifier.weight(1f).clickable { commit(rule.copy(weekDays = if (on) rule.weekDays.filter { it != d } else (rule.weekDays + d).sorted())) },
                                    color = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(8.dp),
                                ) { Text(l, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp)) }
                            }
                        }
                    }
                    if (rule.mode == "CRON") {
                        NumField("Cron 表达式（6 段：秒 分 时 日 月 周）", rule.cron) { commit(rule.copy(cron = it)) }
                        if (!CronUtil.validate(rule.cron)) Text("Cron 格式不合法（应为 5 或 6 段）", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            item {
                PCard {
                    Text("触发与重试策略", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    if (rule.mode == "BURST") {
                        PSwitchRow("提前预热业务查询", "默认关闭（直达提交直接发提交接口）；本地桥初始化始终自动执行", rule.businessPreheat) { commit(rule.copy(businessPreheat = it)) }
                        if (rule.businessPreheat) {
                            NumField("预热提前秒数", rule.preheatSec.toString()) { commit(rule.copy(preheatSec = it.toIntOrNull() ?: 5)) }
                        }
                    }
                    val st = s.steps.firstOrNull()
                    if (st != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            NumField("触发偏移(ms, 负=提前)", rule.offsetMs.toString(), Modifier.weight(1f)) { commit(rule.copy(offsetMs = it.toLongOrNull() ?: 0L)) }
                            NumField("重试间隔(ms)", st.repeatIntervalMs.toString(), Modifier.weight(1f)) { v -> updateFirstStep(s.steps, st.copy(repeatIntervalMs = v.toLongOrNull() ?: 120L)) { ns -> s = s.copy(steps = ns); ui.editScript = s } }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            NumField("持续窗口(ms, 0=单次)", st.repeatMaxMs.toString(), Modifier.weight(1f)) { v -> updateFirstStep(s.steps, st.copy(repeatMaxMs = v.toLongOrNull() ?: 0L)) { ns -> s = s.copy(steps = ns); ui.editScript = s } }
                            NumField("超时(ms)", st.timeoutMs.toString(), Modifier.weight(1f)) { v -> updateFirstStep(s.steps, st.copy(timeoutMs = v.toLongOrNull() ?: 3000L)) { ns -> s = s.copy(steps = ns); ui.editScript = s } }
                        }
                        PLabel("并发包数（1~5）")
                        PChoiceRow(listOf("1" to "1", "2" to "2", "3" to "3", "4" to "4", "5" to "5"), st.concurrency.toString()) { v -> updateFirstStep(s.steps, st.copy(concurrency = v.toIntOrNull() ?: 1)) { ns -> s = s.copy(steps = ns); ui.editScript = s } }
                    }
                }
            }

            item {
                PCard(onClick = { showAdvanced = !showAdvanced }) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("高级熔断与停止规则", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text(if (showAdvanced) "收起" else "展开", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    if (showAdvanced) {
                        PLabel("成功文本匹配")
                        OutlinedTextField(value = s.successText, onValueChange = { s = s.copy(successText = it); ui.editScript = s }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                        NumField("成功字段路径（优先级高于文本）", s.successPath) { s = s.copy(successPath = it); ui.editScript = s }
                        NumField("成功字段期望值（空=非空即成功）", s.successValue) { s = s.copy(successValue = it); ui.editScript = s }
                        NumField("终止关键词（逗号分隔）", s.stopKeywords) { s = s.copy(stopKeywords = it); ui.editScript = s }
                        Text("保护机制：写操作成功最多执行 1 次；先判成功再判终止，防止成功返回中的规则文本误触发停止。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp), lineHeight = 16.sp)
                    }
                }
            }

            item {
                PCard(modifier = Modifier.fillMaxWidth()) {
                    Text("未来 3 次触发预览", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    previewList.forEachIndexed { i, t -> Text("${i + 1}. $t", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 2.dp)) }
                }
            }
        }

        // 底部固定操作栏（输入法弹出时自动上移，不被遮挡）
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shadowElevation = 4.dp) {
            Box(modifier = Modifier.fillMaxWidth().imePadding().padding(horizontal = 14.dp, vertical = 10.dp)) {
                ButtonGrid(2, listOf(
                    GridBtnItem("预约唤醒演练", "outline") {
                        scope.launchSafe {
                            val r = withContext(Dispatchers.IO) { HookClient.post(ui.port, "/testWake", JSONObject().put("scriptId", s.id).toString(), 3000) }
                            ui.toast(if (r != null) "已预约 1 分钟后唤醒演练，请锁屏等待通知" else "预约失败：模块未连接")
                        }
                    },
                    GridBtnItem("保存并应用", "filled") {
                        rememberTime(rule.timeOfDay)
                        val list = ui.scripts.filter { it.id != s.id } + s.copy(schedule = rule)
                        scope.launchSafe { ui.saveScripts(list); ui.page = "edit" }
                    },
                ))
            }
        }
    }

    if (ui.showScheduleHelp) {
        ScheduleHelpDialog(onDismiss = { ui.showScheduleHelp = false })
    }
}

/** 定时执行策略 · 使用说明弹窗（分层配色，逐项解释参数与按钮作用） */
@Composable
fun ScheduleHelpDialog(onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val dark = cs.background.luminance() < 0.4f
    val cGreen = if (dark) Color(0xFF7FD4A2) else Color(0xFF0B7A52)
    val cBlue = if (dark) Color(0xFF8FC1FF) else Color(0xFF1B5FBF)
    val cOrange = if (dark) Color(0xFFF0B86E) else Color(0xFFB45309)
    val cPurple = if (dark) Color(0xFFC9A6FF) else Color(0xFF6D28D9)
    val cTeal = if (dark) Color(0xFF6FD6C8) else Color(0xFF00796B)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(max = 690.dp),
            shape = RoundedCornerShape(22.dp),
            color = cs.surfaceContainerLowest,
            shadowElevation = 8.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 弹窗头部（主色带）
                Row(
                    modifier = Modifier.fillMaxWidth().background(cs.primaryContainer).padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("定时执行策略 · 使用说明", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = cs.onPrimaryContainer)
                        Text("逐项解释每个按钮和参数的作用", fontSize = 11.sp, color = cs.onPrimaryContainer.copy(alpha = 0.8f), modifier = Modifier.padding(top = 2.dp))
                    }
                    Surface(color = cs.onPrimaryContainer.copy(alpha = 0.12f), shape = RoundedCornerShape(999.dp), onClick = onDismiss) {
                        Text("关闭", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = cs.onPrimaryContainer, modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HelpSection(cOrange, "一、一键档位预设", "只改第一步的重试参数（间隔 / 并发 / 窗口），不改接口、不改时间") {
                        HelpItem(cOrange, "低速稳妥", "间隔 500ms · 并发 1 · 窗口 60s。节奏慢、请求少，网络一般或对风控敏感时用。")
                        HelpItem(cOrange, "均衡稳定", "间隔 120ms · 并发 1 · 窗口 20s。默认推荐的平衡档。")
                        HelpItem(cOrange, "高速模式", "间隔 60ms · 并发 3 · 窗口 15s。短时间大量请求，压力最大，慎用。")
                    }

                    HelpSection(cGreen, "二、调度方式与触发时刻", "决定什么时间开始抢") {
                        HelpItem(cGreen, "定点触发", "到设定时刻触发一次；是否继续重试由下方「持续窗口」决定。")
                        HelpItem(cGreen, "每日", "每天同一时刻触发一次。")
                        HelpItem(cGreen, "周计划", "选择星期（一至日）后，每周这些天的同一时刻触发。")
                        HelpItem(cGreen, "Cron", "6 段表达式：秒 分 时 日 月 周，适合复杂周期；填错会有红色提示。")
                        HelpItem(cGreen, "触发时刻", "格式 时:分:秒.毫秒，例如 10:00:00.000。下方常用时刻一排 3 个，点击即填入；每次保存自动记住最近 6 个。")
                    }

                    HelpSection(cBlue, "三、触发与重试参数", "决定发得多快、发多少次") {
                        HelpItem(cBlue, "提前预热业务查询", "默认关闭。直达提交直接发提交接口即可，本地 RPC 桥会自动初始化；只有需要先查活动/库存的脚本才打开。")
                        HelpItem(cBlue, "预热提前秒数", "开启预热后，提前多少秒发起预热查询。")
                        HelpItem(cBlue, "触发偏移 (ms)", "0 = 准点；负数为提前（-200 表示提前 200ms）；正数为延后。")
                        HelpItem(cBlue, "重试间隔 (ms)", "两次提交之间的等待毫秒数。建议 60~500ms；太小容易被判定请求过于频繁。")
                        HelpItem(cBlue, "持续窗口 (ms)", "默认 0 = 只发一次、不重试。大于 0 表示整点后在该窗口内反复重试，直到成功或超时停止。")
                        HelpItem(cBlue, "超时 (ms)", "单次请求最多等多久响应；超时后进入下一次重试。")
                        HelpItem(cBlue, "并发包数 (1~5)", "同时发出的请求个数。任一成功会取消其余并停止；默认 1 最稳。")
                    }

                    HelpSection(cPurple, "四、高级熔断与停止规则", "决定什么算成功、什么情况立刻停") {
                        HelpItem(cPurple, "成功文本匹配", "返回文本中出现该内容即算成功；仅在未填写成功字段路径时生效。")
                        HelpItem(cPurple, "成功字段路径", "如 promotion.vouchers[0].actionUrl，优先级高于文本匹配，自动穿透 resultData 字符串。")
                        HelpItem(cPurple, "成功字段期望值", "留空表示字段存在且非空就算成功；填写后需与字段值完全一致。")
                        HelpItem(cPurple, "终止关键词", "逗号分隔，如 已达,限兑,活动已结束；命中说明无机会，立即停止。")
                        HelpItem(cPurple, "保护机制", "写操作成功后最多执行 1 次并锁定；先判成功再判终止，避免成功返回里带停止词被误停。")
                    }

                    HelpSection(cTeal, "五、底部两个按钮", "预约测试与保存") {
                        HelpItem(cTeal, "预约唤醒演练", "1 分钟后触发一次系统闹钟，发通知显示实际偏差毫秒数，可锁屏验证无人值守唤醒精度。")
                        HelpItem(cTeal, "保存并应用", "写入脚本并把定时策略同步给目标应用内定时器，然后返回编辑页。")
                    }

                    Text("提示：以上所有修改都需要点「保存并应用」才会生效。", fontSize = 11.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(start = 2.dp, bottom = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun HelpSection(accent: Color, title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(color = accent.copy(alpha = 0.08f), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(modifier = Modifier.width(4.dp).fillMaxHeight().background(accent))
            Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(title, color = accent, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(subtitle, color = cs.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
                content()
            }
        }
    }
}

@Composable
private fun HelpItem(accent: Color, name: String, desc: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(name, color = accent, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
        Text(desc, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp, lineHeight = 17.5.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

private inline fun updateFirstStep(list: List<StepNode>, updated: StepNode, cb: (List<StepNode>) -> Unit) {
    cb(list.mapIndexed { i, x -> if (i == 0) updated else x })
}
