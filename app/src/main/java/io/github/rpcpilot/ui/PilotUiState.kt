package io.github.rpcpilot.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.Process
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.rpcpilot.app.HookClient
import io.github.rpcpilot.app.PilotKeepAlive
import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.StepNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class PilotUiState(val context: Context) {
    // 自动绑定当前安装用户空间的回环端口，不在界面展示任何空间切换选项
    private val currentAndroidUser = (Process.myUid() / 100000)
    val port: Int get() = 18900 + currentAndroidUser

    var tab by mutableStateOf(0) // 0 概览, 1 脚本, 2 抓包, 3 日志, 4 设置
    var page by mutableStateOf<String?>(null) // edit, schedule, capDetail, runDetail, rpcDebug, fullJson
    var dark by mutableStateOf(context.getSharedPreferences("rpcpilot_ui", Context.MODE_PRIVATE).getBoolean("dark", false))
    var online by mutableStateOf(false)
    var status by mutableStateOf<JSONObject?>(null)
    var scripts by mutableStateOf<List<PilotScript>>(emptyList())
    var editScript by mutableStateOf<PilotScript?>(null)

    var runs by mutableStateOf<List<JSONObject>>(emptyList())
    var runDetail by mutableStateOf<JSONObject?>(null)
    val runCache = mutableStateMapOf<String, JSONObject>()
    private val prefs = context.getSharedPreferences("rpcpilot_ui", Context.MODE_PRIVATE)

    var captureItems by mutableStateOf<List<JSONObject>>(emptyList())
    var windowItems by mutableStateOf<List<JSONObject>>(emptyList())
    var selectedCap by mutableStateOf<JSONObject?>(null)
    var captureConfig by mutableStateOf<JSONObject?>(null)
    var windowCapturingUntil by mutableStateOf(0L)

    // 日志模块
    var logTab by mutableStateOf("runtime") // runtime / script
    var runtimeLogs by mutableStateOf<List<JSONObject>>(emptyList())
    var scriptLogs by mutableStateOf<List<JSONObject>>(emptyList())

    var busy by mutableStateOf(false)
    var rootText by mutableStateOf("未检测")
    var expandedStepId by mutableStateOf<String?>(null)
    val stepTestResults = mutableStateMapOf<String, JSONObject>()
    var fullJsonContent by mutableStateOf("")
    var fullJsonTitle by mutableStateOf("详情查看")
    var prevPageBeforeFull: String? by mutableStateOf(null)
    var prevPageBeforeRun: String? by mutableStateOf(null)
    var showScheduleHelp by mutableStateOf(false)

    private var statusFailStreak = 0

    fun toast(msg: String) { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }

    fun applyDark(v: Boolean) {
        dark = v
        prefs.edit().putBoolean("dark", v).apply()
    }

    fun openFullJson(title: String, raw: String) {
        prevPageBeforeFull = page
        fullJsonTitle = title
        fullJsonContent = raw
        page = "fullJson"
    }

    private fun saveRunCache() {
        runCatching {
            val obj = JSONObject()
            runCache.entries.sortedByDescending { it.value.optLong("startMs") }.take(30).forEach { (k, v) ->
                obj.put(k, v)
            }
            prefs.edit().putString("run_cache_json", obj.toString()).apply()
        }
    }

    private fun loadRunCache() {
        runCatching {
            val s = prefs.getString("run_cache_json", null) ?: return
            val obj = JSONObject(s)
            obj.keys().forEach { k -> runCatching { runCache[k] = obj.getJSONObject(k) } }
        }
    }

    init {
        AppLog.init(context)
        loadRunCache()
        AppLog.add("APP", "RPC 脚本助手界面启动")
    }

    /** 合并服务端执行列表与本地缓存（离线也能查看历史执行记录），按开始时间倒序 */
    fun allRuns(): List<JSONObject> {
        val merged = LinkedHashMap<String, JSONObject>()
        runCache.forEach { (k, v) -> merged[k] = v }
        runs.forEach { r ->
            val id = r.optString("runId")
            if (id.isNotBlank()) merged[id] = r
        }
        return merged.values.sortedByDescending { it.optLong("startMs") }
    }

    suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        val s = HookClient.get(port, "/status", 2000)
        if (s != null) {
            statusFailStreak = 0
            runCatching {
                val obj = JSONObject(s)
                val wasOnline = online
                val oldPid = status?.optInt("pid")
                status = obj
                online = true
                captureConfig = obj.optJSONObject("captureConfig")
                if (!wasOnline) AppLog.add("CONN", "已连接目标应用（PID=${obj.optInt("pid")}，端口=$port）")
                else if (oldPid != null && oldPid != obj.optInt("pid")) AppLog.add("CONN", "目标应用进程已重启（PID $oldPid → ${obj.optInt("pid")}）")
            }
        } else {
            statusFailStreak++
            if (statusFailStreak >= 3) {
                if (online) AppLog.add("CONN", "连接断开：目标应用可能被系统冻结或未启动", "WARN")
                online = false
                status = null
            }
        }
        val r = HookClient.get(port, "/runs", 1500)
        if (r != null) {
            runCatching {
                val arr = JSONObject(r).optJSONArray("runs") ?: JSONArray()
                val list = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
                runs = list
            }
        }
        Unit
    }

    /** 默认脚本“持续窗口”旧默认值 20000ms 迁移为 0（单次） */
    private fun normalizeDefault(s: PilotScript): PilotScript {
        val isLegacy = s.name == "迪士尼券·直接兑换"
        if (s.name != "示例直达提交" && !isLegacy) return s
        var out = s
        if (isLegacy) {
            out = out.copy(
                name = "示例直达提交",
                steps = out.steps.map { st -> if (st.title.contains("迪士尼")) st.copy(title = "示例直达提交（无前置校验）") else st },
            )
        }
        val st = out.steps.firstOrNull() ?: return out
        return if (st.repeatMaxMs == 20000L && st.repeatIntervalMs == 120L && st.concurrency == 1)
            out.copy(steps = out.steps.mapIndexed { i, x -> if (i == 0) x.copy(repeatMaxMs = 0L) else x }) else out
    }

    suspend fun refreshScripts() = withContext(Dispatchers.IO) {
        val s = HookClient.get(port, "/scripts", 1800)
        if (s != null) {
            runCatching {
                val arr = JSONObject(s).optJSONArray("scripts") ?: JSONArray()
                val list = mutableListOf<PilotScript>()
                for (i in 0 until arr.length()) list.add(normalizeDefault(PilotScript.fromJson(arr.getJSONObject(i))))
                scripts = list
                PilotKeepAlive.cacheScripts(context, 0, list)
            }
        } else if (scripts.isEmpty()) {
            scripts = PilotKeepAlive.cachedScripts(context, 0).map { normalizeDefault(it) }
        }
        Unit
    }

    suspend fun refreshLogs() {
        // 0) 先秒显本地仓库（应用侧日志永久保留，不必等 Hook 响应）
        runtimeLogs = AppLog.byKind("runtime")
        scriptLogs = AppLog.byKind("script")
        withContext(Dispatchers.IO) {
            // 1) 再拉取 Hook 侧（运行日志 + 脚本执行日志），并入应用本地仓库（去重持久化，和目标应用账号解绑）
            val r = HookClient.get(port, "/logs?kind=runtime", 1500)
            if (r != null) {
                runCatching {
                    val arr = JSONObject(r).optJSONArray("items") ?: JSONArray()
                    val l = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) l.add(arr.getJSONObject(i))
                    AppLog.importFromHook("runtime", l)
                }
            }
            val s = HookClient.get(port, "/logs?kind=script", 1500)
            if (s != null) {
                runCatching {
                    val arr = JSONObject(s).optJSONArray("items") ?: JSONArray()
                    val l = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) l.add(arr.getJSONObject(i))
                    AppLog.importFromHook("script", l)
                }
            }
            // 2) 统一从本地仓库读取（应用日志 + Hook 日志 + 历史日志，全部保留直到手动清空）
            runtimeLogs = AppLog.byKind("runtime")
            scriptLogs = AppLog.byKind("script")
        }
    }

    suspend fun clearLogs(kind: String) {
        withContext(Dispatchers.IO) {
            AppLog.clearKind(kind)
            runCatching { HookClient.post(port, "/logsClear", JSONObject().put("kind", kind).toString(), 3000) }
        }
        if (kind == "script") scriptLogs = emptyList() else runtimeLogs = emptyList()
        toast("日志已清空")
    }

    /** 立即同步打开详情（先开本地缓存，再后台补拉最新详情），保证点击一定响应 */
    fun openRunDetail(runId: String) {
        prevPageBeforeRun = page
        val cached = runCache[runId]
        if (cached != null) {
            runDetail = cached
            page = "runDetail"
        } else {
            // 用概览摘要先构造一份可展示的详情
            val sum = runs.firstOrNull { it.optString("runId") == runId }
            runDetail = (sum ?: JSONObject().put("runId", runId).put("scriptName", "执行报告").put("outcome", "BUSINESS"))
                .let { it as JSONObject }.apply {
                    if (!has("items")) put("items", JSONArray())
                }
            page = "runDetail"
        }
    }

    suspend fun fetchRunDetail(runId: String) = withContext(Dispatchers.IO) {
        val r = HookClient.get(port, "/runDetail?runId=$runId", 4000)
        if (r != null) {
            runCatching {
                val obj = JSONObject(r)
                runCache[runId] = obj
                saveRunCache()
                if (runDetail?.optString("runId") == runId || page != "runDetail") {
                    runDetail = obj
                    page = "runDetail"
                }
            }
        }
        Unit
    }

    suspend fun saveScripts(list: List<PilotScript>, quiet: Boolean = false): Boolean {
        scripts = list
        PilotKeepAlive.cacheScripts(context, 0, list)
        PilotKeepAlive.scheduleNextPreWake(context, 0)
        val ok = withContext(Dispatchers.IO) {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            HookClient.post(port, "/syncScripts", JSONObject().put("scripts", arr).toString(), 3500) != null
        }
        if (!quiet) toast(if (ok) "已保存并同步定时器" else "已保存到本地缓存（目标应用在线后自动同步）")
        if (!quiet) AppLog.add("SCRIPT", if (ok) "已保存脚本列表（${list.size} 个）并同步定时器" else "已保存脚本列表（${list.size} 个）到本地缓存，目标应用离线待同步", if (ok) "INFO" else "WARN")
        return ok
    }

    suspend fun runScript(script: PilotScript, dryRun: Boolean) {
        val runId = withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("script", script.toJson()); put("dryRun", dryRun)
                put("triggerBy", if (dryRun) "ui_dryrun" else "ui_manual")
            }
            HookClient.post(port, "/runScript", body.toString(), 4000)?.let { JSONObject(it).optString("runId") }
        }
        if (runId.isNullOrBlank()) {
            toast("启动失败：目标应用模块未连接")
            AppLog.add("RUN", "启动${if (dryRun) "演练" else "运行"}脚本「${script.name}」失败：目标应用模块未连接", "WARN")
        } else {
            toast(if (dryRun) "已开始演练（写请求被拦截）" else "已开始执行")
            AppLog.add("RUN", "开始${if (dryRun) "演练" else "运行"}脚本「${script.name}」（runId=$runId）")
            refreshStatus()
            kotlinx.coroutines.delay(500L)
            fetchRunDetail(runId)
            if (!dryRun || true) { runDetail = runCache[runId] ?: runDetail }
        }
    }

    suspend fun testStep(step: StepNode): String? {
        busy = true
        val res = withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("step", step.toJson())
                put("successText", editScript?.successText ?: "\"success\":true")
            }
            HookClient.post(port, "/testStep", body.toString(), 16000)
        }
        busy = false
        if (res == null) {
            toast("试跑失败：目标应用模块未连接")
            AppLog.add("RUN", "单步试跑「${step.title}」失败：目标应用模块未连接", "WARN")
            return null
        }
        val obj = runCatching { JSONObject(res) }.getOrNull() ?: return res
        stepTestResults[step.id] = obj
        AppLog.add("RUN", "单步试跑「${step.title}」完成", detail = obj.optString("response").take(1500))
        return obj.optString("response")
    }

    suspend fun refreshCaptures() = withContext(Dispatchers.IO) {
        val s = HookClient.get(port, "/capture?sinceId=0", 1500)
        if (s != null) {
            runCatching {
                val obj = JSONObject(s)
                val arr = obj.optJSONArray("items") ?: JSONArray()
                val list = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
                captureItems = list
                val wa = obj.optJSONArray("windowItems") ?: JSONArray()
                val wlist = mutableListOf<JSONObject>()
                for (i in 0 until wa.length()) wlist.add(wa.getJSONObject(i))
                windowItems = wlist
                obj.optJSONObject("config")?.let { captureConfig = it }
            }
        }
        Unit
    }

    suspend fun updateCaptureConfig(enabled: Boolean? = null, noise: Boolean? = null) {
        withContext(Dispatchers.IO) {
            val body = JSONObject()
            enabled?.let { body.put("captureEnabled", it) }
            noise?.let { body.put("noiseFilter", it) }
            body.put("types", JSONArray(listOf("ariver")))
            HookClient.post(port, "/captureConfig", body.toString(), 2000)
        }
        refreshCaptures()
    }

    // 一键复制脚本 JSON
    fun copyScriptJson(script: PilotScript) {
        copyText(context, script.toJson().toString(2))
        toast("脚本 JSON 已复制到剪贴板")
    }

    // 一键粘贴导入：兼容 PilotScript JSON、单步 JSON，以及用户给的 { methodName, requestData:[...] } 格式
    suspend fun pasteScriptFromClipboard(): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) { toast("剪贴板为空"); return false }
        val script = parseScriptFromText(raw)
        if (script == null) { toast("剪贴板内容不是有效的脚本 JSON"); return false }
        val newId = if (scripts.any { it.id == script.id }) java.util.UUID.randomUUID().toString() else script.id
        val finalS = script.copy(id = newId)
        editScript = finalS
        saveScripts(scripts + finalS, quiet = true)
        AppLog.add("SCRIPT", "从剪贴板粘贴导入脚本「${finalS.name}」")
        toast("已粘贴导入脚本「${finalS.name}」")
        page = "edit"
        return true
    }

    private fun parseScriptFromText(raw: String): PilotScript? {
        val cleaned = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw
        } else raw
        return runCatching {
            if (cleaned.startsWith("[")) {
                val arr = JSONArray(cleaned)
                return arr.optJSONObject(0)?.let { PilotScript.fromJson(it) }
            }
            val obj = JSONObject(cleaned)
            when {
                obj.has("steps") -> {
                    // 清理步骤参数内残留的外壳字段
                    val s = PilotScript.fromJson(obj)
                    s.copy(steps = s.steps.map { if (it.type == "RPC") it.copy(dataJson = StepNode.cleanCapturePayload(it.dataJson)) else it })
                }
                obj.has("methodName") || obj.has("method") -> {
                    val method = obj.optString("methodName").ifBlank { obj.optString("method") }
                    val name = obj.optString("Name").ifBlank { obj.optString("name").ifBlank { obj.optString("title") } }
                        .ifBlank { "直达提交 · ${method.takeLast(18)}" }
                    // requestData 可能是数组 [{...}]、对象 {...} 或 JSON 字符串
                    val rdRaw = obj.opt("requestData")
                    val businessJson = when (rdRaw) {
                        is JSONArray -> if (rdRaw.length() > 0) rdRaw.optJSONObject(0)?.toString() ?: rdRaw.optString(0, "{}") else "{}"
                        is JSONObject -> rdRaw.toString()
                        is String -> rdRaw
                        else -> "{}"
                    }
                    PilotScript.directSubmitTemplate(method, businessJson).copy(name = name)
                }
                obj.has("method") || obj.has("dataJson") -> PilotScript.fromJson(obj)
                else -> null
            }
        }.getOrNull()
    }
}

/**
 * 美化格式化：输出带缩进的多行 JSON，并自动展开字符串里转义嵌套的 JSON（如 resultData）。
 * 关键修复：org.json 的 toString() 默认是紧凑单行，必须用 toString(2) 才是真正美化。
 */
fun deepPrettyJson(raw: String?): String {
    if (raw.isNullOrBlank()) return "(空)"
    fun parseAny(t: String): Any? {
        val s = t.trim()
        if (s.isEmpty()) return null
        return runCatching {
            when {
                s.startsWith("{") -> JSONObject(s)
                s.startsWith("[") -> JSONArray(s)
                else -> null
            }
        }.getOrNull()
    }
    fun expand(v: Any?, depth: Int): Any? {
        if (depth > 6) return v
        when (v) {
            is JSONObject -> {
                val out = JSONObject()
                val keys = v.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out.put(k, expand(v.opt(k), depth + 1))
                }
                return out
            }
            is JSONArray -> {
                val out = JSONArray()
                for (i in 0 until v.length()) out.put(expand(v.opt(i), depth + 1))
                return out
            }
            is String -> {
                val t = v.trim()
                if ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))) {
                    val inner = parseAny(t)
                    if (inner != null) return expand(inner, depth + 1)
                }
                return v
            }
        }
        return v
    }
    fun stringify(v: Any?): String = when (v) {
        is JSONObject -> v.toString(2)
        is JSONArray -> v.toString(2)
        else -> raw
    }
    // 1) 整段就是 JSON
    parseAny(raw)?.let { parsed -> return stringify(expand(parsed, 0)) }
    // 2) 前后带文字/时间戳等噪声：截取第一个 { 或 [ 到最后一个闭合括号再尝试
    val firstObj = raw.indexOf('{')
    val firstArr = raw.indexOf('[')
    val start = listOf(firstObj, firstArr).filter { it >= 0 }.minOrNull()
    if (start != null) {
        val end = raw.lastIndexOf(if (raw[start] == '{') '}' else ']')
        if (end > start) {
            parseAny(raw.substring(start, end + 1))?.let { parsed -> return stringify(expand(parsed, 0)) }
        }
    }
    return raw
}

/** 紧凑单行：能解析为 JSON 时压成一行；不能解析返回 null */
fun tryCompactJson(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    return formatJsonCompact(raw) ?: run {
        val s = raw.trim()
        if (!s.startsWith("{") && !s.startsWith("[")) return@run null
        formatJsonCompact(deepPrettyJson(s))
    }
}
