package io.github.rpcpilot.core

import android.content.Context
import android.os.Process
import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.ScheduleRule
import io.github.rpcpilot.model.StepNode
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 零依赖极简回环 HTTP 服务（替代 NanoHTTPD，杜绝高并发下会话状态卡死）。
 * 只绑定 127.0.0.1；短连接 Connection: close；固定有界线程池；每个 socket 4 秒超时。
 */
class PilotBridgeServer(private val port: Int, private val context: Context) {

    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    private val pool = ThreadPoolExecutor(
        4, 16, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(64)
    ) { r -> Thread(r, "pilot-http-worker").apply { isDaemon = true } }

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("127.0.0.1", port), 64)
        serverSocket = ss
        running = true
        Thread({
            while (running) {
                try {
                    val client = ss.accept()
                    runCatching {
                        pool.execute { handleClient(client) }
                    }.onFailure {
                        runCatching { writeResponse(client, 503, "{\"error\":\"busy\"}") }
                        runCatching { client.close() }
                    }
                } catch (_: Throwable) {
                    if (!running) break
                    try { Thread.sleep(50L) } catch (_: InterruptedException) { break }
                }
            }
        }, "pilot-raw-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            runCatching { socket.soTimeout = 4000 }
            val input = socket.getInputStream()
            val headerBytes = ByteArrayOutputStream()
            val buf = ByteArray(1)
            var matched = 0
            // 读取头部直到 \r\n\r\n（上限 16KB 防异常大包）
            while (headerBytes.size() < 16384 && matched < 4) {
                val n = input.read(buf)
                if (n <= 0) break
                val b = buf[0].toInt() and 0xFF
                headerBytes.write(b)
                matched = when {
                    (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                    else -> 0
                }
            }
            val headerText = headerBytes.toString("ISO-8859-1")
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return
            val reqLine = lines.first().split(" ")
            if (reqLine.size < 2) return
            val method = reqLine[0].uppercase()
            val rawPath = reqLine[1]
            val path = rawPath.substringBefore('?')
            val query = parseQuery(rawPath)

            var contentLength = 0
            for (l in lines.drop(1)) {
                val idx = l.indexOf(':')
                if (idx > 0 && l.substring(0, idx).trim().equals("content-length", ignoreCase = true)) {
                    contentLength = l.substring(idx + 1).trim().toIntOrNull() ?: 0
                }
            }
            contentLength = contentLength.coerceIn(0, 4 * 1024 * 1024)
            val body = if (contentLength > 0) {
                val b = ByteArray(contentLength)
                var off = 0
                while (off < contentLength) {
                    val n = input.read(b, off, contentLength - off)
                    if (n <= 0) break
                    off += n
                }
                String(b, 0, off, Charsets.UTF_8)
            } else ""

            val (status, jsonStr) = route(method, path, query, body)
            writeResponse(socket, status, jsonStr)
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val q = raw.substringAfter('?', "")
        if (q.isBlank()) return emptyMap()
        val m = mutableMapOf<String, String>()
        q.split('&').forEach { pair ->
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            runCatching { m[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8") }
        }
        return m
    }

    private fun writeResponse(socket: Socket, status: Int, bodyStr: String) {
        runCatching {
            val body = bodyStr.toByteArray(Charsets.UTF_8)
            val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "Error" }
            val head = "HTTP/1.1 $status $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
            val out: OutputStream = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
        }
        runCatching { socket.close() }
    }

    private fun route(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        return try {
            when {
                method == "GET" && path == "/status" -> 200 to buildStatus().toString()
                method == "GET" && path == "/scripts" -> 200 to JSONObject().apply {
                    val arr = JSONArray()
                    PilotScheduler.allScripts().forEach { arr.put(it.toJson()) }
                    put("scripts", arr)
                    put("serverNowMs", System.currentTimeMillis())
                }.toString()
                method == "POST" && path == "/syncScripts" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val n = PilotScheduler.syncScriptsFromJson(obj.optJSONArray("scripts") ?: JSONArray())
                    RuntimeLog.add("SCHEDULE", "INFO", "定时脚本列表已同步，当前共 $n 个脚本")
                    200 to JSONObject().put("ok", true).put("count", n).toString()
                }
                method == "POST" && path == "/toggleScript" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val r = PilotScheduler.toggleScript(obj.optString("scriptId"), obj.optBoolean("enabled", true))
                    200 to JSONObject().put("ok", r).toString()
                }
                method == "POST" && path == "/testWake" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val t = PilotScheduler.scheduleTestWake(obj.optString("scriptId"))
                    200 to JSONObject().put("ok", t > 0L).put("triggerAtMs", t).toString()
                }
                method == "POST" && path == "/previewSchedule" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val rule = ScheduleRule.fromJson(obj.optJSONObject("schedule") ?: obj)
                    val valid = if (rule.mode == "CRON") CronUtil.validate(rule.cron) else true
                    val list = if (valid) CronUtil.preview(rule, 5) else emptyList()
                    val arr = JSONArray(); val txt = JSONArray()
                    list.forEach { arr.put(it); txt.put(io.github.rpcpilot.model.PilotTime.formatMs(it)) }
                    200 to JSONObject().put("valid", valid).put("times", arr).put("text", txt).toString()
                }
                method == "POST" && path == "/testStep" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val step = StepNode.fromJson(obj.getJSONObject("step"))
                    200 to ScriptEngine.testSingleStep(step, obj.optString("successText", "\"success\":true")).toString()
                }
                method == "POST" && path == "/runScript" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val s = PilotScript.fromJson(obj.getJSONObject("script"))
                    val dry = if (obj.has("dryRun")) obj.optBoolean("dryRun") else null
                    val id = ScriptEngine.startAsync(s, dry, obj.optString("triggerBy", "manual_api"))
                    200 to JSONObject().put("runId", id).put("ok", true).toString()
                }
                method == "POST" && path == "/cancelRun" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    200 to JSONObject().put("ok", ScriptEngine.cancelRun(obj.optString("runId"))).toString()
                }
                method == "GET" && path == "/runs" -> 200 to ScriptEngine.runsSnapshot().toString()
                method == "POST" && path == "/runsClear" -> {
                    ScriptEngine.clearRuns()
                    200 to "{\"ok\":true}"
                }
                method == "POST" && path == "/runDelete" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val ok = ScriptEngine.deleteRun(obj.optString("runId"))
                    200 to JSONObject().put("ok", ok).toString()
                }
                method == "GET" && path == "/runDetail" -> {
                    val run = ScriptEngine.getRun(query["runId"].orEmpty())
                    if (run != null) 200 to run.toFullJson().toString() else 404 to "{\"error\":\"run not found\"}"
                }
                method == "POST" && path == "/runRpc" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val res = PilotRpcChannel.callConcurrent(
                        obj.optString("method"), obj.optString("data", "{}"),
                        obj.optLong("timeoutMs", 4000L), obj.optInt("concurrency", 1).coerceIn(1, 5),
                        isWinner = { false },
                    )
                    200 to JSONObject().apply { put("raw", res.raw); put("error", res.error ?: JSONObject.NULL); put("elapsedMs", res.elapsedMs) }.toString()
                }
                method == "GET" && path == "/capture" ->
                    200 to CaptureStore.query(query["sinceId"]?.toLongOrNull() ?: 0L, query["type"]).toString()
                method == "GET" && path == "/captureExport" -> 200 to CaptureStore.exportAllJson()
                method == "POST" && path == "/captureConfig" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    val typesList = mutableListOf<String>()
                    val tArr = obj.optJSONArray("types")
                    if (tArr != null) for (i in 0 until tArr.length()) typesList.add(tArr.optString(i))
                    CaptureStore.updateConfig(
                        if (obj.has("captureEnabled")) obj.optBoolean("captureEnabled") else null,
                        if (tArr != null) typesList else null,
                        if (obj.has("noiseFilter")) obj.optBoolean("noiseFilter") else null,
                    )
                    200 to JSONObject().put("ok", true).put("config", CaptureStore.getConfig()).toString()
                }
                method == "POST" && path == "/captureWindow" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    CaptureStore.startRecordWindow(obj.optLong("ms", 3000L))
                    200 to JSONObject().put("ok", true).put("windowEndMs", CaptureStore.getConfig().optLong("windowUntilMs")).toString()
                }
                method == "POST" && path == "/capturePin" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    200 to JSONObject().put("pinned", CaptureStore.togglePin(obj.optLong("id"))).toString()
                }
                method == "POST" && path == "/captureClear" -> {
                    CaptureStore.clearAll()
                    200 to "{\"ok\":true}"
                }
                method == "GET" && path == "/logs" -> {
                    val kind = query["kind"] ?: "runtime"
                    200 to (if (kind == "script") ScriptEngine.queryScriptLogs() else RuntimeLog.query(0L)).toString()
                }
                method == "GET" && path == "/logsExport" -> {
                    val kind = query["kind"] ?: "runtime"
                    val json = if (kind == "script") ScriptEngine.exportScriptLogs() else "{\"logs\":" + RuntimeLog.exportAll() + "}"
                    200 to json
                }
                method == "POST" && path == "/logsClear" -> {
                    val kind = JSONObject(body.ifBlank { "{}" }).optString("kind", "runtime")
                    if (kind == "script") ScriptEngine.clearScriptLogs() else RuntimeLog.clear()
                    200 to "{\"ok\":true}"
                }
                method == "POST" && path == "/captureIngest" -> {
                    val obj = JSONObject(body.ifBlank { "{}" })
                    obj.optJSONArray("items")?.let { CaptureStore.ingestBatch(it) }
                    200 to "{\"ok\":true}"
                }
                else -> 404 to "{\"error\":\"not found\"}"
            }
        } catch (t: Throwable) {
            200 to JSONObject().put("error", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    private fun buildStatus(): JSONObject {
        val uid = Process.myUid()
        val userId = uid / 100000
        val hooks = JSONObject()
        CaptureHooks.stateMap().forEach { (k, v) -> hooks.put(k, v) }
        return JSONObject().apply {
            put("ok", true); put("injected", true); put("pid", Process.myPid()); put("uid", uid); put("userId", userId)
            put("bridgeReady", PilotRpcChannel.isBridgeReady()); put("bridgeError", PilotRpcChannel.lastError())
            put("hooks", hooks); put("captureConfig", CaptureStore.getConfig()); put("runningCount", ScriptEngine.runningCount())
            put("schedules", PilotScheduler.nextTriggersJson()); put("serverNowMs", System.currentTimeMillis())
            put("timeOffsetMs", PilotScheduler.getServerTimeOffset()); put("port", port)
        }
    }
}
