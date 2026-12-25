package io.github.rpcpilot.core

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.Process
import android.util.Log
import io.github.rpcpilot.model.PilotScript
import io.github.rpcpilot.model.ScheduleRule
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport

/**
 * 运行在目标空间目标应用进程内的定时与定点触发调度器。
 * - 计划持久化在本空间目标应用内部私有目录（天然按 Android user 隔离）
 * - BURST 模式：提前预热 Alarm 唤醒 CPU 并加 WakeLock，进程内纳秒级倒计时到点后毫秒级触发；
 *   同时注册到点 Alarm 兜底，配合 triggerAtMs 去重防止重复执行。
 */
object PilotScheduler {
    private const val TAG = "PilotScheduler"
    private const val ACTION_INTERNAL = "io.github.rpcpilot.app.INTERNAL_SCHEDULE_ALARM"
    private const val CHANNEL_ID = "pilot_schedule"

    private val ioExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "pilot-sched-io").apply { isDaemon = true }
    }
    private val scripts = ConcurrentHashMap<String, PilotScript>()
    private val lastFiredTrigger = ConcurrentHashMap<String, Long>()
    private val lastFireInfo = ConcurrentHashMap<String, JSONObject>()
    @Volatile private var appContext: Context? = null
    @Volatile private var timeOffsetMs: Long = 0L
    @Volatile private var receiverRegistered = false

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        loadFromDisk()
        registerReceiverIfNeeded(context)
        createNotificationChannel(context)
        // 延迟重挂所有定时（等 AlarmManager 可用）
        ioExecutor.submit { runCatching { rearmAll() } }
    }

    fun getServerTimeOffset(): Long = timeOffsetMs

    fun allScripts(): List<PilotScript> = scripts.values.sortedByDescending { it.schedule.mode == "BURST" }

    fun syncScriptsFromJson(arr: JSONArray): Int {
        scripts.clear()
        for (i in 0 until arr.length()) {
            val s = PilotScript.fromJson(arr.getJSONObject(i))
            scripts[s.id] = s
        }
        saveToDisk()
        rearmAll()
        return scripts.size
    }

    fun toggleScript(scriptId: String, enabled: Boolean): Boolean {
        val old = scripts[scriptId] ?: return false
        scripts[scriptId] = old.copy(enabled = enabled)
        saveToDisk()
        rearmAll()
        return true
    }

    fun deleteScript(scriptId: String) {
        scripts.remove(scriptId)
        saveToDisk()
        rearmAll()
    }

    fun scheduleTestWake(scriptId: String): Long {
        val ctx = appContext ?: return 0L
        val triggerAt = System.currentTimeMillis() + 60000L
        val pi = buildAlarmPi(ctx, requestCode = ("test$scriptId").hashCode(), kind = "TEST", scriptId = scriptId, triggerAtMs = triggerAt)
        setExact(ctx, triggerAt, pi)
        return triggerAt
    }

    private fun file(): File? = appContext?.let { File(it.filesDir, "rpcpilot/scripts.json") }

    private fun saveToDisk() {
        val f = file() ?: return
        runCatching {
            val arr = JSONArray()
            scripts.values.forEach { arr.put(it.toJson()) }
            val tmp = File(f.parentFile, "scripts.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }

    private fun loadFromDisk() {
        val f = file() ?: return
        runCatching {
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val s = PilotScript.fromJson(arr.getJSONObject(i))
                    scripts[s.id] = s
                }
            }
            // 旧版默认脚本名称脱敏迁移：旧名 -> “示例直达提交”
            var renamed = false
            scripts.values.toList().forEach { s ->
                if (s.name == LEGACY_SCRIPT_NAME) {
                    scripts[s.id] = s.copy(
                        name = DEFAULT_SCRIPT_NAME,
                        steps = s.steps.map { st -> if (st.title.contains("迪士尼")) st.copy(title = "示例直达提交（无前置校验）") else st },
                    )
                    renamed = true
                }
            }
            if (renamed) saveToDisk()
            // 旧版默认脚本把“持续窗口”写成了 20000ms；按需求迁移为默认 0（单次提交）
            var migrated = false
            scripts.values.filter { it.name == DEFAULT_SCRIPT_NAME }.forEach { s ->
                val st = s.steps.firstOrNull()
                if (st != null && st.repeatMaxMs == 20000L && st.repeatIntervalMs == 120L && st.concurrency == 1) {
                    scripts[s.id] = s.copy(steps = s.steps.mapIndexed { i, x -> if (i == 0) x.copy(repeatMaxMs = 0L) else x })
                    migrated = true
                }
            }
            if (migrated) saveToDisk()
            // 清理历史遗留的空模板脚本（单步 RPC 且 bizCode 为空，永远无法成功，属于早期版本误创建）
            val junk = scripts.values.filter { s ->
                (s.steps.size == 1 && s.steps[0].type == "RPC" && s.steps[0].dataJson.contains("\"bizCode\":\"\"")) ||
                    (s.name == "apshopcenter" && s.steps.size == 1 && s.steps[0].method.endsWith("apshopcenter"))
            }.map { it.id }
            if (junk.isNotEmpty()) {
                junk.forEach { scripts.remove(it) }
                saveToDisk()
            }
            // 首次启动或升级后自动补入默认直达提交脚本（保留用户已有脚本）
            if (scripts.values.none { it.name == DEFAULT_SCRIPT_NAME }) {
                val def = defaultScript()
                scripts[def.id] = def
                saveToDisk()
            }
        }.onFailure { Log.w(TAG, "读取脚本失败: ${it.message}") }
    }

    private const val DEFAULT_SCRIPT_NAME = "示例直达提交"
    private const val LEGACY_SCRIPT_NAME = "迪士尼券·直接兑换"

    private fun defaultScript(): PilotScript {
        val bizJson = """{"tr":"alipay.apshopcenter.promotion.publishHaitunByActivityId","bizCode":"publish","params":{"activityId":"202610281100000000629088000000005275","scene":"GLOBAL_PASS","extInfo":{"backgroundImageUrl":"https://gw.alipayobjects.com/zos/imaspmng/DvuxqqstaIwLFhOLSuXJ.png","prizeSourceDesc":"迪士尼5折券","jumpUrl":"alipays://platformapi/startapp?appId=2060090000363632&url=https%3A%2F%2Fac.alipay.com%2Fpage%2Fvoyager%2Fticket%2Fticket-detail.html%3Fid%3D1039000000002024082900072616%26type%3DTICKET_POI%26%26caprMode%3Dsync&appClearTop=false&startMultApp=YES","prizeImageUrl":"https://gw.alipayobjects.com/zos/imaspmng/KwxtxyEUCSawmkjBIKdZ.png"},"envInfo":{"appVersion":"12.12.60.8100","osType":"Android","latitude":"31.245533","longitude":"121.670235"},"latitude":"31.245533","longitude":"121.670235"}}"""
        val step = io.github.rpcpilot.model.StepNode(
            title = "示例直达提交（无前置校验）",
            method = "com.alipay.overseatwa.common.tr.apshopcenter",
            dataJson = bizJson,
            concurrency = 1,
            repeatMaxMs = 0L, // 持续窗口默认 0：单次提交
            repeatIntervalMs = 120L,
            lockOnSuccess = true,
            isWrite = true,
            successPath = "promotion.vouchers[0].actionUrl",
            successValue = "",
        )
        return PilotScript(
            name = DEFAULT_SCRIPT_NAME,
            enabled = true,
            successText = "actionUrl",
            successPath = "promotion.vouchers[0].actionUrl",
            successValue = "",
            stopKeywords = "已达,限兑,同一用户,同一终端,活动已结束,未实名,实名不符",
            schedule = ScheduleRule(mode = "BURST", timeOfDay = "10:00:00.000", businessPreheat = false),
            steps = listOf(step),
        )
    }

    private fun registerReceiverIfNeeded(ctx: Context) {
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            val filter = IntentFilter(ACTION_INTERNAL)
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val sid = intent?.getStringExtra("scriptId") ?: return
                    val type = intent.getStringExtra("kind") ?: "FIRE"
                    val triggerAt = intent.getLongExtra("triggerAtMs", 0L)
                    when (type) {
                        "PREHEAT" -> handlePreheat(sid, triggerAt)
                        "TEST" -> {
                            val delay = System.currentTimeMillis() - triggerAt
                            sendNotify(ctx ?: return, "定时唤醒演练完成", "计划时间准时触发（实际偏差 ${delay}ms），进程与闹钟工作正常")
                            lastFireInfo[sid] = JSONObject().put("lastTriggerMs", triggerAt).put("lastDelayMs", delay).put("note", "唤醒演练成功")
                        }
                        else -> handleFire(sid, triggerAt, bypassDedupe = false)
                    }
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(r, filter)
            }
            receiverRegistered = true
        }
    }

    private fun rearmAll() {
        val ctx = appContext ?: return
        // 先清空旧版本挂的所有 PendingIntent（通过额外标记避免与系统其它闹钟冲突）
        scripts.values.forEach { s ->
            val rcs = listOf(
                reqCode(s.id, "PREHEAT"), reqCode(s.id, "FIRE")
            )
            rcs.forEach { rc ->
                cancelAlarm(ctx, rc)
            }
        }
        val now = System.currentTimeMillis()
        for (s in scripts.values) {
            if (!s.enabled) continue
            val next = CronUtil.nextTrigger(s.schedule, now) ?: continue
            // BURST/定点模式：预热提前 Alarm 唤醒并预热，进程内纳秒倒计时点火
            if (s.schedule.mode == "BURST") {
                val preAt = next - (s.schedule.preheatSec.coerceIn(1, 120) * 1000L)
                if (preAt > now) {
                    setExact(ctx, preAt, buildAlarmPi(ctx, reqCode(s.id, "PREHEAT"), "PREHEAT", s.id, next))
                }
            }
            // 兜底点火 Alarm
            setExact(ctx, next, buildAlarmPi(ctx, reqCode(s.id, "FIRE"), "FIRE", s.id, next))
        }
    }

    private fun reqCode(scriptId: String, kind: String): Int = (scriptId + kind).hashCode()

    private fun buildAlarmPi(ctx: Context, requestCode: Int, kind: String, scriptId: String, triggerAtMs: Long): PendingIntent {
        val intent = Intent(ACTION_INTERNAL).apply {
            setPackage(ctx.packageName)
            putExtra("scriptId", scriptId)
            putExtra("kind", kind)
            putExtra("triggerAtMs", triggerAtMs)
        }
        return PendingIntent.getBroadcast(ctx, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun cancelAlarm(ctx: Context, requestCode: Int) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(ACTION_INTERNAL).setPackage(ctx.packageName)
            val pi = PendingIntent.getBroadcast(ctx, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.cancel(pi)
        }
    }

    private fun setExact(ctx: Context, triggerAtMs: Long, pi: PendingIntent) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }

    private fun handlePreheat(scriptId: String, triggerAtMs: Long) {
        val s = scripts[scriptId] ?: return
        ioExecutor.submit {
            // 拿 90 秒 CPU 唤醒锁，保证预热到准点执行期间 CPU 不休眠
            val ctx = appContext ?: return@submit
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rpcpilot:burst_preheat")
            runCatching { wl.setReferenceCounted(false); wl.acquire(90_000L) }

            val bridgeOk = PilotRpcChannel.ensureBridgeReady(15000L)
            if (s.schedule.businessPreheat) {
                val preStep = s.steps.firstOrNull { it.type == "RPC" }
                if (preStep != null) {
                    PilotRpcChannel.callOnce(preStep.method, preStep.dataJson, 4000L)
                }
            }
            // 进程内纳秒级精准倒计时到触发时刻，自动消除第二次 Alarm 唤醒抖动
            val now = System.currentTimeMillis()
            val remainMs = triggerAtMs - now
            if (bridgeOk && remainMs in -1500L..120_000L) {
                lastFiredTrigger[scriptId] = triggerAtMs
                sleepPreciseUntil(triggerAtMs)
                val actualStart = System.currentTimeMillis()
                val leadOrDelay = actualStart - triggerAtMs
                RuntimeLog.add("TIMER", "INFO", "定点任务「${s.name}」准点触发（偏差 ${leadOrDelay}ms）")
                ScriptEngine.startAsync(s, triggeredBy = "scheduled(lead/delay=${leadOrDelay}ms)")
                lastFireInfo[scriptId] = JSONObject().put("lastTriggerMs", triggerAtMs).put("lastDelayMs", leadOrDelay).put("note", "预热准点触发")
                rearmLater()
            }
            // 若桥未就绪则不在这里触发，交由兜底 FIRE Alarm 尝试恢复
        }
    }

    private fun handleFire(scriptId: String, triggerAtMs: Long, bypassDedupe: Boolean) {
        val s = scripts[scriptId] ?: return
        val prev = lastFiredTrigger[scriptId]
        if (!bypassDedupe && prev == triggerAtMs) return
        lastFiredTrigger[scriptId] = triggerAtMs
        ioExecutor.submit {
            val ctx = appContext ?: return@submit
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rpcpilot:burst_fire")
            runCatching { wl.setReferenceCounted(false); wl.acquire(60_000L) }
            val bridgeOk = PilotRpcChannel.ensureBridgeReady(12000L)
            if (!bridgeOk) {
                Log.w(TAG, "兜底触发时 RPC 桥未就绪：${PilotRpcChannel.lastError()}")
                lastFireInfo[scriptId] = JSONObject().put("lastTriggerMs", triggerAtMs).put("note", "桥未就绪，触发失败")
                sendNotify(ctx, "定点任务未执行", "目标应用 RPC 桥未就绪（${PilotRpcChannel.lastError()}），建议检查后台保活")
                return@submit
            }
            val delay = System.currentTimeMillis() - triggerAtMs
            RuntimeLog.add("TIMER", "INFO", "定时任务「${s.name}」兜底触发（偏差 ${delay}ms）")
            ScriptEngine.startAsync(s, triggeredBy = "scheduled_fallback(delay=${delay}ms)")
            lastFireInfo[scriptId] = JSONObject().put("lastTriggerMs", triggerAtMs).put("lastDelayMs", delay).put("note", "兜底 Alarm 触发")
            sendNotify(ctx, "已触发：${s.name}", "RPC 桥已就绪并启动执行（触发偏差 ${delay}ms）")
            rearmLater()
        }
    }

    private fun rearmLater() {
        ioExecutor.submit {
            Thread.sleep(8000L)
            rearmAll()
        }
    }

    private fun sleepPreciseUntil(targetMs: Long) {
        var now = System.currentTimeMillis()
        while (now < targetMs) {
            val remain = targetMs - now
            if (remain > 120L) {
                LockSupport.parkNanos((remain - 60L) * 1_000_000L)
            } else if (remain > 2L) {
                LockSupport.parkNanos((remain - 1L) * 1_000_000L)
            } else {
                Thread.onSpinWait()
            }
            now = System.currentTimeMillis()
        }
    }

    private fun createNotificationChannel(ctx: Context) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "脚本定时任务提醒", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
    }

    fun sendNotify(ctx: Context, title: String, text: String) {
        runCatching {
            val n: Notification = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text.take(120))
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        }
    }

    fun nextTriggersJson(): JSONArray {
        val arr = JSONArray()
        val now = System.currentTimeMillis()
        allScripts().forEach { s ->
            val next = if (s.enabled) CronUtil.nextTrigger(s.schedule, now) else null
            arr.put(JSONObject().apply {
                put("scriptId", s.id)
                put("name", s.name)
                put("enabled", s.enabled)
                put("nextMs", next ?: 0L)
                put("nextText", next?.let { io.github.rpcpilot.model.PilotTime.formatMs(it) } ?: "未排期")
                put("desc", s.schedule.describe())
                put("lastFire", lastFireInfo[s.id] ?: JSONObject.NULL)
            })
        }
        return arr
    }
}
