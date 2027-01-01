package com.gggateway.desktop

import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 单实例：首个进程绑定 127.0.0.1:47823 并监听唤醒指令；后续启动的进程连接该端口发送 SHOW 后退出。
 * 端口被其他程序占用（而非本应用实例）时放行，避免应用无法启动。
 */
internal class SingleInstance private constructor(private val server: ServerSocket) {
    fun close() {
        runCatching { server.close() }
    }

    companion object {
        private const val PORT = 47823
        private const val SHOW = "SHOW"

        /** 获得实例锁返回 [SingleInstance]；已有实例则通知其显示窗口并返回 null。 */
        fun acquire(onActivate: () -> Unit): SingleInstance? {
            val server = try {
                ServerSocket().apply {
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                }
            } catch (_: Exception) {
                val notified = runCatching {
                    Socket().use { client ->
                        client.connect(InetSocketAddress("127.0.0.1", PORT), 800)
                        client.soTimeout = 1200
                        client.getOutputStream().write((SHOW + "\n").toByteArray(Charsets.UTF_8))
                        client.getOutputStream().flush()
                        client.getInputStream().read()
                    }
                }.isSuccess
                if (notified) return null
                // 端口被非本应用程序占用：退化为无锁运行
                return SingleInstance(ServerSocket(0))
            }
            val instance = SingleInstance(server)
            thread(isDaemon = true, name = "hxq-single-instance") {
                while (!server.isClosed) {
                    val accepted = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        accepted.use { client ->
                            client.soTimeout = 1500
                            val command = client.getInputStream().readLine().trim()
                            if (command == SHOW) {
                                client.getOutputStream().write("OK\n".toByteArray(Charsets.UTF_8))
                                client.getOutputStream().flush()
                                onActivate()
                            }
                        }
                    }
                }
            }
            return instance
        }

        private fun InputStream.readLine(): String {
            val buffer = StringBuilder()
            while (buffer.length < 64) {
                val b = read()
                if (b < 0) break
                if (b == '\n'.code) break
                if (b != '\r'.code) buffer.append(b.toChar())
            }
            return buffer.toString()
        }
    }
}
