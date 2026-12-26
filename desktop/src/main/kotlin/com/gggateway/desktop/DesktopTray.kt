package com.gggateway.desktop

import com.gggateway.gateway.GatewayPhase
import java.awt.Image
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ActionListener
import javax.imageio.ImageIO

/**
 * Windows 系统托盘：显示主窗口、启动/停止本地网关、退出。
 * 由 Compose 侧创建并持有，退出或窗口销毁时调用 [dispose] 移除图标。
 */
internal class DesktopTray(
    private val runtime: DesktopRuntime,
    private val onShow: () -> Unit,
    private val onExit: () -> Unit,
) {
    private var icon: TrayIcon? = null

    /** 安装托盘图标；系统不支持托盘时返回 false（此时关闭窗口应直接退出）。 */
    fun install(): Boolean {
        if (!SystemTray.isSupported()) return false
        val image = loadIcon() ?: return false
        val popup = PopupMenu()
        val showItem = MenuItem("显示主窗口")
        val gatewayItem = MenuItem("启动 / 停止本地网关")
        val exitItem = MenuItem("退出")
        popup.add(showItem)
        popup.add(gatewayItem)
        popup.addSeparator()
        popup.add(exitItem)
        showItem.addActionListener { onShow() }
        gatewayItem.addActionListener {
            if (runtime.gateway.phase.value == GatewayPhase.RUNNING) runtime.stopGateway() else runtime.startGateway()
        }
        exitItem.addActionListener { onExit() }
        // 双击/单击托盘图标显示主窗口（Windows 上双击触发 action）
        val action = ActionListener { onShow() }
        val trayIcon = TrayIcon(image, "汇星桥 Desktop", popup).apply {
            isImageAutoSize = true
            addActionListener(action)
        }
        return runCatching {
            SystemTray.getSystemTray().add(trayIcon)
            icon = trayIcon
            true
        }.getOrDefault(false)
    }

    fun dispose() {
        icon?.let { trayIcon ->
            runCatching { SystemTray.getSystemTray().remove(trayIcon) }
        }
        icon = null
    }

    private fun loadIcon(): Image? = runCatching {
        val stream = DesktopTray::class.java.getResourceAsStream("/assets/app-icon.png") ?: return null
        stream.use { ImageIO.read(it) }
    }.getOrNull()
}
