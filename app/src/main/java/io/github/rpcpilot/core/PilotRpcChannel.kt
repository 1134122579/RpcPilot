package io.github.rpcpilot.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.HashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class PilotRpcResult(
    val raw: String,
    val error: String?,
    val elapsedMs: Long,
) {
    val hasResponse: Boolean get() = error == null && raw.isNotBlank()
}

/**
 * 独立直连 ARIVER RPC 发送通道。
 * 直接调用 Nebula ExtensionManager 的 RpcBridgeExtension.rpc，独立控制重试节奏与超时，
 * 不受全局离线熔断或固定退避影响。
 * 每发请求生成独立 envelope（新时间戳、新 __apiNativeCallId、新 WUA）与独立回调 Proxy，
 * 保证并发 1~5 之间绝不串包。
 */
object PilotRpcChannel {
    private const val TAG = "PilotRpcChannel"

    @Volatile private var loader: ClassLoader? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var rpcBridgeExtension: Any? = null
    @Volatile private var parseObjectMethod: Method? = null
    @Volatile private var rpcCallMethod: Method? = null
    @Volatile private var bridgeCallbackClazz: Class<*>? = null
    @Volatile private var lastLoadError: String = ""

    // 标记当前线程是否为我们脚本主动发出的请求，抓包侧据此打「脚本发出」标签
    private val internalThread = ThreadLocal.withInitial { false }
    private val requestSeq = AtomicLong(0)

    val workerPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "pilot-rpc-worker").apply { isDaemon = true }
    }

    fun init(context: Context, classLoader: ClassLoader) {
        appContext = context.applicationContext ?: context
        loader = classLoader
    }

    fun isInternalCall(): Boolean = internalThread.get() == true

    fun isBridgeReady(): Boolean = rpcCallMethod != null && rpcBridgeExtension != null

    fun lastError(): String = lastLoadError

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (rpcCallMethod != null && rpcBridgeExtension != null) return true
        val cl = loader ?: run { lastLoadError = "classLoader 尚未就绪"; return false }
        return try {
            val nebulaClass = Class.forName("com.alipay.mobile.nebulacore.Nebula", false, cl)
            val service = nebulaClass.getMethod("getService").invoke(null)
                ?: throw RuntimeException("Nebula.getService() 返回 null")
            val extMgr = service.javaClass.methods.first { it.name == "getExtensionManager" }.invoke(service)
                ?: throw RuntimeException("extensionManager 为 null")
            val rpcExtClazz = Class.forName("com.alibaba.ariver.commonability.network.rpc.RpcBridgeExtension", false, cl)
            var extInst: Any? = null
            try {
                val m = extMgr.javaClass.getDeclaredMethod("createExtensionInstance", Class::class.java)
                m.isAccessible = true
                extInst = m.invoke(extMgr, rpcExtClazz)
            } catch (_: Throwable) { }
            if (extInst == null) {
                val mapMethod = extMgr.javaClass.methods.first { it.name == "getNodeExtensionMap" }
                val map = mapMethod.invoke(extMgr) as? Map<*, *>
                outer@ for ((_, v) in map ?: emptyMap<Any, Any>()) {
                    val inner = v as? Map<*, *> ?: continue
                    for ((k, vv) in inner) {
                        if (k.toString().endsWith("RpcBridgeExtension")) {
                            extInst = vv
                            break@outer
                        }
                    }
                }
            }
            if (extInst == null) throw RuntimeException("RpcBridgeExtension 实例获取失败")

            val fastJson = Class.forName("com.alibaba.fastjson.JSON", false, cl)
            val parseObj = fastJson.getMethod("parseObject", String::class.java)
            val cbClazz = Class.forName("com.alibaba.ariver.engine.api.bridge.extension.BridgeCallback", false, cl)
            val fastObjClazz = Class.forName("com.alibaba.fastjson.JSONObject", false, cl)
            val appClazz = Class.forName("com.alibaba.ariver.app.api.App", false, cl)
            val pageClazz = Class.forName("com.alibaba.ariver.app.api.Page", false, cl)
            val apiCtxClazz = Class.forName("com.alibaba.ariver.engine.api.bridge.model.ApiContext", false, cl)

            val rpcMethod = extInst.javaClass.getMethod(
                "rpc",
                String::class.java, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, String::class.java,
                fastObjClazz, String::class.java, fastObjClazz,
                java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, Integer.TYPE, java.lang.Boolean.TYPE,
                String::class.java, appClazz, pageClazz, apiCtxClazz, cbClazz,
            )
            rpcMethod.isAccessible = true
            rpcBridgeExtension = extInst
            parseObjectMethod = parseObj
            bridgeCallbackClazz = cbClazz
            rpcCallMethod = rpcMethod
            lastLoadError = ""
            Log.i(TAG, "PilotRpcChannel 已就绪")
            true
        } catch (t: Throwable) {
            lastLoadError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "RPC 桥加载失败: $lastLoadError")
            false
        }
    }

    fun ensureBridgeReady(timeoutMs: Long = 10000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ensureLoaded()) return true
            try { Thread.sleep(400L) } catch (_: InterruptedException) { return false }
        }
        return ensureLoaded()
    }

    /** 与目标应用原生 RPC 信封一致：时间戳、NativeCallId 与 WUA 每次实时生成 */
    private fun buildEnvelopeJson(method: String, dataJson: String): String {
        val obj = JSONObject()
        obj.put("__apiCallStartTime", System.currentTimeMillis())
        obj.put("apiCallLink", "XRiverNotFound")
        obj.put("appName", "alipay")
        obj.put("execEngine", "XRiver")
        obj.put("__apiNativeCallId", "native_" + requestSeq.incrementAndGet() % 10000)
        obj.put("methodName", "taskFeedback")
        obj.put("operationType", method)
        // 与上游 RpcEntity.rpcFullRequestData 完全一致：requestData 直接放业务 JSON 字符串，
        // 由宿主桥/服务端自行解析。抓包转步骤时已剥离外层 envelope，仅保留顶层业务参数对象。
        obj.put("requestData", dataJson)
        val wua = computeWua(4)
        if (!wua.isNullOrEmpty()) obj.put("wua", wua)
        obj.put("useWua", true)
        obj.put("disableLimitView", true)
        return obj.toString()
    }

    private fun computeWua(type: Int): String? {
        val ctx = appContext ?: return null
        val cl = loader ?: return null
        return try {
            val mgrClazz = Class.forName("com.alibaba.wireless.security.open.SecurityGuardManager", false, cl)
            val mgr = mgrClazz.getDeclaredMethod("getInstance", Context::class.java).apply { isAccessible = true }.invoke(null, ctx) ?: return null
            val comp = mgr.javaClass.getDeclaredMethod("getSecurityBodyComp").apply { isAccessible = true }.invoke(mgr) ?: return null
            comp.javaClass.getDeclaredMethod(
                "getSecurityBodyDataEx",
                String::class.java, String::class.java, String::class.java,
                HashMap::class.java, Integer.TYPE, Integer.TYPE,
            ).apply { isAccessible = true }.invoke(comp, null, null, "", null, type, 0) as? String
        } catch (t: Throwable) {
            Log.w(TAG, "WUA 获取异常: ${t.message}")
            null
        }
    }

    /** 单次独立 RPC 请求：独立 RpcEntity/回调/CompletableFuture，可在并发线程中安全并行 */
    fun callOnce(method: String, dataJson: String, timeoutMs: Long = 3000L): PilotRpcResult {
        val start = System.currentTimeMillis()
        if (!ensureLoaded()) return PilotRpcResult("", "RPC 桥未就绪: $lastLoadError", System.currentTimeMillis() - start)
        val localBridge = rpcBridgeExtension ?: return PilotRpcResult("", "RPC 桥实例为空", System.currentTimeMillis() - start)
        val localRpc = rpcCallMethod ?: return PilotRpcResult("", "rpc 方法未加载", System.currentTimeMillis() - start)
        val parseObj = parseObjectMethod ?: return PilotRpcResult("", "fastjson 解析方法未加载", System.currentTimeMillis() - start)
        val cbClazz = bridgeCallbackClazz ?: return PilotRpcResult("", "BridgeCallback 类未加载", System.currentTimeMillis() - start)

        val future = CompletableFuture<String>()
        val cl = loader ?: return PilotRpcResult("", "classLoader 空", System.currentTimeMillis() - start)

        return try {
            val callback = Proxy.newProxyInstance(cl, arrayOf(cbClazz)) { proxy, m, args ->
                when (m.name) {
                    "sendJSONResponse" -> {
                        val payload = args?.getOrNull(0)
                        if (payload != null && !future.isDone) {
                            val str = runCatching {
                                val mj = payload.javaClass.methods.firstOrNull { it.name == "toJSONString" }
                                (mj?.invoke(payload) as? String) ?: payload.toString()
                            }.getOrDefault(payload.toString())
                            future.complete(str)
                        }
                        null
                    }
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "PilotCallbackProxy"
                    else -> null
                }
            }

            val envelopeStr = buildEnvelopeJson(method, dataJson)
            val parsedRequest = parseObj.invoke(null, envelopeStr)
            val capId = CaptureStore.recordRequest("ariver", method, dataJson)
            internalThread.set(true)
            try {
                localRpc.invoke(
                    localBridge,
                    method, false, false, "json", parsedRequest, "",
                    null, true, false, 0, false, "",
                    null, null, null, callback,
                )
            } finally {
                internalThread.remove()
            }
            val resp = future.get(timeoutMs.coerceIn(200L, 60000L), TimeUnit.MILLISECONDS)
            if (capId > 0L) CaptureStore.recordResponseById(capId, resp, System.currentTimeMillis() - start)
            PilotRpcResult(resp, null, System.currentTimeMillis() - start)
        } catch (t: Throwable) {
            val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
            val err = "${cause.javaClass.simpleName}: ${cause.message ?: "超时/异常"}"
            PilotRpcResult("", err, System.currentTimeMillis() - start)
        }
    }

    /**
     * 并发执行 N 发请求：每个任务完全独立。任一发满足 winner 条件立即取消其余 Future 并返回。
     * 若无满足 winner 的响应，返回最后一发非异常响应（用于脚本查看业务错误原因）。
     */
    fun callConcurrent(
        method: String,
        dataJson: String,
        timeoutMs: Long,
        concurrency: Int,
        isWinner: (String) -> Boolean,
        onAttemptDone: (PilotRpcResult) -> Unit = {},
    ): PilotRpcResult {
        val n = concurrency.coerceIn(1, 5)
        if (n == 1) {
            val r = callOnce(method, dataJson, timeoutMs)
            onAttemptDone(r)
            return r
        }
        val futures = ConcurrentLinkedQueue<Future<PilotRpcResult>>()
        for (i in 0 until n) {
            val f = workerPool.submit<PilotRpcResult> { callOnce(method, dataJson, timeoutMs) }
            futures.add(f)
        }
        val results = mutableListOf<PilotRpcResult>()
        val handled = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Future<PilotRpcResult>, Boolean>())
        val deadline = System.currentTimeMillis() + timeoutMs + 800L
        var winner: PilotRpcResult? = null
        while (System.currentTimeMillis() < deadline && results.size < n) {
            for (f in futures) {
                if (f in handled || !f.isDone) continue
                handled.add(f)
                val r = runCatching { f.get(1, TimeUnit.SECONDS) }.getOrElse { PilotRpcResult("", "interrupted", 0L) }
                results.add(r)
                onAttemptDone(r)
                if (r.hasResponse && isWinner(r.raw)) {
                    winner = r
                    break
                }
            }
            if (winner != null) break
            try { Thread.sleep(8L) } catch (_: InterruptedException) { break }
        }
        if (winner != null) {
            futures.forEach { f -> if (!f.isDone) f.cancel(true) }
            return winner
        }
        val best = results.lastOrNull { it.hasResponse } ?: results.lastOrNull() ?: PilotRpcResult("", "并发请求全部超时", timeoutMs)
        return best
    }
}
