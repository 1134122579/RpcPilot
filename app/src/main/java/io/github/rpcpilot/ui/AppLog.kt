package io.github.rpcpilot.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 应用侧本地日志仓库（存在本 App 自己的 filesDir 下，不依赖目标应用账号/注入进程）。
 * 所有记录持久保留，只有用户点“清空日志”时才会删除。
 */
object AppLog {
    private const val MAX_ITEMS = 5000
    private val lock = Any()
    @Volatile private var file: File? = null
    private var cache: JSONArray? = null
    private var nextId = 1L

    fun init(context: Context) {
        if (file == null) {
            synchronized(lock) {
                if (file == null) {
                    file = File(context.applicationContext.filesDir, "app_logs.json")
                    load()
                }
            }
        }
    }

    private fun load(): JSONArray {
        cache?.let { return it }
        val f = file ?: return JSONArray()
        val arr = runCatching { if (f.exists()) JSONArray(f.readText(Charsets.UTF_8)) else JSONArray() }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optLong("id") ?: 0L
            if (id >= nextId) nextId = id + 1
        }
        cache = arr
        return arr
    }

    private fun save(arr: JSONArray) {
        cache = arr
        runCatching {
            val f = file ?: return
            val tmp = File(f.parentFile, "app_logs.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }

    private fun nowObj(kind: String, tag: String, level: String, message: String): JSONObject {
        val now = System.currentTimeMillis()
        return JSONObject().apply {
            put("id", nextId++)
            put("ts", now)
            put("time", SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date(now)))
            put("date", SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(now)))
            put("tag", tag)
            put("level", level)
            put("message", message)
            put("kind", kind)
            put("source", "app")
        }
    }

    /** 应用侧运行日志 */
    fun add(tag: String, message: String, level: String = "INFO", detail: String? = null) {
        synchronized(lock) {
            val arr = load()
            val obj = nowObj("runtime", tag, level, message)
            if (!detail.isNullOrBlank()) obj.put("detail", detail.take(4000))
            arr.put(obj)
            while (arr.length() > MAX_ITEMS) arr.remove(0)
            save(arr)
        }
    }

    /** 把 Hook 进程上报的运行日志/脚本日志并入本地仓库并去重（按 ts+tag+message 指纹） */
    fun importFromHook(kind: String, items: List<JSONObject>) {
        if (items.isEmpty()) return
        synchronized(lock) {
            val arr = load()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                o.optString("key").takeIf { it.isNotBlank() }?.let { seen.add(it) }
            }
            var changed = false
            for (src in items) {
                val ts = src.optLong("ts")
                val tag = src.optString("tag")
                val msg = src.optString("message")
                val fp = "hook:$kind:${src.optString("runId")}:$ts:$tag:${src.optString("title")}:$msg"
                if (!seen.add(fp)) continue
                val obj = JSONObject(src.toString())
                obj.put("kind", kind)
                obj.put("source", "hook")
                obj.put("key", fp)
                if (!obj.has("id")) obj.put("id", nextId++)
                if (!obj.has("time")) obj.put("time", SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date(ts)))
                if (!obj.has("date")) obj.put("date", SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(ts)))
                arr.put(obj)
                changed = true
            }
            if (changed) {
                while (arr.length() > MAX_ITEMS) arr.remove(0)
                save(arr)
            }
        }
    }

    /** 按 kind 读取（runtime 含应用日志+Hook运行日志；script 为脚本执行日志），按时间升序 */
    fun byKind(kind: String): List<JSONObject> {
        synchronized(lock) {
            val arr = load()
            val out = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("kind", "runtime") == kind) out.add(o)
            }
            out.sortBy { it.optLong("ts") }
            return out
        }
    }

    /** 清空某一类日志（同时清掉本仓库和 Hook 侧已同步来的同类记录） */
    fun clearKind(kind: String) {
        synchronized(lock) {
            val arr = load()
            val keep = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("kind", "runtime") != kind) keep.put(o)
            }
            save(keep)
        }
    }

    fun exportText(kind: String): String {
        val sb = StringBuilder()
        sb.append("==== ${if (kind == "script") "脚本执行日志" else "软件运行日志"} ====\n\n")
        byKind(kind).forEach { l ->
            sb.append("[${l.optString("date")} ${l.optString("time")}][${l.optString("level", "INFO")}][${l.optString("tag")}] ${l.optString("message")}\n")
            val title = l.optString("title")
            if (title.isNotBlank()) sb.append("  步骤：$title\n")
            val req = l.optString("request")
            if (req.isNotBlank()) sb.append("  请求：$req\n")
            val resp = l.optString("response")
            if (resp.isNotBlank()) sb.append("  响应：$resp\n")
            val detail = l.optString("detail")
            if (detail.isNotBlank()) sb.append("  详情：$detail\n")
            sb.append("\n")
        }
        return sb.toString()
    }
}
