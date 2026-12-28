package io.github.rpcpilot.core

import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.StepNode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 步骤脚本执行引擎（独立调度与执行，不依赖全局熔断）。
 * - 结构化 LOOP 子步骤块（UUID 标识），无序号跳转悬空风险
 * - 变量路径自动穿透 resultData 双层转义 JSON
 * - 写步骤 lockOnSuccess 成功锁 + maxSuccess 预算保护
 * - Dry-Run 演练拦截写请求，仅打印最终参数
 * - 全程执行明细与实时进度可查询
 */
object ScriptEngine {

    private enum class FlowAction { CONTINUE, BREAK_LOOP, STOP_RUN, SKIP_NEXT, TARGET_SUCCESS }

    class ActiveRun(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val startMs: Long,
        val dryRun: Boolean,
        val triggeredBy: String,
        val items: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf()),
        @Volatile var attempts: Int = 0,
        @Volatile var lastPreview: String = "",
        @Volatile var outcome: String = "RUNNING", // RUNNING, SUCCESS, BUSINESS, ERROR
        @Volatile var detail: String = "",
        @Volatile var endMs: Long = 0L,
    ) {
        val cancelFlag = AtomicBoolean(false)

        fun toSummaryJson(): JSONObject = JSONObject().apply {
            put("runId", runId)
            put("scriptId", scriptId)
            put("scriptName", scriptName)
            put("startMs", startMs)
            put("endMs", endMs)
            put("elapsedMs", (if (endMs > 0L) endMs else System.currentTimeMillis()) - startMs)
            put("dryRun", dryRun)
            put("triggeredBy", triggeredBy)
            put("attempts", attempts)
            put("lastPreview", lastPreview.take(300))
            put("outcome", outcome)
            put("detail", detail.take(500))
            put("running", outcome == "RUNNING")
        }

        fun toFullJson(): JSONObject = toSummaryJson().apply {
            val arr = JSONArray()
            synchronized(items) {
                // 完整保留最近 600 条明细，防止超长任务撑爆序列化
                items.takeLast(600).forEach { arr.put(it) }
            }
            put("items", arr)
        }
    }

    private class RunContext(
        val script: PilotScript,
        val run: ActiveRun,
        val vars: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        val lockedSteps: MutableSet<String> = Collections.synchronizedSet(mutableSetOf()),
        @Volatile var lastResponse: String = "",
    )

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "pilot-script-exec").apply { isDaemon = true }
    }
    private val active = ConcurrentHashMap<String, ActiveRun>()
    private val history = ConcurrentLinkedQueue<ActiveRun>()
    @Volatile private var persistDir: File? = null

    fun init(filesDir: File) {
        persistDir = File(filesDir, "rpcpilot").apply { mkdirs() }
        loadHistory()
    }

    private fun loadHistory() {
        val dir = persistDir ?: return
        runCatching {
            val f = File(dir, "runs_history.json")
            if (!f.exists()) return
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until minOf(arr.length(), 60)) {
                val o = arr.getJSONObject(i)
                val run = ActiveRun(
                    runId = o.optString("runId"), scriptId = o.optString("scriptId"),
                    scriptName = o.optString("scriptName"), startMs = o.optLong("startMs"),
                    dryRun = o.optBoolean("dryRun"), triggeredBy = o.optString("triggeredBy"),
                )
                run.attempts = o.optInt("attempts")
                run.lastPreview = o.optString("lastPreview")
                run.outcome = o.optString("outcome", "BUSINESS")
                run.detail = o.optString("detail")
                run.endMs = o.optLong("endMs")
                // 恢复完整步骤明细（旧版仅保存摘要导致 items 为空）
                val itemsArr = o.optJSONArray("items")
                if (itemsArr != null) {
                    for (j in 0 until itemsArr.length()) {
                        itemsArr.optJSONObject(j)?.let { run.items.add(it) }
                    }
                }
                history.add(run)
            }
        }
    }

    @Synchronized
    private fun saveHistory() {
        val dir = persistDir ?: return
        runCatching {
            val arr = JSONArray()
            // 完整持久化步骤明细（含请求与响应，单条字段截断防文件过大），重启后仍可查看执行详情
            history.toList().sortedByDescending { it.startMs }.take(60).forEach { r ->
                val o = r.toSummaryJson()
                val itemsArr = JSONArray()
                synchronized(r.items) {
                    r.items.takeLast(300).forEach { it ->
                        val copy = JSONObject()
                        copy.put("kind", it.optString("kind"))
                        copy.put("title", it.optString("title").take(200))
                        copy.put("ts", it.optLong("ts"))
                        copy.put("ms", it.optLong("ms"))
                        copy.put("note", it.optString("note").take(300))
                        copy.put("request", it.optString("request").take(3000))
                        copy.put("response", it.optString("response").take(3500))
                        itemsArr.put(copy)
                    }
                }
                o.put("items", itemsArr)
                arr.put(o)
            }
            val f = File(dir, "runs_history.tmp")
            val text = arr.toString()
            f.writeText(text, Charsets.UTF_8)
            val target = File(dir, "runs_history.json")
            target.delete()
            f.renameTo(target)
        }
    }

    @Synchronized
    fun clearRuns() {
        active.clear()
        history.clear()
        val dir = persistDir
        if (dir != null) runCatching { File(dir, "runs_history.json").delete() }
    }

    /** 删除单条执行记录（仅限已结束的记录；运行中的不允许删除），返回是否删除成功 */
    @Synchronized
    fun deleteRun(runId: String): Boolean {
        if (runId.isBlank()) return false
        val running = active[runId]
        if (running != null && running.outcome == "RUNNING") return false
        val removed = history.removeIf { it.runId == runId }
        if (removed) saveHistory()
        return removed
    }

    fun cancelRun(runId: String): Boolean {
        val r = active[runId] ?: return false
        r.cancelFlag.set(true)
        return true
    }

    fun runningCount(): Int = active.values.count { it.outcome == "RUNNING" }

    fun getRun(runId: String): ActiveRun? = active[runId] ?: history.firstOrNull { it.runId == runId }

    fun runsSnapshot(): JSONObject {
        val arr = JSONArray()
        val merged = (active.values + history).distinctBy { it.runId }.sortedByDescending { it.startMs }.take(60)
        merged.forEach { arr.put(it.toSummaryJson()) }
        return JSONObject().apply {
            put("runs", arr)
            put("runningCount", runningCount())
            put("serverNowMs", System.currentTimeMillis())
        }
    }

    fun startAsync(script: PilotScript, dryRunOverride: Boolean? = null, triggeredBy: String = "manual"): String {
        val run = ActiveRun(
            runId = UUID.randomUUID().toString(),
            scriptId = script.id, scriptName = script.name,
            startMs = System.currentTimeMillis(), dryRun = dryRunOverride ?: script.dryRun,
            triggeredBy = triggeredBy,
        )
        active[run.runId] = run
        executor.submit {
            try {
                executeInto(run, script.copy(dryRun = run.dryRun))
            } catch (t: Throwable) {
                run.outcome = "ERROR"
                run.detail = "脚本执行异常：${t.message}"
                run.endMs = System.currentTimeMillis()
            } finally {
                active.remove(run.runId)
                history.add(run)
                while (history.size > 60) history.poll()
                saveHistory()
            }
        }
        return run.runId
    }

    /** 同步执行单个步骤，返回响应与执行摘要（用于编辑器内“试跑此步”+ JSON 树点选） */
    fun testSingleStep(step: StepNode, scriptSuccessText: String = "\"success\":true"): JSONObject {
        val s = PilotScript(name = "单步试跑", steps = listOf(step), successText = scriptSuccessText)
        val run = ActiveRun(UUID.randomUUID().toString(), s.id, s.name, System.currentTimeMillis(), s.dryRun, "single_step")
        val ctx = RunContext(s, run)
        val t0 = System.currentTimeMillis()
        val r = execRpc(step, ctx, depth = 0)
        run.outcome = when (r) {
            FlowAction.TARGET_SUCCESS -> "SUCCESS"
            FlowAction.STOP_RUN -> "BUSINESS"
            else -> "DONE"
        }
        return JSONObject().apply {
            put("response", ctx.lastResponse)
            put("items", run.toFullJson().optJSONArray("items") ?: JSONArray())
            put("elapsedMs", System.currentTimeMillis() - t0)
            put("flow", r.name)
        }
    }

    private fun executeInto(run: ActiveRun, script: PilotScript) {
        val ctx = RunContext(script, run)
        addItem(run, JSONObject().apply {
            put("kind", "start")
            put("title", "开始执行${if (script.dryRun) "（演练模式）" else ""}")
            put("ts", run.startMs)
            put("note", "触发来源：${run.triggeredBy}")
        })
        val action = execList(script.steps, ctx, depth = 0)
        run.endMs = System.currentTimeMillis()
        if (run.outcome == "RUNNING") {
            when (action) {
                FlowAction.TARGET_SUCCESS -> { run.outcome = "SUCCESS"; run.detail = "已命中成功条件，流程结束" }
                FlowAction.STOP_RUN -> { run.outcome = "BUSINESS"; run.detail = run.detail.ifBlank { "命中终止条件，已停止执行" } }
                else -> {
                    run.outcome = if (run.cancelFlag.get()) "BUSINESS" else "BUSINESS"
                    run.detail = if (run.cancelFlag.get()) "已手动停止" else "流程执行完毕（未命中成功停止条件）"
                }
            }
        }
        addItem(run, JSONObject().apply {
            put("kind", "end")
            put("title", when (run.outcome) {
                "SUCCESS" -> "✓ 达成目标"
                "ERROR" -> "✕ 执行异常"
                else -> "● 业务未达成 / 流程结束"
            })
            put("ts", run.endMs)
            put("ms", run.endMs - run.startMs)
            put("note", run.detail)
        })
    }

    private fun execList(steps: List<StepNode>, ctx: RunContext, depth: Int): FlowAction {
        if (depth > 12) return FlowAction.STOP_RUN
        var i = 0
        while (i < steps.size) {
            if (ctx.run.cancelFlag.get()) return FlowAction.STOP_RUN
            val step = steps[i]
            val action = when (step.type) {
                "RPC" -> execRpc(step, ctx, depth)
                "DELAY" -> execDelay(step, ctx)
                "CONDITION" -> execCondition(step, ctx)
                "LOOP" -> execLoop(step, ctx, depth + 1)
                else -> {
                    addItem(ctx.run, JSONObject().apply {
                        put("kind", "note"); put("title", step.title); put("ts", System.currentTimeMillis()); put("note", "记录节点")
                    })
                    FlowAction.CONTINUE
                }
            }
            when (action) {
                FlowAction.SKIP_NEXT -> i += 2
                FlowAction.CONTINUE -> i += 1
                else -> return action
            }
        }
        return FlowAction.CONTINUE
    }

    private fun execDelay(step: StepNode, ctx: RunContext): FlowAction {
        val t0 = System.currentTimeMillis()
        val d = if (step.delayMaxMs > step.delayMs) (step.delayMs..step.delayMaxMs).random() else step.delayMs
        sleepInterruptible(ctx.run, d.coerceIn(0L, 60000L))
        addItem(ctx.run, JSONObject().apply {
            put("kind", "delay"); put("title", step.title.ifBlank { "延时" }); put("ts", t0)
            put("ms", System.currentTimeMillis() - t0); put("note", "延时 ${d}ms")
        })
        return FlowAction.CONTINUE
    }

    private fun execLoop(step: StepNode, ctx: RunContext, depth: Int): FlowAction {
        val t0 = System.currentTimeMillis()
        var count = 0
        addItem(ctx.run, JSONObject().apply {
            put("kind", "loop_start"); put("title", "循环块：${step.title}"); put("ts", t0)
            put("note", "间隔 ${step.loopIntervalMs}ms · 最长 ${step.loopMaxMs}ms · 最多 ${step.loopMaxCount} 次")
        })
        while (count < step.loopMaxCount.coerceAtLeast(1)) {
            if (ctx.run.cancelFlag.get()) return FlowAction.STOP_RUN
            if (System.currentTimeMillis() - t0 >= step.loopMaxMs && step.loopMaxMs > 0) break
            count++
            val a = execList(step.children, ctx, depth)
            when (a) {
                FlowAction.BREAK_LOOP, FlowAction.CONTINUE, FlowAction.SKIP_NEXT -> { }
                FlowAction.TARGET_SUCCESS, FlowAction.STOP_RUN -> return a
            }
            sleepInterruptible(ctx.run, step.loopIntervalMs.coerceAtLeast(10L))
        }
        addItem(ctx.run, JSONObject().apply {
            put("kind", "loop_end"); put("title", "循环块结束：${step.title}"); put("ts", System.currentTimeMillis())
            put("ms", System.currentTimeMillis() - t0); put("note", "实际循环 $count 轮")
        })
        return FlowAction.CONTINUE
    }

    private fun execCondition(step: StepNode, ctx: RunContext): FlowAction {
        val leftVal: String? = if (ctx.vars.containsKey(step.condLeft)) ctx.vars[step.condLeft]
        else if (step.condLeft == "response") ctx.lastResponse
        else resolvePath(ctx.lastResponse, step.condLeft)
        val right = interpolate(step.condRight, ctx)
        val ok = when (step.condOp) {
            "eq" -> leftVal == right
            "ne" -> leftVal != right
            "contains" -> leftVal?.contains(right) == true
            "notContains" -> leftVal?.contains(right) != true
            "exists" -> leftVal != null
            "gt" -> (leftVal?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY) > (right.toDoubleOrNull() ?: 0.0)
            "lt" -> (leftVal?.toDoubleOrNull() ?: Double.POSITIVE_INFINITY) < (right.toDoubleOrNull() ?: 0.0)
            else -> false
        }
        val nextAct = if (ok) step.condOnTrue else step.condOnFalse
        addItem(ctx.run, JSONObject().apply {
            put("kind", "condition"); put("title", step.title); put("ts", System.currentTimeMillis())
            put("note", "判定${if (ok) "成立" else "不成立"}（左值=${leftVal?.take(120)}）→ $nextAct")
        })
        return when (nextAct) {
            "BREAK_LOOP" -> FlowAction.BREAK_LOOP
            "STOP_RUN" -> FlowAction.STOP_RUN
            "SKIP_NEXT" -> FlowAction.SKIP_NEXT
            else -> FlowAction.CONTINUE
        }
    }

    private fun execRpc(step: StepNode, ctx: RunContext, depth: Int): FlowAction {
        val run = ctx.run
        if (step.lockOnSuccess && step.id in ctx.lockedSteps) {
            addItem(run, JSONObject().apply {
                put("kind", "rpc"); put("title", step.title); put("ts", System.currentTimeMillis())
                put("note", "已命中成功锁，跳过重复执行写步骤")
            })
            return FlowAction.CONTINUE
        }
        val method = interpolate(step.method, ctx)
        val data = interpolate(step.dataJson, ctx)
        if (method.isBlank()) {
            run.outcome = "ERROR"
            run.detail = "步骤 ${step.title} 接口名为空"
            return FlowAction.STOP_RUN
        }

        // Dry-Run 演练模式：拦截写请求
        if (run.dryRun && step.isWrite) {
            val fake = "{\"dryRun\":true,\"simulated\":\"write_blocked\",\"requestData\":$data}"
            ctx.lastResponse = fake
            applyExtract(step, fake, ctx)
            addItem(run, JSONObject().apply {
                put("kind", "rpc"); put("title", step.title + "（演练拦截）"); put("ts", System.currentTimeMillis())
                put("request", (method + "\n" + data).take(1200)); put("response", fake)
                put("note", "Dry-Run 演练：写请求未实际发送")
            })
            return if (step.lockOnSuccess) {
                ctx.lockedSteps.add(step.id)
                FlowAction.CONTINUE
            } else FlowAction.CONTINUE
        }

        val t0 = System.currentTimeMillis()
        var rounds = 0
        var lastRes = PilotRpcResult("", "未执行", 0L)
        val budgetEnd = if (step.repeatMaxMs > 0L) t0 + step.repeatMaxMs else 0L
        val maxRounds = if (step.repeatMaxMs > 0L) {
            minOf(5000, maxOf(step.loopMaxCount.takeIf { step.loopMaxCount > 100 } ?: 0, (step.repeatMaxMs / step.repeatIntervalMs.coerceAtLeast(20L)).toInt() * 3 + 50))
        } else 1

        do {
            if (run.cancelFlag.get()) return FlowAction.STOP_RUN
            rounds++
            run.attempts++
            val conc = step.concurrency.coerceIn(1, 5)
            val res = PilotRpcChannel.callConcurrent(
                method, data, step.timeoutMs, conc,
                isWinner = { r -> isSuccess(r, script = ctx.script, step = step, ctx = ctx) },
            )
            lastRes = res
            if (res.raw.isNotBlank()) ctx.lastResponse = res.raw
            run.lastPreview = (res.error ?: res.raw).take(200)

            applyExtract(step, res.raw, ctx)

            // 并发多次尝试的明细摘要记录（保留每次结果首 1500 字，历史列表已限长）
            addItem(run, JSONObject().apply {
                put("kind", "rpc")
                put("title", step.title + if (rounds > 1) " · 第 $rounds 轮" else "")
                put("ts", System.currentTimeMillis())
                put("ms", res.elapsedMs)
                put("request", (method + "\n" + data).take(1200))
                put("response", res.raw.take(1500))
                put("note", res.error ?: "并发 $conc 完成")
            })

            // 先判成功、再判终止：成功响应中常附带活动规则文本（含“限兑”等词），不能误杀
            if (res.hasResponse && isSuccess(res.raw, ctx.script, step, ctx)) {
                if (step.lockOnSuccess) ctx.lockedSteps.add(step.id)
                run.detail = "命中成功规则（第 $rounds 轮），已停止全部后续动作"
                run.outcome = "SUCCESS"
                return FlowAction.TARGET_SUCCESS
            }
            if (res.hasResponse && isStopped(res.raw, ctx.script)) {
                run.detail = "命中终止关键词（服务端返回已达限领/同类终态），停止重试"
                run.outcome = "BUSINESS"
                return FlowAction.STOP_RUN
            }

            if (budgetEnd <= 0L) break
            if (rounds >= maxRounds) break
            val remain = budgetEnd - System.currentTimeMillis()
            if (remain <= 0L) break
            val sleepMs = minOf(step.repeatIntervalMs.coerceAtLeast(10L), remain)
            sleepInterruptible(run, sleepMs)
        } while (budgetEnd <= 0L || System.currentTimeMillis() < budgetEnd)

        run.detail = if (step.repeatMaxMs > 0L) "单步重试窗口结束（共 $rounds 轮，未命中停止条件）" else "单步调用完成"
        return FlowAction.CONTINUE
    }

    private fun isStopped(raw: String, script: PilotScript): Boolean {
        if (raw.isBlank()) return false
        val u = unescape(raw)
        val list = script.stopKeywords.split(Regex("[,，、\\n]")).map { it.trim() }.filter { it.isNotEmpty() }
        return list.any { raw.contains(it) || u.contains(it) }
    }

    private fun isSuccess(raw: String, script: PilotScript, step: StepNode, ctx: RunContext): Boolean {
        if (raw.isBlank()) return false
        // 库存不足永远不算成功，避免外层包装 success:true 误判
        if (raw.contains("STOCK_INSUFFICIENT")) return false
        val sp = step.successPath.ifBlank { script.successPath }
        if (sp.isNotBlank()) {
            val v = resolvePath(raw, sp)
            val sv = step.successValue.ifBlank { script.successValue }
            if (v == null || v == "null" || v == "false") return false
            return sv.isBlank() || v.equals(sv, ignoreCase = true)
        }
        val pat = step.successText.ifBlank { script.successText }.trim()
        if (pat.isBlank()) return raw.contains("success") && !raw.contains("\"success\":false") && !raw.contains("\"success\": false")
        return matchesPattern(raw, pat)
    }

    private fun matchesPattern(raw: String, pat: String): Boolean {
        val u = unescape(raw)
        if (pat.startsWith("!")) return !(raw.contains(pat.drop(1)) || u.contains(pat.drop(1)))
        if (raw.contains(pat) || u.contains(pat)) return true
        // 支持用户友好的 key=value 简写
        if (pat.contains("=") && !pat.contains("\"")) {
            val k = pat.substringBefore("=").trim()
            val v = pat.substringAfter("=").trim()
            return u.contains("\"$k\":$v") || u.contains("\"$k\":\"$v\"") || u.contains("\"$k\": \"$v\"") || u.contains("\"$k\": \"$v\"")
        }
        return false
    }

    private fun unescape(s: String): String =
        s.replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\")

    private fun applyExtract(step: StepNode, raw: String, ctx: RunContext) {
        if (step.extractVars.isEmpty() || raw.isBlank()) return
        step.extractVars.forEach { (name, path) ->
            val v = resolvePath(raw, path)
            if (v != null) ctx.vars[name] = v
        }
    }

    /** 路径解析：支持点号与 [索引]，自动穿透字符串形式的嵌套 JSON（如 resultData） */
    fun resolvePath(raw: String, path: String): String? {
        var cur: Any? = parseMaybeJson(raw) ?: return null
        val clean = path.trim().removePrefix("$.").removePrefix("$")
        if (clean.isEmpty()) return cur.toString()
        val tokens = mutableListOf<String>()
        val regex = Regex("""([^.\[\]]+)|\[(\d+)\]""")
        regex.findAll(clean).forEach { m ->
            tokens.add(m.groupValues[1].ifBlank { m.groupValues[2] })
        }
        for (t in tokens) {
            cur = unwrapStringJson(cur)
            when (cur) {
                is JSONObject -> if (cur.has(t)) cur = cur.opt(t) else return null
                is JSONArray -> {
                    val idx = t.toIntOrNull() ?: return null
                    if (idx !in 0 until cur.length()) return null
                    cur = cur.opt(idx)
                }
                else -> return null
            }
        }
        cur = unwrapStringJson(cur)
        return when (cur) {
            null -> null
            JSONObject.NULL -> null
            is String -> cur
            else -> cur.toString()
        }
    }

    private fun parseMaybeJson(s: String): Any? {
        val t = s.trim()
        return try {
            if (t.startsWith("{")) JSONObject(t) else if (t.startsWith("[")) JSONArray(t) else null
        } catch (_: Throwable) { null }
    }

    private fun unwrapStringJson(v: Any?): Any? {
        if (v is String) {
            val t = v.trim()
            if (t.startsWith("{") || t.startsWith("[")) return parseMaybeJson(t) ?: v
        }
        return v
    }

    private fun interpolate(text: String, ctx: RunContext): String {
        val re = Regex("""\{\{\s*([a-zA-Z0-9_.\[\]]+)\s*\}\}""")
        return re.replace(text) { m ->
            val key = m.groupValues[1]
            when {
                key == "now" -> System.currentTimeMillis().toString()
                ctx.vars.containsKey(key) -> ctx.vars[key] ?: ""
                else -> resolvePath(ctx.lastResponse, key) ?: ""
            }
        }
    }

    private fun sleepInterruptible(run: ActiveRun, ms: Long) {
        if (ms <= 0L) return
        var remain = ms
        while (remain > 0L && !run.cancelFlag.get()) {
            val step = minOf(remain, 200L)
            try { Thread.sleep(step) } catch (_: InterruptedException) { return }
            remain -= step
        }
    }

    // 独立的「脚本执行日志」流水（与运行报告分开，便于日志模块统一查看/分享/导出）
    private val scriptLogs = Collections.synchronizedList(mutableListOf<JSONObject>())
    private var scriptLogSeq = 1L

    private fun pushScriptLog(run: ActiveRun, level: String, title: String, note: String, req: String?, resp: String?) {
        val item = JSONObject().apply {
            put("id", scriptLogSeq++)
            put("ts", System.currentTimeMillis())
            put("time", io.github.rpcpilot.model.PilotTime.formatMs(System.currentTimeMillis()).substring(11))
            put("runId", run.runId)
            put("level", level)
            put("tag", run.scriptName)
            put("title", title)
            put("message", note)
            if (!req.isNullOrEmpty()) put("request", req.take(4000))
            if (!resp.isNullOrEmpty()) put("response", resp.take(5000))
        }
        scriptLogs.add(item)
        synchronized(scriptLogs) {
            while (scriptLogs.size > 3000) scriptLogs.removeAt(0)
        }
    }

    fun queryScriptLogs(): JSONObject {
        val arr = JSONArray()
        synchronized(scriptLogs) { scriptLogs.forEach { arr.put(it) } }
        return JSONObject().put("items", arr)
    }

    fun exportScriptLogs(): String = queryScriptLogs().toString(2)

    fun clearScriptLogs() { synchronized(scriptLogs) { scriptLogs.clear() } }

    private fun addItem(run: ActiveRun, obj: JSONObject) {
        run.items.add(obj)
        if (run.items.size > 1200) run.items.removeAt(0)
        if (obj.optString("kind") == "rpc" || obj.optString("kind") == "end" || obj.optString("kind") == "condition") {
            val lvl = when {
                obj.optString("response").contains("\"success\":false") -> "WARN"
                obj.optString("kind") == "end" -> if (run.outcome == "SUCCESS") "INFO" else if (run.outcome == "ERROR") "ERROR" else "WARN"
                else -> "INFO"
            }
            pushScriptLog(run, lvl, obj.optString("title"), obj.optString("note"), obj.optString("request", ""), obj.optString("response", ""))
        }
    }
}
