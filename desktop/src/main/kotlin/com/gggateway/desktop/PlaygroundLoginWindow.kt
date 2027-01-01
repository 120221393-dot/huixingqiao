package com.gggateway.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.WindowConstants

/**
 * Playground（pg-）登录窗口：内嵌 Chromium 打开 Google AI Studio，
 * 用户登录后点击「完成登录」导出 Cookie 保存为账号。
 */
internal class PlaygroundLoginWindow(private val runtime: DesktopRuntime) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val frame = JFrame("Google AI Studio 登录 · 汇星桥")
    private val status = JLabel("正在准备内嵌 Chromium…")
    private val finishButton = JButton("完成登录")
    private val cancelButton = JButton("取消")
    private var page: DesktopChromium.Page? = null
    private var closed = false

    fun open() {
        frame.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        frame.layout = BorderLayout()
        finishButton.isEnabled = false
        status.text = "正在准备内嵌 Chromium 内核…"
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 10, 6)).apply {
            add(status)
            add(finishButton)
            add(cancelButton)
        }
        val placeholder = JLabel("正在加载 Chromium 内核（首次使用会自动下载，请稍候）…", SwingConstants.CENTER)
        frame.add(top, BorderLayout.NORTH)
        frame.add(placeholder, BorderLayout.CENTER)
        frame.setSize(1120, 800)
        frame.setLocationRelativeTo(null)
        frame.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosed(e: java.awt.event.WindowEvent) = cleanup()
        })
        finishButton.addActionListener { finish() }
        cancelButton.addActionListener { close() }
        frame.isVisible = true

        scope.launch {
            try {
                status.text = "正在准备内嵌 Chromium 内核…"
                val app = withContext(Dispatchers.IO) { runtime.chromium.ensureApp() }
                if (app == null) {
                    val detail = runtime.chromium.initError ?: "未知错误"
                    status.text = "内嵌 Chromium 初始化失败"
                    placeholder.text = "<html><center>内嵌 Chromium 初始化失败：<br/>$detail</center></html>"
                    runtime.playgroundMessage.value = "内嵌 Chromium 初始化失败：$detail"
                    return@launch
                }
                status.text = "正在打开 AI Studio…"
                val opened = runtime.chromium.openPage(runtime.chromium.playgroundLoginUrl(), null)
                page = opened
                runtime.chromium.awaitLoad(opened, 60_000)
                frame.remove(placeholder)
                frame.add(opened.uiComponent, BorderLayout.CENTER)
                frame.revalidate()
                frame.repaint()
                status.text = "请登录 Google AI Studio，完成后点「完成登录」"
                finishButton.isEnabled = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val message = error.message ?: error.javaClass.simpleName
                status.text = "打开登录页失败"
                placeholder.text = "<html><center>无法加载登录页：<br/>${message.take(300)}</center></html>"
                runtime.playgroundMessage.value = "打开 AI Studio 登录页失败：$message"
            }
        }
    }

    private fun finish() {
        finishButton.isEnabled = false
        cancelButton.isEnabled = false
        status.text = "正在读取登录 Cookie 并校验…"
        scope.launch {
            try {
                val cookies = withContext(Dispatchers.IO) { runtime.chromium.exportCookies() }
                val account = withContext(Dispatchers.IO) { runtime.savePlaygroundLogin(cookies) }
                status.text = "登录成功：${account.label}" + if (account.email.isNotBlank()) "（${account.email}）" else ""
                frame.isVisible = false
                frame.dispose()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val message = error.message ?: error.javaClass.simpleName
                runtime.playgroundMessage.value = "保存登录失败：$message"
                status.text = "保存失败：$message"
                finishButton.isEnabled = true
                cancelButton.isEnabled = true
            }
        }
    }

    private fun close() {
        frame.dispose()
    }

    private fun cleanup() {
        if (closed) return
        closed = true
        page?.let { runCatching { it.close() } }
        page = null
        scope.cancel()
        runtime.playgroundBusy.value = false
    }
}
