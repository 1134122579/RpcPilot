package io.github.rpcpilot.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

object HookClient {
    fun portFor(userId: Int): Int = 18900 + userId

    fun get(port: Int, path: String, timeoutMs: Int = 1500): String? = request("GET", port, path, null, timeoutMs)
    fun post(port: Int, path: String, body: String, timeoutMs: Int = 5000): String? = request("POST", port, path, body, timeoutMs)

    private fun request(method: String, port: Int, path: String, body: String?, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Connection", "close")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code != 200) {
                runCatching { conn.errorStream?.close() }
                return null
            }
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}

object PilotRootRunner {
    fun runSu(cmd: String, timeoutMs: Long = 12000L): Pair<Boolean, String> {
        var p: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true)
            val proc = pb.start()
            p = proc
            // 立即关闭标准输入，防止 su / shell 等待 stdin 导致永久阻塞
            runCatching { proc.outputStream.close() }
            val out = ByteArrayOutputStream()
            val reader = Thread {
                try { proc.inputStream.use { it.copyTo(out) } } catch (_: Throwable) { }
            }.apply { isDaemon = true }
            reader.start()
            val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.inputStream.close() }
                return false to "命令执行超时"
            }
            reader.join(1500L)
            runCatching { proc.inputStream.close() }
            (proc.exitValue() == 0) to out.toString(Charsets.UTF_8).trim()
        } catch (t: Throwable) {
            runCatching { p?.destroyForcibly() }
            false to (t.message ?: "su 执行失败")
        }
    }

    fun hasRoot(): Boolean {
        val (ok, out) = runSu("id", 4000L)
        return ok && out.contains("uid=0")
    }

    fun setupWhitelists(selfPackage: String): String {
        val cmd = """
            appops set $selfPackage SCHEDULE_EXACT_ALARM allow 2>/dev/null
            dumpsys deviceidle whitelist +$selfPackage
            dumpsys deviceidle whitelist +com.eg.android.AlipayGphone
            cmd appops set com.eg.android.AlipayGphone RUN_IN_BACKGROUND allow 2>/dev/null
            cmd appops set com.eg.android.AlipayGphone WAKE_LOCK allow 2>/dev/null
            echo DONE
        """.trimIndent()
        val (ok, out) = runSu(cmd, 15000L)
        return if (ok && out.contains("DONE")) "白名单与权限已写入" else "部分配置未生效: ${out.take(120)}"
    }

    /** 在目标用户空间后台拉起目标应用（避开 LAUNCHER 类别触发的一加分身选择弹窗） */
    fun wakeAlipayInSpace(userId: Int): String {
        val cmds = """
            input keyevent 224
            wm dismiss-keyguard 2>/dev/null
            appops set com.eg.android.AlipayGphone RUN_IN_BACKGROUND allow 2>/dev/null
            dumpsys deviceidle whitelist +com.eg.android.AlipayGphone
            am start --user $userId -a android.intent.action.VIEW -d 'alipays://platformapi/startapp?appId=20000001'
        """.trimIndent()
        val (ok, out) = runSu(cmds, 15000L)
        return if (ok) "已发送目标空间(U$userId)唤醒指令" else "Root 拉起失败: ${out.take(120)}"
    }
}

object PilotKeepAlive {
    private const val PREFS = "rpcpilot_ui"
    private const val ACTION_PREWAKE = "io.github.rpcpilot.app.PREWAKE"
    const val ACTION_KEEPALIVE = "io.github.rpcpilot.app.KEEPALIVE"

    fun isKeepAliveEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("keepalive_enabled", true)

    fun setKeepAliveEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("keepalive_enabled", enabled).apply()
        if (!enabled) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(context, 9001, Intent(context, PilotPreWakeReceiver::class.java).setAction(ACTION_KEEPALIVE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.cancel(pi)
        } else schedulePeriodicKeepAlive(context)
    }

    /** 每 3 分钟后台巡检主空间目标应用回环端口，不在则 Root 拉起；无需目标应用保持前台 */
    fun schedulePeriodicKeepAlive(context: Context) {
        if (!isKeepAliveEnabled(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(context, 9001, Intent(context, PilotPreWakeReceiver::class.java).setAction(ACTION_KEEPALIVE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching { am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + 180_000L, 180_000L, pi) }
    }

    fun cachedScripts(context: Context, userId: Int): List<io.github.rpcpilot.model.PilotScript> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val s = prefs.getString("cache_scripts_$userId", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            val list = mutableListOf<io.github.rpcpilot.model.PilotScript>()
            for (i in 0 until arr.length()) list.add(io.github.rpcpilot.model.PilotScript.fromJson(arr.getJSONObject(i)))
            list
        }.getOrDefault(emptyList())
    }

    fun cacheScripts(context: Context, userId: Int, list: List<io.github.rpcpilot.model.PilotScript>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("cache_scripts_$userId", arr.toString()).apply()
    }

    /** 根据缓存的启用脚本，为某空间安排下一次提前保活闹钟（至少提前 15 秒，给 Root 拉活留足时间） */
    @Synchronized
    fun scheduleNextPreWake(context: Context, userId: Int) {
        val scripts = cachedScripts(context, userId).filter { it.enabled }
        val now = System.currentTimeMillis()
        val nextTrigger = scripts.mapNotNull { io.github.rpcpilot.core.CronUtil.nextTrigger(it.schedule, now) }.minOrNull()
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            context, 7000 + userId,
            Intent(context, PilotPreWakeReceiver::class.java).setAction(ACTION_PREWAKE).putExtra("targetUserId", userId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (nextTrigger == null) {
            am.cancel(pi)
            return
        }
        // 提前量：max(业务预热秒数, 15秒安全拉起窗口)
        val leadMs = 20000L
        val wakeAt = (nextTrigger - leadMs).coerceAtLeast(now + 3000L)
        runCatching {
            try { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wakeAt, pi) }
            catch (_: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wakeAt, pi) }
        }
    }

    /** 阻塞型后台执行：检查回环服务是否存活，不在则通过 Root 唤醒并等待 RPC 桥就绪 */
    fun ensureOnline(context: Context, userId: Int, waitMs: Long = 12000L): Boolean {
        val port = HookClient.portFor(userId)
        HookClient.get(port, "/status", 700)?.let { return true }
        PilotRootRunner.wakeAlipayInSpace(userId)
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(600L) } catch (_: InterruptedException) { break }
            if (HookClient.get(port, "/status", 700) != null) {
                // 进程起来了再给它一点时间完成模块初始化，若已有 scripts 则顺便同步一次
                syncCachedScriptsToSpace(context, userId)
                return true
            }
        }
        return false
    }

    fun syncCachedScriptsToSpace(context: Context, userId: Int) {
        val scripts = cachedScripts(context, userId)
        if (scripts.isEmpty()) return
        val arr = JSONArray()
        scripts.forEach { arr.put(it.toJson()) }
        HookClient.post(HookClient.portFor(userId), "/syncScripts", JSONObject().put("scripts", arr).toString(), 3000)
    }
}

class PilotPreWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val isPeriodic = intent.action == PilotKeepAlive.ACTION_KEEPALIVE
        val userId = intent.getIntExtra("targetUserId", 0)
        if (isPeriodic && !PilotKeepAlive.isKeepAliveEnabled(context)) return
        val pendingResult = goAsync()
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rpcpilot:preattend")
        runCatching { wl.setReferenceCounted(false); wl.acquire(60_000L) }
        Thread {
            try {
                if (isPeriodic) {
                    // 巡检：端口不通才拉起，且只拉一次不等待过长
                    if (HookClient.get(HookClient.portFor(0), "/status", 800) == null) {
                        PilotKeepAlive.ensureOnline(context, 0, 10000L)
                    }
                    PilotKeepAlive.scheduleNextPreWake(context, 0)
                } else {
                    PilotKeepAlive.ensureOnline(context, userId, 14000L)
                    PilotKeepAlive.scheduleNextPreWake(context, userId)
                }
            } finally {
                runCatching { wl.release() }
                pendingResult.finish()
            }
        }.start()
    }
}
