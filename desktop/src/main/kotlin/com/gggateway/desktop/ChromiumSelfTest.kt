package com.gggateway.desktop

import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaShellBridge
import kotlinx.coroutines.runBlocking
import java.io.File

/** 内嵌 Chromium 基础设施自检：初始化、JS 桥、本地 WAA 空壳拦截、Cookie 导入导出。不访问 Google。 */
internal fun runCefSelfTest(resultFile: File?) {
    val lines = mutableListOf<String>()
    fun emit(line: String) {
        lines += line
        println(line)
        runCatching { resultFile?.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8) }
    }

    var ok = true
    try {
        val cef = DesktopChromium(DesktopPaths.root)
        val app = cef.ensureApp()
        emit("CEF_SELFTEST init=${app != null} err=${cef.initError} progress=${cef.progressText}")
        if (app == null) {
            ok = false
        } else {
            runBlocking {
                // 1) JS 桥（about:blank）
                val page = cef.openPage("about:blank")
                cef.awaitLoad(page)
                val value = cef.evaluate(page, "1 + 2").opt("value")
                val obj = cef.evaluate(page, "({a: 'b', n: 3})")
                emit("CEF_SELFTEST js.value=$value object=$obj")
                if (value.toString() != "3") ok = false
                val fail = runCatching { cef.evaluate(page, "(() => { throw new Error('boom') })()") }
                emit("CEF_SELFTEST js.error caught=${fail.isFailure} msg=${fail.exceptionOrNull()?.message?.take(80)}")
                if (!fail.isFailure) ok = false
                page.close()

                // 2) 本地 WAA 空壳：保持 https://aistudio.google.com 源且不联网
                val shell = cef.openPage(Playground.chatUrl(0), WaaShellBridge.COMPATIBILITY_SHELL_HTML)
                cef.awaitLoad(shell)
                val origin = cef.evaluateString(shell, "location.origin")
                val field = cef.evaluateString(shell, "document.getElementById('gg-prompt-input') ? 'ok' : 'missing'")
                emit("CEF_SELFTEST shell.url=${shell.browser.url} origin=$origin field=$field")
                if (origin != "https://aistudio.google.com" || field != "ok") ok = false

                // 3) Cookie 往返
                val seeded = cef.importCookies(listOf(CookieSeed("SAPISID", "test-value", ".google.com", "/", null, true)))
                val exported = cef.exportCookies()
                val found = exported.any { it.name == "SAPISID" && it.content == "test-value" }
                val header = cef.cookieHeader("https://aistudio.google.com/")
                emit("CEF_SELFTEST cookie.imported=$seeded exported=${exported.size} sapisid=$found header=$header")
                if (!found || !header.contains("SAPISID=test-value")) ok = false
                shell.close()
            }
        }
    } catch (error: Throwable) {
        ok = false
        emit("CEF_SELFTEST ERROR ${error.javaClass.simpleName}: ${error.message}")
        error.printStackTrace()
    }
    emit(if (ok) "CEF_SELFTEST OK" else "CEF_SELFTEST FAIL")
    // CEF 线程存活，自检独立进程直接退出
    kotlin.system.exitProcess(if (ok) 0 else 1)
}
