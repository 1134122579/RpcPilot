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
    var showClearRunsConfirm by mutableStateOf(false)
    var pendingDeleteRunId by mutableStateOf<String?>(null)
    var pendingDeleteRunName by mutableStateOf("")
    private val deletedRunIds: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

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

    private fun runCacheFile(): java.io.File = java.io.File(context.filesDir, "run_cache_full.json")

    @Volatile private var cacheSaveQueued = false

    fun saveRunCache() {
        // 后台线程落盘到文件，避免 SharedPreferences 存大 JSON 卡主线程
        Thread {
            try {
                Thread.sleep(250)
                synchronized(runCache) {
                    runCatching {
                        val obj = JSONObject()
                        runCache.entries.sortedByDescending { it.value.optLong("startMs") }.take(100).forEach { (k, v) ->
                            obj.put(k, v)
                        }
                        val f = runCacheFile()
                        val tmp = java.io.File(f.parentFile, "run_cache_full_" + System.nanoTime() + ".tmp")
                        tmp.writeText(obj.toString(), Charsets.UTF_8)
                        tmp.renameTo(f)
                    }
                }
            } catch (_: Throwable) { }
        }.start()
    }

    private fun loadRunCache() {
        runCatching {
            val f = runCacheFile()
            val src = if (f.exists()) f.readText(Charsets.UTF_8) else prefs.getString("run_cache_json", null)
            if (src != null) {
                val obj = JSONObject(src)
                obj.keys().forEach { k -> runCatching { runCache[k] = obj.getJSONObject(k) } }
            }
        }
    }

    private fun loadDeletedRunIds() {
        runCatching {
            val s = prefs.getString("deleted_run_ids", null) ?: return
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) deletedRunIds.add(arr.optString(i))
        }
    }

    private fun saveDeletedRunIds() {
        runCatching { prefs.edit().putString("deleted_run_ids", JSONArray(deletedRunIds.toList()).toString()).apply() }
    }

    /** 删除单条执行记录：本地缓存 + 界面列表立即移除，并同步通知注入进程删除其历史记录 */
    suspend fun deleteRun(runId: String) {
        if (runId.isBlank()) return
        deletedRunIds.add(runId)
        saveDeletedRunIds()
        runCache.remove(runId)
        runs = runs.filter { it.optString("runId") != runId }
        if (runDetail?.optString("runId") == runId) runDetail = null
        saveRunCache()
        withContext(Dispatchers.IO) {
            runCatching { HookClient.post(port, "/runDelete", JSONObject().put("runId", runId).toString(), 2500) }
        }
        AppLog.add("RUN", "已删除单条执行记录（runId=$runId）")
        toast("已删除该条执行记录")
    }

    suspend fun clearAllRuns() {
        // 记录墓碑：离线时若注入进程未连通，重连后自动同步删除，避免已删记录“复活”
        runCache.keys.forEach { deletedRunIds.add(it) }
        runs.forEach { r -> r.optString("runId").takeIf { it.isNotBlank() }?.let { deletedRunIds.add(it) } }
        saveDeletedRunIds()
        withContext(Dispatchers.IO) {
            runCatching { HookClient.post(port, "/runsClear", "{}", 2500) }
        }
        runCache.clear()
        runs = emptyList()
        runDetail = null
        runCatching {
            runCacheFile().delete()
            prefs.edit().remove("run_cache_json").apply()
        }
        AppLog.add("RUN", "用户清空了全部最近执行记录")
        toast("已清空全部执行记录")
    }

    init {
        AppLog.init(context)
        loadDeletedRunIds()
        loadRunCache()
        AppLog.add("APP", "RPC 脚本助手界面启动")
    }

    /** 合并服务端执行列表与本地缓存（离线也能查看历史执行记录），按开始时间倒序 */
    fun allRuns(): List<JSONObject> {
        val merged = LinkedHashMap<String, JSONObject>()
        runCache.forEach { (k, v) -> if (k !in deletedRunIds) merged[k] = v }
        runs.forEach { r ->
            val id = r.optString("runId")
            if (id.isNotBlank() && id !in deletedRunIds) merged[id] = r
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
                val stale = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("runId")
                    if (id in deletedRunIds) { stale.add(id); continue }
                    list.add(o)
                }
                runs = list
                // 之前离线时删除过的记录：重连后同步从注入进程历史里删掉
                for (id in stale) {
                    val ok = runCatching { HookClient.post(port, "/runDelete", JSONObject().put("runId", id).toString(), 1500) != null }.getOrDefault(false)
                    if (ok) { deletedRunIds.remove(id); saveDeletedRunIds() }
                }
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
                if (!obj.has("error")) {
                    val fetchedItems = obj.optJSONArray("items")
                    val cached = runCache[runId]
                    val cachedItems = cached?.optJSONArray("items")
                    // 保护：若拉取到的为空明细，而本地缓存已有明细，则保留本地明细不被清空覆盖
                    val finalObj = if ((fetchedItems == null || fetchedItems.length() == 0) && cachedItems != null && cachedItems.length() > 0) {
                        JSONObject(obj.toString()).put("items", cachedItems)
                    } else obj
                    runCache[runId] = finalObj
                    saveRunCache()
                    if (page == "runDetail" && runDetail?.optString("runId") == runId) {
                        runDetail = finalObj
                    }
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
    fun stringify(v: Any?): String = renderJson(v, 0, true)
    parseAny(raw)?.let { parsed -> return renderJson(expand(parsed, 0), 0, true) }
    val firstObj = raw.indexOf('{')
    val firstArr = raw.indexOf('[')
    val startIdx = listOf(firstObj, firstArr).filter { it >= 0 }.minOrNull()
    if (startIdx != null) {
        val endIdx = raw.lastIndexOf(if (raw[startIdx] == '{') '}' else ']')
        if (endIdx > startIdx) {
            parseAny(raw.substring(startIdx, endIdx + 1))?.let { parsed -> return renderJson(expand(parsed, 0), 0, true) }
        }
    }
    return raw
}

/** 自研 JSON 渲染器（不依赖 org.json 的 toString(2)，对任意数字/嵌套字符串 100% 输出正确缩进） */
fun renderJson(v: Any?, level: Int, pretty: Boolean): String {
    val pad = if (pretty) "  ".repeat(level) else ""
    val childPad = if (pretty) "  ".repeat(level + 1) else ""
    val nl = if (pretty) "\n" else ""
    val sep = if (pretty) ": " else ":"
    return when (v) {
        is JSONObject -> {
            val keys = mutableListOf<String>()
            val it = v.keys()
            while (it.hasNext()) keys.add(it.next())
            if (keys.isEmpty()) return "{}"
            val rows = keys.joinToString(",$nl") { k -> "$childPad${quoteJsonString(k)}$sep${renderJson(v.opt(k), level + 1, pretty)}" }
            "{$nl$rows$nl$pad}"
        }
        is JSONArray -> {
            if (v.length() == 0) return "[]"
            val rows = (0 until v.length()).joinToString(",$nl") { i -> "$childPad${renderJson(v.opt(i), level + 1, pretty)}" }
            "[$nl$rows$nl$pad]"
        }
        is String -> quoteJsonString(v)
        null, JSONObject.NULL -> "null"
        is Boolean, is Int, is Long, is Short, is Byte -> v.toString()
        is Double -> if (v.isFinite()) v.toString() else quoteJsonString(v.toString())
        is Float -> if (v.isFinite()) v.toString() else quoteJsonString(v.toString())
        is Number -> v.toString()
        else -> quoteJsonString(v.toString())
    }
}

private fun quoteJsonString(s: String): String {
    val sb = StringBuilder(s.length + 2)
    sb.append('"')
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u" + c.code.toString(16).padStart(4, '0')) else sb.append(c)
        }
    }
    sb.append('"')
    return sb.toString()
}

/** 紧凑单行：能解析为 JSON 时压成一行；不能解析返回 null */
fun tryCompactJson(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val t = raw.trim()
    val parsed = runCatching {
        when {
            t.startsWith("{") -> JSONObject(t)
            t.startsWith("[") -> JSONArray(t)
            else -> null
        }
    }.getOrNull()
    return parsed?.let { renderJson(it, 0, false) }
}

/** 找到字符串中第一段平衡的 JSON 对象或数组区间 [start, end) */
private fun findBalancedJson(s: String): Pair<Int, Int>? {
    val start = s.indexOfFirst { it == '{' || it == '[' }
    if (start < 0) return null
    var depth = 0
    var inStr = false
    var esc = false
    for (i in start until s.length) {
        val c = s[i]
        if (esc) { esc = false; continue }
        if (inStr && c == '\\') { esc = true; continue }
        if (c == '"') { inStr = !inStr; continue }
        if (inStr) continue
        if (c == '{' || c == '[') depth++
        else if (c == '}' || c == ']') {
            depth--
            if (depth == 0) return start to (i + 1)
        }
    }
    return null
}

/**
 * 一键格式化 / 紧凑整段日志文本：
 * 只替换文本中的 JSON 对象 {} 与真正的数组，跳过 [INFO]、[时间] 等日志标签。
 */
fun formatLogTextContent(raw: String, pretty: Boolean = true): String {
    if (raw.isBlank()) return ""
    val sb = StringBuilder(raw.length + 512)
    var i = 0
    val n = raw.length
    while (i < n) {
        val c = raw[i]
        if (c == '{') {
            val span = findBalancedJson(raw.substring(i))
            if (span != null && span.first == 0) {
                val e = i + span.second
                val jsonPart = raw.substring(i, e)
                val obj = runCatching { if (jsonPart.trim().startsWith("{")) JSONObject(jsonPart) else null }.getOrNull()
                if (obj != null) {
                    sb.append(renderJson(obj, 0, pretty))
                    i = e
                    continue
                }
            }
        } else if (c == '[') {
            val afterBracket = raw.substring(i + 1).trimStart().firstOrNull()
            if (afterBracket == '{' || afterBracket == '"' || afterBracket == '[') {
                val span = findBalancedJson(raw.substring(i))
                if (span != null && span.first == 0) {
                    val e = i + span.second
                    val jsonPart = raw.substring(i, e)
                    val arr = runCatching { JSONArray(jsonPart) }.getOrNull()
                    if (arr != null) {
                        sb.append(renderJson(arr, 0, pretty))
                        i = e
                        continue
                    }
                }
            }
        }
        sb.append(c)
        i++
    }
    val mapped = sb.toString()
    return if (pretty) {
        mapped.replace(Regex("""\n{3,}"""), "\n\n").trim()
    } else {
        val entryHead = Regex("""(?=\[[0-9:\- .]+\]\[[A-Za-z]+\])""")
        val parts = entryHead.split(mapped).map { it.trim() }.filter { it.isNotEmpty() }
        parts.joinToString("\n") { blk ->
            blk.lines().joinToString(" ") { it.trim() }.replace(Regex(""" {2,}"""), " ")
        }
    }
}

fun buildLogBoxText(logs: List<JSONObject>, pretty: Boolean, isScript: Boolean): String {
    val sb = StringBuilder()
    logs.forEach { l ->
        val level = l.optString("level", "INFO")
        val tag = l.optString("tag").ifBlank { "LOG" }
        val dt = l.optString("date")
        val tm = l.optString("time")
        val time = (if (dt.isNotBlank()) "$dt " else "") + tm
        sb.append("[$time][$level][$tag] ")
        if (isScript) {
            val title = l.optString("title")
            val msg = l.optString("message")
            sb.append(if (title.isNotBlank()) "$title  " else "").append(msg).append("\n")
            val req = l.optString("request")
            val resp = l.optString("response")
            if (req.isNotBlank()) sb.append("  请求: ").append(if (pretty) deepPrettyJson(req) else (tryCompactJson(req) ?: req)).append("\n")
            if (resp.isNotBlank()) sb.append("  响应: ").append(if (pretty) deepPrettyJson(resp) else (tryCompactJson(resp) ?: resp)).append("\n")
        } else {
            sb.append(l.optString("message")).append("\n")
            val detail = l.optString("detail")
            if (detail.isNotBlank()) sb.append("  详情: ").append(if (pretty) deepPrettyJson(detail) else (tryCompactJson(detail) ?: detail)).append("\n")
        }
        sb.append("\n")
    }
    return sb.toString().trimEnd()
}


