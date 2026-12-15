package com.gggateway.gateway

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Local IDs only. Neither request headers nor an account's label are used in trace fields. */
class UpstreamDiagnostics(
    private val logs: RuntimeLogStore,
    accountId: String,
    requestId: String? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UpstreamDiagnostics> {
        private val localId = Regex("[A-Za-z0-9_-]{1,64}")
    }

    private val prefix = "[" + (accountId.takeIf(localId::matches)?.take(6) ?: "?") + "]" +
        (requestId?.takeIf(localId::matches)?.let { " [$it]" } ?: "")

    @Volatile private var lastStep = "准备签名"
    @Volatile private var network: UpstreamTimings? = null

    fun step(name: String) {
        network = null
        lastStep = name
    }

    fun warn(message: String) = logs.log("Session", "$prefix $message", LogLevel.WARN)

    fun timeout(description: String, elapsedMs: Long, appState: String) {
        val detail = network?.summary() ?: ""
        warn("$description，最后步骤=$lastStep elapsedMs=$elapsedMs appState=$appState $detail".trimEnd())
    }

    internal fun begin(endpoint: String, timing: UpstreamTimings) {
        lastStep = endpoint
        network = timing
    }

    internal fun end(timing: UpstreamTimings) {
        if (network === timing) network = null
    }

    internal fun failure(endpoint: String, timing: UpstreamTimings, error: IOException) {
        logs.log("UpstreamNet", "$prefix " + timing.failure(endpoint, error), LogLevel.WARN)
    }
}

/** One listener per call. Callbacks and cancellation may run on different threads. */
internal class UpstreamTimings(
    private val onRelease: ((Call) -> Unit)? = null,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) : EventListener() {
    private enum class Phase(val label: String, val field: String? = null) {
        UNKNOWN("阶段未知"), CONNECTION("等待连接"), DNS("DNS 解析", "dns"), TCP("建立 TCP 连接", "connect"),
        PROXY("建立代理连接", "connect"), TLS("TLS 握手", "tls"), SEND("发送请求", "send"),
        WAIT("等待上游响应头", "wait"), RECEIVE("接收上游响应", "receive"),
    }
    private val started = now()
    private var since = started
    private var phase = Phase.UNKNOWN
    private val durations = LongArray(Phase.entries.size) { -1 }
    private var reused: Boolean? = null
    private var protocol: Protocol? = null
    private var proxy: Boolean? = null

    private fun advance(next: Phase) {
        if (phase == next) return
        val time = now()
        durations[phase.ordinal] = durations[phase.ordinal].coerceAtLeast(0) + (time - since).coerceAtLeast(0)
        since = time
        phase = next
    }

    @Synchronized override fun dnsStart(call: Call, domainName: String) = advance(Phase.DNS)
    @Synchronized override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = advance(Phase.CONNECTION)
    @Synchronized override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        reused = false
        this.proxy = proxy.type() != Proxy.Type.DIRECT
        advance(if (this.proxy == true) Phase.PROXY else Phase.TCP)
    }
    @Synchronized override fun secureConnectStart(call: Call) = advance(Phase.TLS)
    @Synchronized override fun secureConnectEnd(call: Call, handshake: Handshake?) = advance(Phase.CONNECTION)
    @Synchronized override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        this.protocol = protocol
        advance(Phase.CONNECTION)
    }
    @Synchronized override fun connectionAcquired(call: Call, connection: Connection) {
        if (reused == null) reused = true
        protocol = connection.protocol()
        proxy = connection.route().proxy.type() != Proxy.Type.DIRECT
        advance(Phase.SEND)
    }
    override fun connectionReleased(call: Call, connection: Connection) { onRelease?.invoke(call) }
    @Synchronized override fun requestHeadersStart(call: Call) = advance(Phase.SEND)
    @Synchronized override fun requestHeadersEnd(call: Call, request: Request) {
        if (request.body == null) advance(Phase.WAIT)
    }
    @Synchronized override fun requestBodyStart(call: Call) = advance(Phase.SEND)
    @Synchronized override fun requestBodyEnd(call: Call, byteCount: Long) {
        if (phase != Phase.RECEIVE) advance(Phase.WAIT)
    }
    @Synchronized override fun responseHeadersEnd(call: Call, response: Response) = advance(Phase.RECEIVE)

    @Synchronized fun summary(): String {
        val time = now()
        return buildString {
            append("phase=").append(phase.label)
            append(" taskMs=").append((time - started).coerceAtLeast(0))
            append(" proto=").append(protocol?.toString() ?: "unknown")
            append(" reused=").append(reused ?: "unknown")
            append(" proxy=").append(proxy ?: "unknown")
            for (p in Phase.entries) {
                val key = p.field ?: continue
                var duration = durations[p.ordinal]
                if (p == phase) duration = duration.coerceAtLeast(0) + (time - since).coerceAtLeast(0)
                if (duration >= 0) append(" ").append(key).append("Ms=").append(duration)
            }
        }
    }

    @Synchronized fun failure(endpoint: String, error: IOException): String {
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        val timeout = causes.any { it is SocketTimeoutException || it is InterruptedIOException &&
            (it.message?.contains("timeout", true) == true || it.message?.contains("timed out", true) == true) }
        val reason = when {
            timeout -> "超时"
            causes.any { it is UnknownHostException } -> "失败（DNS 解析）"
            causes.any { it is SSLException } -> "失败（TLS）"
            else -> "中断"
        }
        // Do not copy IOException.message. It may contain a proxy URL or its credentials.
        return "上游传输$reason endpoint=$endpoint " + summary() + " error=" + error.javaClass.simpleName
    }
}
