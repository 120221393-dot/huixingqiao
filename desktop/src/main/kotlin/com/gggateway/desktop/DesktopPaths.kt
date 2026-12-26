package com.gggateway.desktop

import java.io.File

/** 桌面端本地数据目录：默认 %APPDATA%/HuixingqiaoDesktop，可用 HXQ_DESKTOP_HOME 覆盖（测试/便携模式）。 */
internal object DesktopPaths {
    val root: File = run {
        val override = System.getProperty("hxq.home")?.trim().orEmpty()
            .ifEmpty { System.getenv("HXQ_DESKTOP_HOME")?.trim().orEmpty() }
        val base = override.ifEmpty {
            val appData = System.getenv("APPDATA")?.trim().orEmpty()
            if (appData.isNotEmpty()) File(appData, "HuixingqiaoDesktop").absolutePath
            else File(System.getProperty("user.home"), ".huixingqiao-desktop").absolutePath
        }
        File(base).also { it.mkdirs() }
    }

    val settingsFile: File get() = File(root, "settings.json")

    private val dataDir: File get() = File(root, "data").apply { mkdirs() }
    val invocationsDir: File get() = File(dataDir, "invocations").apply { mkdirs() }
    val logsDir: File get() = File(dataDir, "runtime-logs").apply { mkdirs() }
    val capturesDir: File get() = File(dataDir, "captures").apply { mkdirs() }
    val quotaFile: File get() = File(dataDir, "model-quotas.json")

    val proxyDir: File get() = File(root, "proxy").apply { mkdirs() }
    val proxySubscriptionsFile: File get() = File(proxyDir, "subscriptions.json")
    val singBoxConfigFile: File get() = File(proxyDir, "sing-box.json")
    val singBoxLogFile: File get() = File(proxyDir, "sing-box.log")
    val singBoxDir: File get() = File(proxyDir, "sing-box").apply { mkdirs() }
    val singBoxExe: File get() = File(singBoxDir, "sing-box.exe")
}
