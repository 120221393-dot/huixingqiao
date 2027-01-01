package com.gggateway.desktop

import com.gggateway.desktop.proxy.ProxyConfig
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 管理员权限下的 TUN 端到端实测：
 * 1. 起一个本地 mock SOCKS5 上游（返回固定 HTTP 响应并记录目标地址）；
 * 2. 用 Clash 订阅（socks5 节点指向 mock）走真实订阅解析 → sing-box 配置（TUN + mixed）；
 * 3. 启动 sing-box TUN；对不可路由的公网测试地址 203.0.113.10:80 发起原始 TCP HTTP 请求；
 * 4. 若 mock 收到目标为 203.0.113.10:80 的连接且客户端拿到 TUN_ROUTED_OK，则证明系统流量确实经 TUN 进入 sing-box 并由代理转发；
 * 5. 停止代理并确认进程退出。
 */
internal fun runTunE2E(resultFile: File?) {
    val lines = mutableListOf<String>()
    fun emit(line: String) {
        lines += line
        println(line)
        runCatching { resultFile?.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8) }
    }

    var ok = true
    val mock = MockSocksServer()
    val runtime = DesktopRuntime()
    try {
        val admin = runtime.proxy.isAdmin.value
        emit("TUN_E2E admin=$admin")
        if (!admin) {
            emit("TUN_E2E FAIL: 需要管理员权限（UAC 提权后重试）")
            ok = false
            return
        }
        mock.start()
        emit("TUN_E2E mock.port=${mock.port}")
        val parsed = ProxyConfig.parseSubscription(
            """
            proxies:
              - name: "mock-socks"
                type: socks5
                server: 127.0.0.1
                port: ${mock.port}
            proxy-groups:
              - name: "PROXY"
                type: select
                proxies: ["mock-socks"]
            rules:
              - IP-CIDR,203.0.113.10/32,PROXY
              - MATCH,DIRECT
            """.trimIndent(),
        )
        emit("TUN_E2E parsed nodes=${parsed.nodes.size} groups=${parsed.groups.size} rules=${parsed.rules.map { "${it.kind}:${it.value}->${it.target}" }}")
        val sub = ProxySubscription(
            name = "tun-e2e",
            url = "",
            nodes = parsed.nodes,
            groups = parsed.groups,
            rules = parsed.rules,
            dns = parsed.dns,
            mode = com.gggateway.desktop.proxy.ProxyMode.RULE,
            selectedTag = parsed.nodes.firstOrNull()?.tag.orEmpty(),
            autoSelect = false,
        )
        runtime.proxy.subscriptions.value = listOf(sub)
        runtime.proxy.activeId.value = sub.id
        runtime.proxy.refreshCurrent()
        runBlocking { runtime.proxy.setTunEnabled(true) }
        val started = runBlocking { runtime.proxy.startProxy() }
        emit("TUN_E2E proxy.started=$started msg=${runtime.proxy.message.value}")
        if (!started) {
            ok = false
            emit("TUN_E2E log=" + runCatching { DesktopPaths.singBoxLogFile.readText(Charsets.UTF_8).takeLast(1200) }.getOrDefault(""))
            return
        }
        // 等待 auto_route 写入路由（TUN 网卡创建可能需要数秒）
        var routeTable = ""
        val routeDeadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < routeDeadline) {
            routeTable = runCatching { routePrint() }.getOrDefault("")
            val hasTunRoute = routeTable.lineSequence().any {
                it.contains("sing-box", ignoreCase = true) || it.contains("wintun", ignoreCase = true)
            }
            if (hasTunRoute) break
            Thread.sleep(500)
        }
        emit("TUN_E2E wintun=" + File(DesktopPaths.singBoxDir, "wintun.dll").let { "${it.isFile}(${it.length()})" })
        emit("TUN_E2E route.singbox=" + routeTable.lineSequence().filter { it.contains("sing-box", ignoreCase = true) || it.contains("wintun", ignoreCase = true) }.take(8).joinToString(" | "))
        var http = ""
        var attempt = 0
        val httpDeadline = System.currentTimeMillis() + 20_000
        while (attempt < 5 && System.currentTimeMillis() < httpDeadline) {
            attempt++
            val result = runCatching { rawHttpGet("203.0.113.10", 80, "/tun-proof", 5_000) }
            if (result.isSuccess && result.getOrNull().orEmpty().contains("TUN_ROUTED_OK")) {
                http = result.getOrNull().orEmpty()
                break
            }
            http = result.fold(
                onSuccess = { it },
                onFailure = { "ERR:${it.javaClass.simpleName}:${it.message}" },
            )
            if (mock.destinations.isNotEmpty()) break
            Thread.sleep(1_500)
        }
        emit("TUN_E2E http.attempts=$attempt response=" + http.replace("\r", "").replace("\n", " ").take(240))
        val dests = mock.destinations.toList()
        emit("TUN_E2E mock.accepted=${mock.accepted.get()} dests=$dests")
        val passed = http.contains("TUN_ROUTED_OK") && dests.any { it.startsWith("203.0.113.10:") }
        if (!passed) ok = false
        runBlocking { runtime.proxy.stopProxy() }
        Thread.sleep(1500)
        emit("TUN_E2E proxy.stopped running=${runtime.proxy.running.value}")
        if (runtime.proxy.running.value) ok = false
        emit("TUN_E2E log=" + runCatching { DesktopPaths.singBoxLogFile.readText(Charsets.UTF_8).trim().takeLast(800).replace("\n", " | ") }.getOrDefault(""))
    } catch (error: Exception) {
        ok = false
        emit("TUN_E2E ERROR ${error.javaClass.simpleName}: ${error.message}")
        error.printStackTrace()
    } finally {
        runCatching { runtime.shutdown() }
        mock.close()
    }
    emit(if (ok) "TUN_E2E PASS" else "TUN_E2E FAIL")
    if (!ok) kotlin.system.exitProcess(1)
}

private fun rawHttpGet(host: String, port: Int, path: String, timeoutMs: Int): String {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = timeoutMs
        socket.getOutputStream().write(
            "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: hxq-tun-e2e\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
        )
        socket.getOutputStream().flush()
        val bytes = socket.getInputStream().readBytes()
        return String(bytes, Charsets.UTF_8)
    }
}

private fun routePrint(): String {
    val process = ProcessBuilder("route", "print", "-4").redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    process.waitFor()
    return text
}

/** 最小 SOCKS5 上游：无认证、CONNECT 后忽略实际目标，直接回一个固定 HTTP 响应并记录目标。 */
private class MockSocksServer {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val accepted = AtomicInteger()
    val destinations = CopyOnWriteArrayList<String>()
    @Volatile private var closed = false

    fun start() {
        thread(isDaemon = true, name = "tun-e2e-socks") {
            while (!closed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true, name = "tun-e2e-socks-conn") { runCatching { handle(socket) } }
            }
        }
    }

    fun close() {
        closed = true
        runCatching { server.close() }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val input = s.getInputStream()
            val output = s.getOutputStream()
            val greeting = ByteArray(2)
            if (!readFully(input, greeting) || greeting[0].toInt() != 5) return
            val methods = ByteArray(greeting[1].toInt() and 0xff)
            if (!readFully(input, methods)) return
            output.write(byteArrayOf(5, 0))
            output.flush()

            val head = ByteArray(4)
            if (!readFully(input, head) || head[0].toInt() != 5) return
            val host = when (head[3].toInt() and 0xff) {
                1 -> {
                    val b = ByteArray(4)
                    if (!readFully(input, b)) return
                    InetAddress.getByAddress(b).hostAddress
                }
                3 -> {
                    val len = input.read()
                    if (len < 0) return
                    val b = ByteArray(len)
                    if (!readFully(input, b)) return
                    String(b, Charsets.UTF_8)
                }
                4 -> {
                    val b = ByteArray(16)
                    if (!readFully(input, b)) return
                    InetAddress.getByAddress(b).hostAddress
                }
                else -> return
            }
            val portBytes = ByteArray(2)
            if (!readFully(input, portBytes)) return
            val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
            accepted.incrementAndGet()
            destinations += "$host:$port"

            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()

            // 读到 HTTP 请求头结束即可
            val buffer = ByteArray(8192)
            var count = 0
            while (count < buffer.size) {
                val b = input.read()
                if (b < 0) break
                buffer[count++] = b.toByte()
                if (count >= 4 && buffer[count - 4] == '\r'.code.toByte() && buffer[count - 3] == '\n'.code.toByte() &&
                    buffer[count - 2] == '\r'.code.toByte() && buffer[count - 1] == '\n'.code.toByte()
                ) break
            }
            val payload = "TUN_ROUTED_OK!\n".toByteArray(Charsets.US_ASCII)
            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
            output.write(header + payload)
            output.flush()
        }
    }

    private fun readFully(input: java.io.InputStream, target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }
}
