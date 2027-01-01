package com.gggateway.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 节点延迟测量。
 * - 节点延迟：先解析节点域名（优先国内 DNS，解析耗时不算进结果），再测到节点端口的 TCP 握手耗时。
 * - 隧道延迟：连接后经隧道请求探测地址的完整耗时，反映真实上网体验。
 *
 * 测速时所有节点同时开始（不再分批排队），测量套接字会绕过隧道。
 */
internal object ProxyLatency {
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val TOTAL_TIMEOUT_MS = 5_000
    private const val MAX_PARALLEL_MEASURES = 8
    private val PROBE_URLS = listOf(
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
    )

    /** tag → 毫秒；-1 表示超时、解析失败或不可达。 */
    private val _results = MutableStateFlow<Map<String, Int>>(emptyMap())
    val results: StateFlow<Map<String, Int>> = _results.asStateFlow()

    private val _testing = MutableStateFlow<Set<String>>(emptySet())
    val testing: StateFlow<Set<String>> = _testing.asStateFlow()

    private val _tunnelMillis = MutableStateFlow<Int?>(null)
    val tunnelMillis: StateFlow<Int?> = _tunnelMillis.asStateFlow()

    private val _tunnelTesting = MutableStateFlow(false)
    val tunnelTesting: StateFlow<Boolean> = _tunnelTesting.asStateFlow()

    /** 订阅更新后丢掉已不存在节点的旧结果。 */
    fun prune(validTags: Set<String>) {
        _results.update { current -> current.filterKeys { it in validTags } }
    }

    fun clearTunnel() {
        _tunnelMillis.value = null
    }

    /** 单个节点延迟：只统计 TCP 握手耗时（域名解析不计入），失败返回 -1；UDP 端口跳跃节点返回 -2（不适用 TCP 探测）。 */
    suspend fun measure(node: ProxyNode): Int = withContext(Dispatchers.IO) {
        if (node.port <= 0) return@withContext -2
        val addresses = NodeDns.resolve(node.server)
        if (addresses.isEmpty()) return@withContext -1
        // IPv4 优先，IPv6 节点在只有 IPv4 的网络下也能尽快切换/失败
        val ordered = addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        val deadline = System.nanoTime() + TOTAL_TIMEOUT_MS * 1_000_000L
        var best = -1
        for (address in ordered) {
            val remain = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remain <= 150) break
            val socket = Socket()
            try {
                ProxyVpnService.protectSocket(socket)
                val started = System.nanoTime()
                socket.connect(InetSocketAddress(address, node.port), minOf(CONNECT_TIMEOUT_MS, remain))
                val millis = ((System.nanoTime() - started) / 1_000_000L).toInt()
                if (best < 0 || millis < best) best = millis
                break
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // 该地址不可达，继续尝试下一个地址
            } finally {
                runCatching { socket.close() }
            }
        }
        best
    }

    suspend fun measureOne(node: ProxyNode) {
        _testing.update { it + node.tag }
        val millis = try {
            measure(node)
        } catch (error: CancellationException) {
            _testing.update { it - node.tag }
            throw error
        } catch (_: Exception) {
            -1
        }
        _results.update { it + (node.tag to millis) }
        _testing.update { it - node.tag }
    }

    /** 全部节点同时测速：开始时所有节点一起进入「测速中」，完成一个更新一个。 */
    suspend fun measureAll(nodes: List<ProxyNode>) {
        if (nodes.isEmpty()) return
        val tags = nodes.map { it.tag }.toSet()
        _testing.update { it + tags }
        // 同时测速的节点数设上限：大订阅若把 Dispatchers.IO 线程池占满，
        // 会连带拖慢代理内核的启动（连接 VPN 卡在「连接中…」），界面也会长时间停在「测速中」。
        val gate = Semaphore(MAX_PARALLEL_MEASURES)
        try {
            coroutineScope {
                nodes.map { node ->
                    async {
                        var millis = -1
                        try {
                            gate.withPermit { millis = measure(node) }
                        } catch (error: CancellationException) {
                            _testing.update { it - node.tag }
                            throw error
                        } catch (_: Exception) {
                            millis = -1
                        }
                        _results.update { it + (node.tag to millis) }
                        _testing.update { it - node.tag }
                    }
                }.awaitAll()
            }
        } finally {
            _testing.update { it - tags }
        }
    }

    /** 经当前隧道请求探测地址，返回完整耗时（毫秒）；全部探测地址都不可用时返回 null。 */
    suspend fun measureTunnel(): Int? = withContext(Dispatchers.IO) {
        _tunnelTesting.value = true
        var measured: Int? = null
        try {
            for (probe in PROBE_URLS) {
                // 同一探测地址测 3 次取中位数，去掉冷启动握手和偶发抖动。
                val samples = mutableListOf<Int>()
                repeat(3) {
                val elapsed = runCatching {
                    val connection = (URL(probe).openConnection() as HttpURLConnection).apply {
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = CONNECT_TIMEOUT_MS
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "GGGateway")
                    }
                    val started = System.nanoTime()
                    val code = try {
                        connection.responseCode
                    } finally {
                        connection.disconnect()
                    }
                    if (code in 200..399) ((System.nanoTime() - started) / 1_000_000L).toInt()
                    else null
                }.getOrNull()
                if (elapsed != null) samples += elapsed
                }
                if (samples.isNotEmpty()) {
                    measured = samples.sorted()[samples.size / 2]
                    break
                }
            }
        } finally {
            _tunnelTesting.value = false
        }
        _tunnelMillis.value = measured
        measured
    }
}

/**
 * 节点域名解析：直接用国内 DNS（223.5.5.5 / 119.29.29.29）发 UDP 查询并缓存，
 * 避免手机系统 DNS 慢、被劫持或返回污染 IP 导致测速误判超时；失败时退回系统解析。
 */
internal object NodeDns {
    private const val DNS_TIMEOUT_MS = 1_200
    private const val DNS_BUDGET_MS = 1_800
    private const val SYSTEM_DNS_BUDGET_MS = 2_500L
    private val cache = ConcurrentHashMap<String, List<InetAddress>>()
    private val DNS_SERVERS = listOf("223.5.5.5", "119.29.29.29")
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val IPV6 = Regex("^[0-9a-fA-F:]+$")

    /** 守护线程池：多个 DNS 服务器并行查询，并在超时后放弃，避免单个节点把测速卡死。 */
    private val pool: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "hxq-node-dns").apply { isDaemon = true }
    }

    fun resolve(host: String): List<InetAddress> {
        val clean = host.trim()
        if (clean.isEmpty()) return emptyList()
        if (IPV4.matches(clean) || (clean.contains(':') && IPV6.matches(clean))) {
            return runCatching { listOf(InetAddress.getByName(clean)) }.getOrDefault(emptyList())
        }
        cache[clean]?.let { return it }
        var addresses = queryAny(clean, 1)
        if (addresses.isEmpty()) addresses = queryAny(clean, 28)
        if (addresses.isEmpty()) addresses = systemResolve(clean)
        if (addresses.isNotEmpty()) cache[clean] = addresses
        return addresses
    }

    /** 所有 DNS 服务器并行查 A 或 AAAA，取最先成功的响应（总耗时不超过 [DNS_BUDGET_MS]）。 */
    private fun queryAny(host: String, type: Int): List<InetAddress> {
        val done = LinkedBlockingQueue<List<InetAddress>>()
        val futures = DNS_SERVERS.map { server ->
            pool.submit {
                val found = runCatching { query(host, type, server) }.getOrDefault(emptyList())
                if (found.isNotEmpty()) runCatching { done.offer(found) }
            }
        }
        val deadline = System.nanoTime() + DNS_BUDGET_MS * 1_000_000L
        try {
            while (true) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                val found = done.poll(left, TimeUnit.MILLISECONDS)
                if (found != null) return found
                if (futures.all { it.isDone }) break
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            futures.forEach { it.cancel(true) }
        }
        return done.poll() ?: emptyList()
    }

    /** 系统解析兜底同样限时：系统 DNS 不可达时 InetAddress 可能阻塞很久。 */
    private fun systemResolve(host: String): List<InetAddress> {
        val task = pool.submit(Callable { InetAddress.getAllByName(host).toList() })
        return try {
            task.get(SYSTEM_DNS_BUDGET_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            task.cancel(true)
            emptyList()
        }
    }

    private fun query(host: String, type: Int, server: String): List<InetAddress> {
        val id = (System.nanoTime() and 0xFFFF).toInt()
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.writeShort(id)
        data.writeShort(0x0100) // RD
        data.writeShort(1)
        data.writeShort(0)
        data.writeShort(0)
        data.writeShort(0)
        for (label in host.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return emptyList()
            data.writeByte(bytes.size)
            data.write(bytes)
        }
        data.writeByte(0)
        data.writeShort(type)
        data.writeShort(1) // IN
        val packet = out.toByteArray()

        DatagramSocket().use { socket ->
            ProxyVpnService.protectDatagramSocket(socket)
            socket.soTimeout = DNS_TIMEOUT_MS
            socket.connect(InetAddress.getByName(server), 53)
            socket.send(DatagramPacket(packet, packet.size))
            val buffer = ByteArray(2048)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val length = response.length
            return parse(buffer, length, id, type)
        }
    }

    private fun parse(buf: ByteArray, length: Int, id: Int, expectedType: Int): List<InetAddress> {
        if (length < 12) return emptyList()
        val view = ByteBuffer.wrap(buf, 0, length)
        if ((view.short.toInt() and 0xFFFF) != id) return emptyList()
        val flags = view.short.toInt() and 0xFFFF
        if ((flags and 0x8000) == 0 || (flags and 0x000F) != 0) return emptyList()
        val questions = view.short.toInt() and 0xFFFF
        val answers = view.short.toInt() and 0xFFFF
        view.short
        view.short
        repeat(questions) {
            if (!skipName(view)) return emptyList()
            if (view.remaining() < 4) return emptyList()
            view.short
            view.short
        }
        val found = ArrayList<InetAddress>()
        repeat(answers) {
            if (!skipName(view) || view.remaining() < 10) return found
            val type = view.short.toInt() and 0xFFFF
            view.short // class
            view.int // ttl
            val rdLength = view.short.toInt() and 0xFFFF
            if (rdLength > view.remaining()) return found
            if (type == expectedType && ((type == 1 && rdLength == 4) || (type == 28 && rdLength == 16))) {
                val raw = ByteArray(rdLength)
                view.get(raw)
                runCatching { InetAddress.getByAddress(raw) }.getOrNull()?.let { found += it }
            } else {
                view.position(view.position() + rdLength)
            }
        }
        return found
    }

    private fun skipName(view: ByteBuffer): Boolean {
        repeat(128) {
            if (!view.hasRemaining()) return false
            val length = view.get().toInt() and 0xFF
            when {
                length == 0 -> return true
                (length and 0xC0) == 0xC0 -> {
                    if (!view.hasRemaining()) return false
                    view.get()
                    return true
                }
                else -> {
                    if (view.remaining() < length) return false
                    view.position(view.position() + length)
                }
            }
        }
        return false
    }
}
