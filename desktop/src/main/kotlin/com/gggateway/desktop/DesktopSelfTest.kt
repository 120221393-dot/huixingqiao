package com.gggateway.desktop

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面外壳自检：
 * 1. 单实例：首个实例绑定 127.0.0.1:47823，再启动第二个进程（--single-instance-probe）应通知首个实例并退出；
 * 2. 系统托盘：检查托盘支持、图标资源与 TrayIcon 安装 / 移除。
 */
internal fun runDesktopSelfTest(resultFile: File?) {
    val lines = mutableListOf<String>()
    fun emit(line: String) {
        lines += line
        println(line)
        runCatching { resultFile?.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8) }
    }
    var ok = true

    // 1) 单实例
    val activated = AtomicBoolean(false)
    val first = SingleInstance.acquire { activated.set(true) }
    if (first == null) {
        emit("DESKTOP_SELFTEST instance.first=FAIL（端口 47823 已有实例在运行，请先退出正在运行的汇星桥）")
        ok = false
    } else {
        try {
            val javaHome = File(System.getProperty("java.home"))
            val javaBinary = listOf(File(javaHome, "bin/java.exe"), File(javaHome, "bin/java"))
                .firstOrNull { it.isFile }
            val currentBinary = ProcessHandle.current().info().command().orElse("")
                .takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            // Gradle/开发模式用 java 启动子进程；打包后的精简运行时没有 java.exe，直接复用应用启动器
            val process = (if (javaBinary != null) {
                ProcessBuilder(
                    javaBinary.absolutePath, "-Dfile.encoding=UTF-8",
                    "-cp", System.getProperty("java.class.path").orEmpty(),
                    "com.gggateway.desktop.MainKt", "--single-instance-probe",
                )
            } else {
                ProcessBuilder(requireNotNull(currentBinary) { "找不到可用的可执行文件" }.absolutePath, "--single-instance-probe")
            }).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            val second = output.trim()
            emit("DESKTOP_SELFTEST instance.second=$second exit=${if (finished) process.exitValue() else -1}")
            val deadline = System.currentTimeMillis() + 2000
            while (!activated.get() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            emit("DESKTOP_SELFTEST instance.activated=${activated.get()}")
            if (second != "SECOND=notified" || !activated.get()) ok = false
        } catch (error: Throwable) {
            ok = false
            emit("DESKTOP_SELFTEST instance.ERROR ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            first.close()
        }
    }

    // 2) 托盘
    val runtime = DesktopRuntime()
    val tray = DesktopTray(runtime, onShow = {}, onExit = {})
    try {
        val supported = java.awt.SystemTray.isSupported()
        val installed = tray.install()
        emit("DESKTOP_SELFTEST tray.supported=$supported tray.installed=$installed")
        if (!installed) ok = false
    } catch (error: Throwable) {
        ok = false
        emit("DESKTOP_SELFTEST tray.ERROR ${error.javaClass.simpleName}: ${error.message}")
    } finally {
        tray.dispose()
        runCatching { runtime.shutdown() }
    }

    emit(if (ok) "DESKTOP_SELFTEST OK" else "DESKTOP_SELFTEST FAIL")
    kotlin.system.exitProcess(if (ok) 0 else 1)
}
