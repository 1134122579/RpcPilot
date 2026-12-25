package io.github.rpcpilot.core

import io.github.rpcpilot.model.ScheduleRule
import java.util.Calendar

/**
 * 轻量标准 Cron（支持 5 段 min..dow 或 6 段 sec..dow）与定时规则下次触发时间计算。
 * 字段支持：* 、具体数字、逗号列表、横杠范围、斜杠步长（如 *\/5）。
 */
object CronUtil {

    private data class Field(val allowed: BooleanArray, val min: Int, val max: Int) {
        fun contains(v: Int): Boolean {
            if (v < min || v > max) return false
            return allowed[v - min]
        }
    }

    private fun parseField(raw: String, min: Int, max: Int, sundayAlias: Boolean = false): Field {
        val size = max - min + 1
        val set = BooleanArray(size)
        val text = raw.trim()
        if (text == "*" || text == "?") {
            for (i in 0 until size) set[i] = true
            return Field(set, min, max)
        }
        for (partRaw in text.split(",")) {
            val part = partRaw.trim()
            if (part.isEmpty()) continue
            val slashIdx = part.indexOf('/')
            val step = if (slashIdx >= 0) (part.substring(slashIdx + 1).toIntOrNull() ?: 1).coerceAtLeast(1) else 1
            val rangePart = if (slashIdx >= 0) part.substring(0, slashIdx) else part
            val start: Int
            val end: Int
            if (rangePart == "*" || rangePart == "?") {
                start = min; end = max
            } else if (rangePart.contains("-")) {
                val a = rangePart.substringBefore("-").trim().toIntOrNull() ?: min
                val b = rangePart.substringAfter("-").trim().toIntOrNull() ?: max
                start = normalize(a, min, max, sundayAlias); end = normalize(b, min, max, sundayAlias)
            } else {
                start = normalize(rangePart.trim().toIntOrNull() ?: min, min, max, sundayAlias)
                end = if (slashIdx >= 0) max else start
            }
            var v = start
            while (v <= end) {
                val idx = v - min
                if (idx in 0 until size) set[idx] = true
                v += step
            }
        }
        return Field(set, min, max)
    }

    private fun normalize(v: Int, min: Int, max: Int, sundayAlias: Boolean): Int {
        var n = v
        if (sundayAlias && n == 7) n = 0
        return n.coerceIn(min, max)
    }

    private data class CronParsed(
        val sec: Field, val min: Field, val hour: Field,
        val dom: Field, val mon: Field, val dow: Field,
        val hasSec: Boolean,
    )

    private fun parse(expr: String): CronParsed? = runCatching {
        val p = expr.trim().split(Regex("\\s+"))
        if (p.size != 5 && p.size != 6) return null
        if (p.size == 6) {
            CronParsed(
                parseField(p[0], 0, 59), parseField(p[1], 0, 59), parseField(p[2], 0, 23),
                parseField(p[3], 1, 31), parseField(p[4], 1, 12), parseField(p[5], 0, 6, true), true
            )
        } else {
            CronParsed(
                parseField("0", 0, 59), parseField(p[0], 0, 59), parseField(p[1], 0, 23),
                parseField(p[2], 1, 31), parseField(p[3], 1, 12), parseField(p[4], 0, 6, true), false
            )
        }
    }.getOrNull()

    fun validate(expr: String): Boolean = parse(expr) != null

    fun nextCron(expr: String, afterMs: Long): Long? {
        val c = parse(expr) ?: return null
        val cal = Calendar.getInstance()
        // 对齐到下一秒，避免重复命中当前秒
        cal.timeInMillis = ((afterMs / 1000L) + 1L) * 1000L
        val limitMs = afterMs + 366L * 24L * 3600L * 1000L
        var guard = 0
        while (cal.timeInMillis < limitMs && guard < 400000) {
            guard++
            val mon = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val dow = cal.get(Calendar.DAY_OF_WEEK) - 1 // Calendar.SUNDAY=1 -> 0
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            val minute = cal.get(Calendar.MINUTE)

            val dayOk = if (c.dom.contains(day) && c.dow.contains(dow)) true
            else if (!isRestricted(c.dom) && c.dow.contains(dow)) true
            else if (isRestricted(c.dom) && !isRestricted(c.dow)) false
            else (c.dom.contains(day) || c.dow.contains(dow))

            if (!c.mon.contains(mon) || !dayOk) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                continue
            }
            if (!c.hour.contains(hour)) {
                cal.add(Calendar.HOUR_OF_DAY, 1)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                continue
            }
            if (!c.min.contains(minute)) {
                cal.add(Calendar.MINUTE, 1)
                cal.set(Calendar.SECOND, 0)
                continue
            }
            val sec = cal.get(Calendar.SECOND)
            var s = sec
            while (s <= 59) {
                if (c.sec.contains(s)) {
                    cal.set(Calendar.SECOND, s)
                    cal.set(Calendar.MILLISECOND, 0)
                    return cal.timeInMillis
                }
                s++
            }
            cal.add(Calendar.MINUTE, 1)
            cal.set(Calendar.SECOND, 0)
        }
        return null
    }

    private fun isRestricted(f: Field): Boolean = (f.max - f.min + 1).let { n -> (0 until n).count { f.allowed[it] } < n }

    fun parseTimeOfDayMs(raw: String): Triple<Int, Int, Int> {
        val clean = raw.trim()
        val parts = clean.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 0
        val m = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val secPart = parts.getOrNull(2) ?: "0"
        val sp = secPart.split(".")
        val s = sp[0].toIntOrNull()?.coerceIn(0, 59) ?: 0
        val msStr = (sp.getOrNull(1) ?: "0").padEnd(3, '0').take(3)
        val ms = msStr.toIntOrNull()?.coerceIn(0, 999) ?: 0
        return Triple(h * 3600000 + m * 60000 + s * 1000 + ms, 0, 0)
    }

    private fun dayStartMs(afterMs: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = afterMs
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** 计算下次计划执行时间（含开抢偏移，由调用方决定是否叠加预热） */
    fun nextTrigger(rule: ScheduleRule, afterMs: Long): Long? {
        return when (rule.mode) {
            "CRON" -> nextCron(rule.cron, afterMs)?.let { it + rule.offsetMs }
            "WEEKLY" -> {
                val dayStart = dayStartMs(afterMs)
                val (dayMs, _, _) = parseTimeOfDayMs(rule.timeOfDay)
                for (add in 0..14) {
                    val base = dayStart + add * 86400000L
                    val cal = Calendar.getInstance().apply { timeInMillis = base }
                    val isoDow = when (cal.get(Calendar.DAY_OF_WEEK)) {
                        Calendar.MONDAY -> 1; Calendar.TUESDAY -> 2; Calendar.WEDNESDAY -> 3
                        Calendar.THURSDAY -> 4; Calendar.FRIDAY -> 5; Calendar.SATURDAY -> 6
                        else -> 7
                    }
                    val candidate = base + dayMs
                    if (isoDow in rule.weekDays && candidate > afterMs) return candidate + rule.offsetMs
                }
                null
            }
            else -> { // DAILY / BURST 每日定点
                val dayStart = dayStartMs(afterMs)
                val (dayMs, _, _) = parseTimeOfDayMs(rule.timeOfDay)
                val today = dayStart + dayMs
                val base = if (today + rule.offsetMs > afterMs) today else today + 86400000L
                base + rule.offsetMs
            }
        }
    }

    fun preview(rule: ScheduleRule, count: Int = 3, fromMs: Long = System.currentTimeMillis()): List<Long> {
        val out = mutableListOf<Long>()
        var cursor = fromMs
        repeat(count) {
            val n = nextTrigger(rule, cursor) ?: return@repeat
            out.add(n)
            cursor = n
        }
        return out
    }
}
