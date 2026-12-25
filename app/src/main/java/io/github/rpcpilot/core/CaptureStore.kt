package io.github.rpcpilot.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashMap

data class CapItem(
    val id: Long,
    val type: String, // ariver, mtop, jsapi, http
    val method: String,
    val request: String,
    var response: String = "",
    var status: String = "pending",
    val timeMs: Long = System.currentTimeMillis(),
    var elapsedMs: Long = 0L,
    val fromScript: Boolean = false,
    var pinned: Boolean = false,
    var inWindow: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("method", method)
        put("request", request.take(12000))
        put("response", response.take(16000))
        put("status", status)
        put("timeMs", timeMs)
        put("elapsedMs", elapsedMs)
        put("fromScript", fromScript)
        put("pinned", pinned)
        put("inWindow", inWindow)
    }
}

/**
 * 抓包存储：默认只开启 ARIVER 链路，其余链路可单独开启；
 * 单次点击录制窗口开启时短暂采集全部非噪音链路。
 * 普通实时流保存在 500 条环形缓冲中，加星置顶项单独持久化保留。
 */
object CaptureStore {
    private const val MAX_RING = 500
    private const val MAX_PINNED = 200
    private val lock = Object()
    private val ring = LinkedHashMap<Long, CapItem>()
    private val pinnedMap = LinkedHashMap<Long, CapItem>()
    private val pendingByCallback = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Any, MutableList<Long>>())

    private var nextId: Long = 1L
    private var maxAssignedId: Long = 0L

    @Volatile private var diskFile: java.io.File? = null
    private val diskLock = Object()

    fun initStorage(filesDir: java.io.File) {
        synchronized(diskLock) {
            val dir = java.io.File(filesDir, "rpcpilot").apply { mkdirs() }
            diskFile = java.io.File(dir, "rpc_capture.jsonl")
        }
    }

    private fun appendToDisk(obj: JSONObject) {
        val f = diskFile ?: return
        synchronized(diskLock) {
            runCatching {
                if (f.length() > 8L * 1024 * 1024) {
                    val keep = f.readLines().takeLast(1500).joinToString("\n")
                    f.writeText(keep + "\n", Charsets.UTF_8)
                }
                f.appendText(obj.toString() + "\n", Charsets.UTF_8)
            }
        }
    }

    @Volatile var captureEnabled: Boolean = true
    @Volatile var noiseFilter: Boolean = true
    @Volatile private var enabledTypes: Set<String> = setOf("ariver")

    @Volatile private var windowStartMs: Long = 0L
    @Volatile private var windowEndMs: Long = 0L
    @Volatile private var windowStartId: Long = 0L

    private val noiseRegex = Regex(
        "(?i)(mdap|uploadlog|logupload|behaviorlog|tracklog|reportlog|apm_report|heartbeat|cdp_report|monitor/upload)",
        RegexOption.IGNORE_CASE,
    )
    private val staticExtRegex = Regex("(?i)\\.(png|jpg|jpeg|webp|gif|ttf|woff2?|mp4|mp3)(\\?|$)")

    fun getConfig(): JSONObject = JSONObject().apply {
        put("captureEnabled", captureEnabled)
        put("noiseFilter", noiseFilter)
        put("types", JSONArray(enabledTypes.toList()))
        put("windowUntilMs", windowEndMs)
        put("windowStartId", windowStartId)
        put("serverNowMs", System.currentTimeMillis())
    }

    @Synchronized
    fun updateConfig(enabled: Boolean?, types: List<String>?, noise: Boolean?) {
        enabled?.let { captureEnabled = it }
        noise?.let { noiseFilter = it }
        if (types != null) enabledTypes = types.toSet()
    }

    @Synchronized
    fun startRecordWindow(durationMs: Long = 3000L) {
        val now = System.currentTimeMillis()
        windowStartMs = now
        windowEndMs = now + durationMs
        windowStartId = maxAssignedId + 1L
    }

    fun windowStatus(): Pair<Long, Long> = Pair(windowStartMs, windowEndMs)

    fun isTypeEnabled(type: String, isNoise: Boolean): Boolean {
        if (!captureEnabled) return false
        if (noiseFilter && isNoise) return false
        val now = System.currentTimeMillis()
        if (now in windowStartMs..windowEndMs) return true
        return enabledTypes.contains(type)
    }

    fun recordRequest(type: String, method: String, requestPayload: String, callbackKey: Any? = null): Long {
        val isNoise = noiseRegex.containsMatchIn(method) || (type == "http" && staticExtRegex.containsMatchIn(method))
        if (!isTypeEnabled(type, isNoise)) return -1L
        val now = System.currentTimeMillis()
        val inWin = now in windowStartMs..windowEndMs
        synchronized(lock) {
            val id = nextId++
            maxAssignedId = id
            val item = CapItem(id = id, type = type, method = method, request = requestPayload, fromScript = PilotRpcChannel.isInternalCall(), inWindow = inWin)
            ring[id] = item
            if (ring.size > MAX_RING) {
                val oldestKey = ring.keys.firstOrNull { !ring[it]!!.pinned }
                if (oldestKey != null) ring.remove(oldestKey) else ring.remove(ring.keys.first())
            }
            if (callbackKey != null) {
                val list = pendingByCallback[callbackKey] ?: mutableListOf<Long>().also { pendingByCallback[callbackKey] = it }
                list.add(id)
            }
            return id
        }
    }

    fun attachCallback(id: Long, callbackKey: Any) {
        if (id <= 0L) return
        synchronized(lock) {
            val list = pendingByCallback[callbackKey] ?: mutableListOf<Long>().also { pendingByCallback[callbackKey] = it }
            if (!list.contains(id)) list.add(id)
        }
    }

    fun recordResponseForCallback(callbackKey: Any, payload: String, elapsedHintMs: Long = 0L): Boolean {
        val ids: List<Long>? = synchronized(lock) {
            val l = pendingByCallback[callbackKey] ?: return false
            val head = if (l.isNotEmpty()) l.removeAt(0) else null
            if (l.isEmpty()) pendingByCallback.remove(callbackKey)
            if (head != null) listOf(head) else null
        }
        if (ids.isNullOrEmpty()) return false
        updateResponse(ids[0], payload, elapsedHintMs)
        return true
    }

    fun recordResponseById(id: Long, payload: String, elapsedMs: Long, statusText: String? = null) {
        synchronized(lock) {
            val item = ring[id] ?: pinnedMap[id] ?: return
            item.response = payload
            item.elapsedMs = if (item.timeMs > 0L) System.currentTimeMillis() - item.timeMs else elapsedMs
            item.status = statusText ?: inferStatus(payload)
            if (item.pinned) pinnedMap[id] = item
            appendToDisk(item.toJson())
        }
    }

    private fun updateResponse(id: Long, payload: String, elapsedHintMs: Long) {
        recordResponseById(id, payload, elapsedHintMs)
    }

    private fun inferStatus(payload: String): String {
        if (payload.isBlank()) return "empty"
        if (payload.contains("STOCK_INSUFFICIENT")) return "STOCK_INSUFFICIENT"
        if (payload.contains("\"success\":true") || payload.contains("\"success\": true")) return "success"
        if (payload.contains("\"success\":false") || payload.contains("\"success\": false")) return "fail"
        if (payload.contains("\"resultCode\":\"SUCCESS\"")) return "SUCCESS"
        return "resp"
    }

    @Synchronized
    fun togglePin(id: Long): Boolean {
        synchronized(lock) {
            val item = ring[id] ?: pinnedMap[id] ?: return false
            item.pinned = !item.pinned
            if (item.pinned) {
                pinnedMap[id] = item
                while (pinnedMap.size > MAX_PINNED) {
                    val k = pinnedMap.keys.first()
                    pinnedMap.remove(k)
                    ring[k]?.pinned = false
                }
            } else {
                pinnedMap.remove(id)
            }
            return item.pinned
        }
    }

    @Synchronized
    fun ingestBatch(arr: JSONArray) {
        synchronized(lock) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = nextId++
                if (id > maxAssignedId) maxAssignedId = id
                val item = CapItem(
                    id = id,
                    type = o.optString("type", "ariver"),
                    method = o.optString("method"),
                    request = o.optString("request"),
                    response = o.optString("response"),
                    status = o.optString("status", "resp"),
                    timeMs = o.optLong("timeMs", System.currentTimeMillis()),
                    elapsedMs = o.optLong("elapsedMs", 0L),
                    fromScript = o.optBoolean("fromScript", false),
                    inWindow = o.optBoolean("inWindow", false),
                )
                ring[id] = item
            }
            while (ring.size > MAX_RING) {
                val k = ring.keys.firstOrNull { !ring[it]!!.pinned } ?: ring.keys.first()
                ring.remove(k)
            }
        }
    }

    @Synchronized
    fun clearAll() {
        synchronized(lock) {
            val keep = pinnedMap.values.toList()
            ring.clear()
            keep.forEach { ring[it.id] = it }
            pendingByCallback.clear()
        }
        synchronized(diskLock) { runCatching { diskFile?.delete() } }
    }

    fun query(sinceId: Long, typeFilter: String?): JSONObject {
        synchronized(lock) {
            val arr = JSONArray()
            val combined = LinkedHashMap<Long, CapItem>()
            pinnedMap.forEach { (k, v) -> combined[k] = v }
            ring.forEach { (k, v) -> if (k > sinceId) combined[k] = v }
            combined.values.filter { typeFilter == null || typeFilter == "all" || it.type == typeFilter }
                .sortedBy { it.id }.takeLast(150).forEach { arr.put(it.toJson()) }
            val (ws, we) = windowStatus()
            val windowItems = JSONArray()
            ring.values.filter { it.id >= windowStartId && it.timeMs >= ws - 50 }.forEach { windowItems.put(it.toJson()) }
            return JSONObject().apply {
                put("items", arr)
                put("maxId", maxAssignedId)
                put("windowStartMs", ws)
                put("windowEndMs", we)
                put("serverNowMs", System.currentTimeMillis())
                put("windowItems", windowItems)
                put("config", getConfig())
            }
        }
    }

    @Synchronized
    fun exportAllJson(): String {
        val arr = JSONArray()
        val f = diskFile
        var fromDisk = false
        if (f != null && f.exists()) {
            runCatching {
                f.readLines().takeLast(2000).forEach { line ->
                    if (line.isNotBlank()) runCatching { arr.put(JSONObject(line)) }
                }
                fromDisk = arr.length() > 0
            }
        }
        if (!fromDisk) {
            synchronized(lock) {
                val combined = LinkedHashMap<Long, CapItem>()
                pinnedMap.forEach { (k, v) -> combined[k] = v }
                ring.forEach { (k, v) -> combined[k] = v }
                combined.values.sortedBy { it.id }.forEach { arr.put(it.toJson()) }
            }
        }
        val root = JSONObject()
        root.put("exportedAtMs", System.currentTimeMillis())
        root.put("count", arr.length())
        root.put("items", arr)
        return root.toString(2)
    }

    fun exportPinnedJson(): String {
        synchronized(lock) {
            val arr = JSONArray()
            pinnedMap.values.forEach { arr.put(it.toJson()) }
            return arr.toString(2)
        }
    }
}
