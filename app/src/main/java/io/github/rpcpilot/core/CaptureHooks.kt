package io.github.rpcpilot.core

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 纯 RPC 抓包 Hook（仅 ARIVER RpcBridgeExtension 及其回调，不挂载 MTOP / JSAPI / HTTP）。
 */
object CaptureHooks {
    private const val TAG = "PilotCaptureHooks"
    @Volatile var appContext: Context? = null
    @Volatile private var booted = false
    private val hooksState = ConcurrentHashMapSafe()

    fun installHooks(module: XposedModule, cl: ClassLoader, onContextReady: (Context) -> Unit) {
        if (!booted) {
            booted = true
            currentApplication()?.let { app -> appContext = app.applicationContext ?: app }
            runCatching {
                val attach = Application::class.java.getDeclaredMethod("attach", Context::class.java)
                attach.isAccessible = true
                module.hook(attach).intercept { chain ->
                    val r = chain.proceed()
                    val ctx = (chain.args.getOrNull(0) as? Context) ?: chain.getThisObject() as? Context
                    if (ctx != null && appContext == null) {
                        appContext = ctx.applicationContext ?: ctx
                        onContextReady(ctx.applicationContext ?: ctx)
                    }
                    r
                }
                hooksState["contextHook"] = true
            }.onFailure { Log.w(TAG, "attach hook failed: ${it.message}") }

            installAriver(module, cl)
            RuntimeLog.add("HOOK", "INFO", "RPC 抓包 Hook 安装结果：ARIVER=" + (hooksState["ariver"] == true) + "，响应回调=" + (hooksState["ariverResp"] == true))
        }
        val appNow = currentApplication()
        if (appNow != null && appContext == null) {
            appContext = appNow.applicationContext ?: appNow
            onContextReady(appContext!!)
        }
    }

    fun stateMap(): Map<String, Boolean> = hooksState

    private fun ConcurrentHashMapSafe(): java.util.concurrent.ConcurrentHashMap<String, Boolean> = java.util.concurrent.ConcurrentHashMap()

    private fun currentApplication(): Application? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        at.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null) as? Application
    }.getOrNull()

    private fun installAriver(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val bridgeClass = Class.forName("com.alibaba.ariver.commonability.network.rpc.RpcBridgeExtension", false, cl)
            val rpcMethod = (bridgeClass.declaredMethods.asSequence() + bridgeClass.methods.asSequence())
                .firstOrNull { it.name == "rpc" && it.parameterTypes.size == 16 }
                ?.apply { isAccessible = true } ?: error("rpc method not found")

            module.hook(rpcMethod).intercept { chain ->
                val methodName = chain.args.getOrNull(0) as? String
                val callback = chain.args.getOrNull(15)
                val reqStr = chain.args.getOrNull(4)?.toString() ?: "{}"
                val displayReq = extractInnerRequest(reqStr)
                val id = if (!methodName.isNullOrBlank() && !PilotRpcChannel.isInternalCall()) {
                    CaptureStore.recordRequest("ariver", methodName, displayReq, callbackKey = callback)
                } else -1L
                val r = try {
                    chain.proceed()
                } catch (t: Throwable) {
                    if (id > 0L) CaptureStore.recordResponseById(id, "{\"error\":\"${t.javaClass.simpleName}\"}", 0L, "exception")
                    throw t
                }
                if (id > 0L && callback != null) scheduleFallbackScan(id, callback)
                r
            }
            hooksState["ariver"] = true

            val cbClass = Class.forName("com.alibaba.ariver.engine.common.bridge.internal.DefaultBridgeCallback", false, cl)
            val send = cbClass.declaredMethods.firstOrNull { it.name == "sendJSONResponse" && it.parameterTypes.size == 1 }
                ?: cbClass.methods.first { it.name == "sendJSONResponse" && it.parameterTypes.size == 1 }
            send.isAccessible = true
            module.hook(send).intercept { chain ->
                val cb = chain.getThisObject()
                val payload = chain.args.getOrNull(0)?.toString() ?: ""
                if (cb != null && payload.isNotBlank()) {
                    CaptureStore.recordResponseForCallback(cb, payload)
                }
                chain.proceed()
            }
            hooksState["ariverResp"] = true
        }.onFailure {
            hooksState["ariver"] = false
            Log.w(TAG, "ARIVER hook failed: ${it.message}")
            RuntimeLog.add("HOOK", "ERROR", "ARIVER RPC Hook 安装失败", it.message)
        }
    }

    private fun scheduleFallbackScan(id: Long, callback: Any) {
        PilotRpcChannel.workerPool.submit {
            runCatching {
                Thread.sleep(1200L)
                val snap = CaptureStore.query(id, null).optJSONArray("items") ?: return@submit
                for (i in 0 until snap.length()) {
                    val it = snap.getJSONObject(i)
                    if (it.optLong("id") == id && it.optString("status") != "pending") return@submit
                }
                val txt = scanField(callback)
                if (!txt.isNullOrBlank()) CaptureStore.recordResponseById(id, txt, 1200L)
            }
        }
    }

    private fun scanField(target: Any): String? {
        var cls: Class<*>? = target.javaClass
        var steps = 0
        while (cls != null && steps < 5) {
            steps++
            for (f in cls.declaredFields) {
                try {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val v = f.get(target) ?: continue
                    val tn = f.type.simpleName.lowercase()
                    if (tn.contains("json") || tn.contains("string") || f.name.lowercase().contains("resp") || f.name.lowercase().contains("result")) {
                        val s = v.toString()
                        if (s.startsWith("{") && s.length > 2) return s
                    }
                } catch (_: Throwable) { }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun extractInnerRequest(raw: String): String = runCatching {
        val obj = JSONObject(raw)
        val inner = obj.opt("requestData")
        when (inner) {
            is String -> inner
            null, JSONObject.NULL -> raw
            else -> inner.toString()
        }
    }.getOrDefault(raw)
}
