package io.github.rpcpilot.hook

import android.app.Application
import android.content.Context
import android.os.Process
import android.util.Log
import io.github.rpcpilot.core.CaptureHooks
import io.github.rpcpilot.core.CaptureStore
import io.github.rpcpilot.core.PilotBridgeServer
import io.github.rpcpilot.core.PilotRpcChannel
import io.github.rpcpilot.core.PilotScheduler
import io.github.rpcpilot.core.ScriptEngine
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全新独立 LSPosed (libxposed API 102) 入口。
 * 独立模块入口，目标应用内只启动抓包、独立 RPC 桥、脚本引擎与调度器。
 */
class PilotHookEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "PilotHookEntry loaded api=$apiVersion framework=$frameworkName")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != TARGET_PKG) return
        val processName = param.applicationInfo.processName ?: return
        val cl = param.classLoader ?: return
        val actualProcessName = runCatching { Application.getProcessName() }.getOrNull()
            ?: runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ') }.getOrDefault(processName)
        val isMainProcess = actualProcessName == TARGET_PKG

        Log.i(TAG, "onPackageReady appInfo.processName=$processName actual=$actualProcessName isMain=$isMainProcess")
        CaptureHooks.installHooks(this, cl) { context ->
            bootstrapContext(context, cl, actualProcessName, isMainProcess)
        }
        // 如果 Application.attach 早于回调或者已经拿到 Application，立即兜底初始化
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null) as? Application
            if (app != null) {
                bootstrapContext(app.applicationContext ?: app, cl, actualProcessName, isMainProcess)
            }
        }
    }

    private fun bootstrapContext(context: Context, cl: ClassLoader, processName: String, isMainProcess: Boolean) {
        if (!contextBooted.compareAndSet(false, true)) return
        val userId = Process.myUid() / 100000
        val mainPort = 18900 + userId
        PilotRpcChannel.init(context, cl)

        if (isMainProcess) {
            io.github.rpcpilot.core.RuntimeLog.init(context.filesDir)
            io.github.rpcpilot.core.CaptureStore.initStorage(context.filesDir)
            io.github.rpcpilot.core.RuntimeLog.add("LOAD", "INFO", "模块已加载到目标应用进程，PID=${Process.myPid()}")
            ScriptEngine.init(context.filesDir)
            PilotScheduler.init(context)
            ensureServerRunning(mainPort, context)
            // 服务看门狗：每 5 秒实测端口可连接性，异常关闭或被回收时自动重启
            Thread({
                while (true) {
                    try {
                        Thread.sleep(5000L)
                        if (!isPortAccepting(mainPort)) {
                            Log.w(TAG, "看门狗检测到端口 $mainPort 不可连接，正在自动重启服务")
                            synchronized(serverLock) {
                                runCatching { serverRef?.stop() }
                                serverRef = null
                            }
                            ensureServerRunning(mainPort, context)
                        }
                    } catch (_: Throwable) {
                        try { Thread.sleep(3000L) } catch (_: InterruptedException) { break }
                    }
                }
            }, "pilot-server-watchdog").apply { isDaemon = true }.start()
            PilotRpcChannel.workerPool.submit {
                val ok = PilotRpcChannel.ensureBridgeReady(20000L)
                io.github.rpcpilot.core.RuntimeLog.add("BRIDGE", if (ok) "INFO" else "WARN", if (ok) "原生 RPC 桥初始化完成" else "RPC 桥初始化未完成", PilotRpcChannel.lastError())
                Log.i(TAG, "RPC 桥预热结果: $ok (${PilotRpcChannel.lastError()})")
            }
        } else {
            // 子进程抓包：本地环形缓冲 + 后台批量上报到主空间/本分身的回环汇总端口
            startChildCaptureUploader(mainPort, processName)
        }
    }

    private fun startChildCaptureUploader(mainPort: Int, processName: String) {
        Thread({
            var cursor = 0L
            while (true) {
                try {
                    Thread.sleep(900L)
                    val data = CaptureStore.query(cursor, null)
                    val arr = data.optJSONArray("items") ?: continue
                    val sendArr = org.json.JSONArray()
                    var maxId = cursor
                    for (i in 0 until arr.length()) {
                        val it = arr.getJSONObject(i)
                        // 只上报已返回响应或超过 4 秒的记录，保证一对一到完整条目
                        if (it.optLong("id") > cursor && (it.optString("status") != "pending" || System.currentTimeMillis() - it.optLong("timeMs") > 4000L)) {
                            sendArr.put(it)
                            if (it.optLong("id") > maxId) maxId = it.optLong("id")
                        }
                    }
                    if (sendArr.length() > 0) {
                        postJson("http://127.0.0.1:$mainPort/captureIngest", JSONObject().put("items", sendArr).toString())
                        cursor = maxId
                    }
                } catch (_: Throwable) {
                    try { Thread.sleep(2000L) } catch (_: InterruptedException) { break }
                }
            }
        }, "pilot-child-upload-$processName").apply { isDaemon = true }.start()
    }

    private fun postJson(urlStr: String, body: String) {
        runCatching {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 700
            conn.readTimeout = 700
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "PilotHookEntry"
        private const val TARGET_PKG = "com.eg.android.AlipayGphone"
        private val contextBooted = AtomicBoolean(false)
        private val serverLock = Any()

        // 静态强引用持有服务实例，防止局部变量被 GC 回收导致 ServerSocket 关闭（“连接一会儿就断”的根因）
        @Volatile private var serverRef: PilotBridgeServer? = null

        private fun ensureServerRunning(port: Int, context: Context) {
            synchronized(serverLock) {
                if (serverRef?.isRunning == true && isPortAccepting(port)) return
                runCatching { serverRef?.stop() }
                serverRef = null
                runCatching {
                    val s = PilotBridgeServer(port, context.applicationContext ?: context)
                    s.start()
                    serverRef = s // 必须存入静态字段长期持有
                    Log.i(TAG, "PilotBridgeServer 已启动并静态持有: http://127.0.0.1:$port (pid=${Process.myPid()})")
                }.onFailure { Log.e(TAG, "本地服务启动失败: ${it.message}") }
            }
        }

        private fun isPortAccepting(port: Int): Boolean = runCatching {
            java.net.Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress("127.0.0.1", port), 400)
                true
            }
        }.getOrDefault(false)
    }
}
