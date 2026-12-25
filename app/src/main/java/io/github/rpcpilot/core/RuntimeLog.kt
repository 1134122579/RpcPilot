package io.github.rpcpilot.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 软件运行日志（模块注入、服务启动、定时排期、唤醒保活、脚本触发等）环形记录器。
 * 与脚本执行报告分开存储，支持增量查询、导出、清空与持久化。
 */
object RuntimeLog {
    private const val MAX_ITEMS = 5000
    private val lock = Object()
    private val items = LinkedHashMap<Long, JSONObject>()
    private var nextId = 1L
    @Volatile private var dir: File? = null
    @Volatile private var lastWriteMs = 0L

    fun init(filesDir: File) {
        dir = File(filesDir, "rpcpilot").apply { mkdirs() }
        load()
        add("BOOT", "INFO", "RPC 脚本助手运行日志已初始化")
    }

    fun add(tag: String, level: String = "INFO", message: String, detail: String? = null) {
        synchronized(lock) {
            val id = nextId++
            val obj = JSONObject().apply {
                put("id", id)
                put("ts", System.currentTimeMillis())
                put("time", SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date()))
                put("tag", tag)
                put("level", level)
                put("message", message)
                if (!detail.isNullOrBlank()) put("detail", detail.take(4000))
            }
            items[id] = obj
            while (items.size > MAX_ITEMS) items.remove(items.keys.first())
            val now = System.currentTimeMillis()
            if (now - lastWriteMs > 2000L || level == "ERROR") {
                lastWriteMs = now
                persist()
            }
        }
    }

    fun query(sinceId: Long): JSONObject {
        synchronized(lock) {
            val arr = JSONArray()
            items.values.filter { it.optLong("id") > sinceId }.forEach { arr.put(it) }
            return JSONObject().put("items", arr).put("maxId", items.keys.maxOrNull() ?: 0L)
        }
    }

    fun exportAll(): String {
        synchronized(lock) {
            val arr = JSONArray()
            items.values.forEach { arr.put(it) }
            return arr.toString(2)
        }
    }

    fun clear() {
        synchronized(lock) {
            items.clear()
            persist()
        }
    }

    private fun file(): File? = dir?.let { File(it, "runtime_logs.json") }

    private fun persist() {
        runCatching {
            val f = file() ?: return
            val arr = JSONArray()
            items.values.toList().takeLast(5000).forEach { arr.put(it) }
            val tmp = File(f.parentFile, "runtime_logs.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }

    private fun load() {
        runCatching {
            val f = file() ?: return
            if (!f.exists()) return
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optLong("id")
                items[id] = o
                if (id >= nextId) nextId = id + 1
            }
        }
    }
}
