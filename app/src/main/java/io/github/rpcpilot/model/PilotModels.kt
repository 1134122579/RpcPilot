package io.github.rpcpilot.model

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 步骤节点模型：采用树形结构（LOOP 持有 children），节点以 UUID 标识。
 * 分支动作不使用步骤序号，杜绝重排/删除后悬空跳转。
 */
data class StepNode(
    val id: String = UUID.randomUUID().toString(),
    val type: String = "RPC", // RPC, DELAY, CONDITION, LOOP, NOTIFY
    val title: String = "RPC 调用",
    val channel: String = "ariver", // ariver (MTOP 参数若属桥接口亦走桥)
    val method: String = "",
    val dataJson: String = "{}",
    val timeoutMs: Long = 3000L,
    val concurrency: Int = 1, // 1..5
    val repeatMaxMs: Long = 0L, // >0 时单步内循环重发直到成功/预算耗尽（直达执行核心）
    val repeatIntervalMs: Long = 120L,
    val lockOnSuccess: Boolean = false, // 防资损：命中成功条件后本步不再执行（默认写操作开启）
    val isWrite: Boolean = false,
    val extractVars: Map<String, String> = emptyMap(), // varName -> dot path
    val delayMs: Long = 500L,
    val delayMaxMs: Long = 0L,
    val condLeft: String = "response", // 变量名或响应路径
    val condOp: String = "contains", // eq, ne, contains, notContains, exists, gt, lt
    val condRight: String = "",
    val condOnTrue: String = "CONTINUE", // CONTINUE, BREAK_LOOP, STOP_RUN, SKIP_NEXT
    val condOnFalse: String = "CONTINUE",
    val loopIntervalMs: Long = 120L,
    val loopMaxMs: Long = 20000L,
    val loopMaxCount: Int = 100,
    val successText: String = "", // 非空时覆盖脚本默认成功匹配串
    val successPath: String = "", // 若填写（如 resultData.exchangeStatus）优先按路径值比较
    val successValue: String = "",
    val children: List<StepNode> = emptyList(),
) {
    fun toJson(): JSONObject {
        val ex = JSONObject()
        extractVars.forEach { (k, v) -> ex.put(k, v) }
        val ch = JSONArray()
        children.forEach { ch.put(it.toJson()) }
        return JSONObject().apply {
            put("id", id)
            put("type", type)
            put("title", title)
            put("channel", channel)
            put("method", method)
            put("dataJson", dataJson)
            put("timeoutMs", timeoutMs)
            put("concurrency", concurrency.coerceIn(1, 5))
            put("repeatMaxMs", repeatMaxMs)
            put("repeatIntervalMs", repeatIntervalMs)
            put("lockOnSuccess", lockOnSuccess)
            put("isWrite", isWrite)
            put("extractVars", ex)
            put("delayMs", delayMs)
            put("delayMaxMs", delayMaxMs)
            put("condLeft", condLeft)
            put("condOp", condOp)
            put("condRight", condRight)
            put("condOnTrue", condOnTrue)
            put("condOnFalse", condOnFalse)
            put("loopIntervalMs", loopIntervalMs)
            put("loopMaxMs", loopMaxMs)
            put("loopMaxCount", loopMaxCount)
            put("successText", successText)
            put("successPath", successPath)
            put("successValue", successValue)
            put("children", ch)
        }
    }

    companion object {
        fun fromJson(o: JSONObject): StepNode {
            val exObj = o.optJSONObject("extractVars") ?: JSONObject()
            val ex = mutableMapOf<String, String>()
            exObj.keys().forEach { k -> ex[k] = exObj.optString(k, "") }
            val chArr = o.optJSONArray("children") ?: JSONArray()
            val ch = mutableListOf<StepNode>()
            for (i in 0 until chArr.length()) ch.add(fromJson(chArr.getJSONObject(i)))
            return StepNode(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                type = o.optString("type", "RPC"),
                title = o.optString("title", "步骤"),
                channel = o.optString("channel", "ariver"),
                method = o.optString("method", ""),
                dataJson = o.optString("dataJson", "{}"),
                timeoutMs = o.optLong("timeoutMs", 3000L),
                concurrency = o.optInt("concurrency", 1).coerceIn(1, 5),
                repeatMaxMs = o.optLong("repeatMaxMs", 0L),
                repeatIntervalMs = o.optLong("repeatIntervalMs", 120L),
                lockOnSuccess = o.optBoolean("lockOnSuccess", false),
                isWrite = o.optBoolean("isWrite", false),
                extractVars = ex,
                delayMs = o.optLong("delayMs", 500L),
                delayMaxMs = o.optLong("delayMaxMs", 0L),
                condLeft = o.optString("condLeft", "response"),
                condOp = o.optString("condOp", "contains"),
                condRight = o.optString("condRight", ""),
                condOnTrue = o.optString("condOnTrue", "CONTINUE"),
                condOnFalse = o.optString("condOnFalse", "CONTINUE"),
                loopIntervalMs = o.optLong("loopIntervalMs", 120L),
                loopMaxMs = o.optLong("loopMaxMs", 20000L),
                loopMaxCount = o.optInt("loopMaxCount", 100),
                successText = o.optString("successText", ""),
                successPath = o.optString("successPath", ""),
                successValue = o.optString("successValue", ""),
                children = ch,
            )
        }

        fun looksLikeWrite(text: String): Boolean {
            val t = text.lowercase(Locale.ROOT)
            val keys = listOf("exchange", "redeem", "buy", "purchase", "consume", "cost", "benefitCost", "submit", "confirm")
            return keys.any { t.contains(it) }
        }

        /** 一键转步骤：自动清洗桥接外壳字段，提取业务 requestData */
        fun fromCapture(method: String, rawPayload: String, sourceType: String = "ARIVER"): StepNode {
            val cleaned = cleanCapturePayload(rawPayload)
            val write = looksLikeWrite(method + " " + cleaned)
            val ch = if (sourceType.equals("MTOP", ignoreCase = true)) "ariver" else "ariver"
            return StepNode(
                title = if (write) "提交：$method" else "调用：$method",
                channel = ch,
                method = method,
                dataJson = cleaned,
                lockOnSuccess = write,
                isWrite = write,
            )
        }

        fun cleanCapturePayload(raw: String): String {
            val strippedPrefixes = listOf("__")
            return runCatching {
                val obj = JSONObject(raw)
                if (obj.has("requestData")) {
                    val inner = obj.opt("requestData")
                    return if (inner is String) inner else inner.toString()
                }
                val out = JSONObject()
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    if (strippedPrefixes.any { p -> k.startsWith(p) }) continue
                    if (k in listOf("wua", "useWua", "disableLimitView", "operationType", "execEngine", "apiCallLink")) continue
                    out.put(k, obj.opt(k))
                }
                out.toString()
            }.getOrElse { raw }
        }

        fun findSuspiciousFields(dataJson: String): List<String> {
            val hits = mutableListOf<String>()
            val tokens = listOf("timestamp", "starttime", "token", "requestid", "nonce", "timestampms")
            runCatching {
                val obj = JSONObject(dataJson)
                obj.keys().forEach { k ->
                    if (tokens.any { t -> k.lowercase(Locale.ROOT).contains(t) }) hits.add(k)
                }
            }
            return hits
        }
    }
}

data class ScheduleRule(
    val mode: String = "BURST", // BURST, DAILY, WEEKLY, CRON
    val timeOfDay: String = "10:00:00.000", // HH:mm:ss 或 HH:mm:ss.SSS
    val weekDays: List<Int> = listOf(1, 2, 3, 4, 5), // 1=周一 .. 7=周日
    val cron: String = "0 0 10 * * *",
    val preheatSec: Int = 5,
    val businessPreheat: Boolean = false, // 默认关闭业务预热（直达提交不发额外业务查询）
    val offsetMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode)
        put("timeOfDay", timeOfDay)
        put("weekDays", JSONArray(weekDays))
        put("cron", cron)
        put("preheatSec", preheatSec)
        put("businessPreheat", businessPreheat)
        put("offsetMs", offsetMs)
    }

    fun describe(): String = when (mode) {
        "DAILY" -> "每日 ${timeOfDay.take(8)}"
        "WEEKLY" -> "周计划（周${weekDays.sorted().joinToString("、周") { dayLabel(it) }}）${timeOfDay.take(8)}"
        "CRON" -> "Cron: $cron"
        else -> "定点触发 ${timeOfDay} · 偏移 ${offsetMs}ms" + if (businessPreheat) " · 提前${preheatSec}s预热" else ""
    }

    companion object {
        fun dayLabel(d: Int): String = listOf("一", "二", "三", "四", "五", "六", "日").getOrElse(d - 1) { "?" }

        fun fromJson(o: JSONObject?): ScheduleRule {
            if (o == null) return ScheduleRule()
            val wd = mutableListOf<Int>()
            val arr = o.optJSONArray("weekDays")
            if (arr != null) for (i in 0 until arr.length()) wd.add(arr.optInt(i, 1))
            return ScheduleRule(
                mode = o.optString("mode", "BURST"),
                timeOfDay = o.optString("timeOfDay", "10:00:00.000"),
                weekDays = if (wd.isEmpty()) listOf(1, 2, 3, 4, 5) else wd,
                cron = o.optString("cron", "0 0 10 * * *"),
                preheatSec = o.optInt("preheatSec", 5),
                businessPreheat = o.optBoolean("businessPreheat", false),
                offsetMs = o.optLong("offsetMs", 0L),
            )
        }
    }
}

data class PilotScript(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "新建脚本",
    val enabled: Boolean = true,
    val dryRun: Boolean = false, // 演练模式：写步骤只打印参数不发包
    val successText: String = "\"success\":true", // 支持纯文本包含匹配（自动兼容转义 JSON）
    val successPath: String = "", // 非空时优先按路径值判定成功
    val successValue: String = "true",
    val stopKeywords: String = "已达,限兑,同一用户,同一终端,活动已结束,未实名,实名不符",
    val schedule: ScheduleRule = ScheduleRule(),
    val steps: List<StepNode> = emptyList(),
) {
    fun toJson(): JSONObject {
        val st = JSONArray()
        steps.forEach { st.put(it.toJson()) }
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            put("enabled", enabled)
            put("dryRun", dryRun)
            put("successText", successText)
            put("successPath", successPath)
            put("successValue", successValue)
            put("stopKeywords", stopKeywords)
            put("schedule", schedule.toJson())
            put("steps", st)
        }
    }

    companion object {
        fun fromJson(o: JSONObject): PilotScript {
            val st = mutableListOf<StepNode>()
            val arr = o.optJSONArray("steps") ?: JSONArray()
            for (i in 0 until arr.length()) st.add(StepNode.fromJson(arr.getJSONObject(i)))
            return PilotScript(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = o.optString("name", "未命名脚本"),
                enabled = o.optBoolean("enabled", true),
                dryRun = o.optBoolean("dryRun", false),
                successText = o.optString("successText", "\"success\":true"),
                successPath = o.optString("successPath", ""),
                successValue = o.optString("successValue", "true"),
                stopKeywords = o.optString("stopKeywords", "已达,限兑,同一用户,同一终端,活动已结束,未实名,实名不符"),
                schedule = ScheduleRule.fromJson(o.optJSONObject("schedule")),
                steps = st,
            )
        }

        /** 单接口直达提交模板：不做前置校验，支持毫秒偏移/间隔/并发/窗口 */
        fun directSubmitTemplate(method: String, dataJson: String): PilotScript {
            val write = StepNode.looksLikeWrite(method + dataJson)
            return PilotScript(
                name = method.substringAfterLast('.').take(22),
                steps = listOf(
                    StepNode(
                        title = "直达提交 · ${method.takeLast(28)}",
                        method = method,
                        dataJson = dataJson,
                        concurrency = 1,
                        repeatMaxMs = 0L, // 持续窗口默认 0：只发一次，不自动重试
                        repeatIntervalMs = 120L,
                        lockOnSuccess = true,
                        isWrite = write,
                    )
                ),
            )
        }
    }
}

object PilotTime {
    fun formatMs(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA).format(Date(ms))
    fun formatShort(ms: Long): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))
}
