package app.yoshisumi.kakushi

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal fun interface FrameReceiver {
    fun onFrame(frame: ByteArray): Boolean
}

internal interface PlatformHost {
    fun protect(fd: Int): Boolean
    fun resolveUid(protocol: Int, source: String, target: String): Int
    fun resolvePackage(uid: Int): String
}

internal object ConcordNative {
    init { System.loadLibrary("core_jni") }

    @JvmStatic external fun openSession(receiver: FrameReceiver): Long
    @JvmStatic external fun sendFrame(session: Long, frame: ByteArray): Boolean
    @JvmStatic external fun closeSession(session: Long)
    @JvmStatic external fun setPlatformHost(host: PlatformHost?)
    @JvmStatic external fun adoptFd(fd: Int): Long
}

internal object KakusuNative {
    init { System.loadLibrary("kakusu_jni") }

    @JvmStatic external fun openSession(receiver: FrameReceiver): Long
    @JvmStatic external fun sendFrame(session: Long, frame: ByteArray): Boolean
    @JvmStatic external fun closeSession(session: Long)
    @JvmStatic external fun setPlatformHost(host: PlatformHost?)
    @JvmStatic external fun adoptFd(fd: Int): Long
}

internal interface ConcordFrames : Closeable {
    fun open(receiver: FrameReceiver)
    fun send(frame: ByteArray): Boolean
}

// One binding per service lifetime. Session and fd handles belong to the
// creating library even if settings change in another process.
internal class AndroidFrames(private val kernel: Kernel = Kernel.CONCORD) : ConcordFrames {
    private var session = 0L

    override fun open(receiver: FrameReceiver) {
        check(session == 0L)
        session = when (kernel) {
            Kernel.CONCORD -> ConcordNative.openSession(receiver)
            Kernel.KAKUSU -> KakusuNative.openSession(receiver)
        }
        if (session == 0L) throw CoreFailure("library")
    }

    override fun send(frame: ByteArray) = session != 0L && when (kernel) {
        Kernel.CONCORD -> ConcordNative.sendFrame(session, frame)
        Kernel.KAKUSU -> KakusuNative.sendFrame(session, frame)
    }

    fun setPlatformHost(host: PlatformHost?) {
        if (session == 0L && host == null) return
        check(session != 0L)
        when (kernel) {
            Kernel.CONCORD -> ConcordNative.setPlatformHost(host)
            Kernel.KAKUSU -> KakusuNative.setPlatformHost(host)
        }
    }

    fun adoptFd(fd: Int) = when (kernel) {
        Kernel.CONCORD -> ConcordNative.adoptFd(fd)
        Kernel.KAKUSU -> KakusuNative.adoptFd(fd)
    }

    override fun close() {
        if (session == 0L) return
        when (kernel) {
            Kernel.CONCORD -> ConcordNative.closeSession(session)
            Kernel.KAKUSU -> KakusuNative.closeSession(session)
        }
        session = 0L
    }
}

// Keep the control-flow reason (e.g. timeout) separate from a more specific
// startup diagnosis. Neither field may contain text received from Concord.
internal class CoreFailure(val reason: String, val issue: StartupIssue? = null) : Exception(reason) {
    val serviceReason get() = issue?.code ?: safeServiceReason(reason)
}

internal interface ConcordRpc {
    fun call(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 15_000): JSONObject
}

// One non-reconnecting session per service lifetime. Only locally defined error
// codes cross the process boundary; the core's messages can contain entire URLs.
internal class ConcordSession(
    private val frames: ConcordFrames,
    private val lost: () -> Unit = {},
) : ConcordRpc, Closeable {
    private val nextId = AtomicLong()
    private val ended = AtomicReference<String?>()
    private class Pending(val method: String) : CompletableFuture<JSONObject>()
    private val pending = ConcurrentHashMap<Long, Pending>()
    private class Stream(val event: (JSONObject) -> Unit, val resync: () -> Unit)
    private val streams = ConcurrentHashMap<Long, Stream>()
    private val incoming = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        ArrayBlockingQueue(64), { run -> Thread(run, "concord-replies").apply { isDaemon = true } })
    private var maxMessage = 64 * 1024 * 1024

    fun open(androidTun: Boolean) {
        frames.open { bytes ->
            if (ended.get() != null) return@open false
            try {
                incoming.execute {
                    if (ended.get() == null) try {
                        receive(JSONObject(bytes.decodeToString()))
                    } catch (_: Exception) {
                        fail()
                    }
                }
                true
            } catch (_: RejectedExecutionException) {
                fail()
                false
            }
        }
        val hello = call("core.hello", JSONObject()
            .put("protocol", JSONObject().put("min", 1).put("max", 1))
            .put("client", JSONObject().put("name", "app.yoshisumi.kakushi")
                .put("version", BuildConfig.VERSION_NAME)))
        val capabilities = hello.optJSONObject("platform")?.optJSONArray("capabilities")
        val methods = hello.optJSONArray("methods")
        if (hello.optInt("protocol") != 1 || !methods.hasNames("config.apply", "engine.start", "traffic.watch") ||
            androidTun && (!capabilities.hasNames("tun.inherited", "host.protect") || !methods.hasNames("tun.start")))
            throw CoreFailure("library")
        maxMessage = minOf(maxMessage, hello.getJSONObject("limits").getInt("maxMessage"))
    }

    private fun JSONArray?.hasNames(vararg names: String): Boolean =
        this != null && names.all { name -> (0 until length()).any { optString(it) == name } }

    override fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
        val snapshot = method.endsWith(".watch") || method == "engine.state"
        val id = nextId.incrementAndGet()
        val result = request(id, method, if (snapshot) params.put("credit", 0) else params, timeoutMs)
        // request() already cancels interrupted or timed-out opens. Only a
        // successful zero-credit snapshot leaves a subscription to retire.
        if (snapshot) cancel(id)
        return result
    }

    // A zero-credit open gives us the snapshot but no event can race the
    // registration. Replenish once per delivered batch, not once per item.
    fun watch(
        method: String, params: JSONObject = JSONObject(), onResync: () -> Unit = ::fail,
        timeoutMs: Long = 15_000,
        onEvent: (JSONObject) -> Unit,
    ): Closeable {
        val id = nextId.incrementAndGet()
        val result = request(id, method, params.put("credit", 0), timeoutMs)
        val stream = Stream(onEvent, onResync)
        var registered: Long? = null
        try {
            val sub = result.getLong("sub")
            result.optJSONObject("snapshot")?.let(onEvent)
            if (streams.putIfAbsent(sub, stream) != null) throw CoreFailure("failed")
            registered = sub
            credit(sub, 4)
            return Closeable { if (streams.remove(sub, stream)) cancel(id) }
        } catch (e: Exception) {
            registered?.let { streams.remove(it, stream) }
            cancel(id)
            throw e
        }
    }

    private fun request(id: Long, method: String, params: JSONObject, timeout: Long): JSONObject {
        val waiter = Pending(method)
        pending[id] = waiter
        try {
            send(method, params, id)
            return waiter.get(timeout, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw error.cause as? CoreFailure ?: CoreFailure("failed")
        } catch (_: TimeoutException) {
            cancel(id)
            throw rpcTimeout(method)
        } catch (_: InterruptedException) {
            cancel(id)
            Thread.currentThread().interrupt()
            throw CoreFailure("offline")
        } finally {
            pending.remove(id)
        }
    }

    private fun send(method: String, params: JSONObject, id: Long? = null) {
        ended.get()?.let { throw CoreFailure(it) }
        val envelope = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        if (id != null) envelope.put("id", id)
        val bytes = envelope.toString().encodeToByteArray()
        if (bytes.size > maxMessage) throw CoreFailure("large")
        if (!frames.send(bytes)) {
            fail()
            throw CoreFailure(checkNotNull(ended.get()))
        }
    }

    private fun credit(sub: Long, amount: Int) =
        send("\$/credit", JSONObject().put("sub", sub).put("n", amount))

    private fun cancel(id: Long) {
        if (ended.get() == null) try {
            send("\$/cancel", JSONObject().put("id", id))
        } catch (_: CoreFailure) { /* The session has already ended. */ }
    }

    private fun receive(message: JSONObject) {
        if (message.optString("method") == "\$/event") {
            val params = message.getJSONObject("params")
            val sub = params.getLong("sub")
            val stream = streams[sub] ?: return
            // Concord ends the overflowed stream (not the RPC session).
            // Resource observers can reopen it before reading a fresh list.
            if (params.optBoolean("resync")) {
                if (streams.remove(sub, stream)) stream.resync()
                return
            }
            when (val data = params.opt("data")) {
                is JSONArray -> for (index in 0 until data.length()) stream.event(data.getJSONObject(index))
                is JSONObject -> stream.event(data)
            }
            if (streams.containsKey(sub)) credit(sub, 1)
            return
        }
        if (message.isNull("id")) return fail()
        val waiter = pending.remove(message.getLong("id")) ?: return
        val error = message.optJSONObject("error")
        if (error != null) {
            waiter.completeExceptionally(concordRpcFailure(waiter.method, error))
        } else {
            val value = message.opt("result")
            waiter.complete(value as? JSONObject ?: JSONObject().put("value", value))
        }
    }

    private fun end(reason: String): Boolean {
        // Publish the reason before releasing waiters: their startup error
        // can reach the service's main thread before the loss callback does.
        if (!ended.compareAndSet(null, reason)) return false
        pending.values.forEach { it.completeExceptionally(CoreFailure(reason)) }
        streams.clear()
        incoming.shutdownNow()
        return true
    }

    private fun fail() {
        if (end("core_lost")) lost()
    }

    override fun close() {
        end("offline")
        frames.close()
    }
}
