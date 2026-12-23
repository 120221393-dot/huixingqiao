package com.gggateway.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gggateway.gateway.ReleaseUpdateCoordinator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 「发现新版本」弹窗：支持应用内下载（自动探测可用下载源 / 失败切换镜像）→ 下载完成自动拉起系统安装器。 */
@Composable
internal fun UpdateAvailableDialog(
    prompt: ReleaseUpdateCoordinator.Prompt,
    checker: AppUpdateChecker,
    installer: AppUpdateInstaller,
) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var downloadId by remember { mutableStateOf<Long?>(null) }
    var state by remember { mutableStateOf<AppUpdateInstaller.DownloadState>(AppUpdateInstaller.DownloadState.Idle) }
    var picking by remember { mutableStateOf(false) }
    var sourceLabel by remember { mutableStateOf<String?>(null) }

    fun startDownload() {
        if (prompt.apkUrl.isBlank()) return
        scope.launch {
            var excluded = emptySet<String>()
            val candidates = UpdateSources.candidates(prompt.apkUrl)
            state = AppUpdateInstaller.DownloadState.Idle
            while (true) {
                picking = true
                val url = installer.pickDownloadUrl(prompt.apkUrl, excluded)
                picking = false
                if (url == null) {
                    state = AppUpdateInstaller.DownloadState.Failed(
                        if (excluded.isEmpty()) "无法连接更新下载源，请检查网络后重试" else "下载失败（已尝试全部下载源），请检查网络或稍后重试",
                    )
                    break
                }
                sourceLabel = UpdateSources.label(url)
                val id = try {
                    installer.enqueue(url, prompt.version)
                } catch (error: Exception) {
                    excluded = excluded + url
                    if (candidates.all { it in excluded }) {
                        state = AppUpdateInstaller.DownloadState.Failed("无法创建下载任务：${error.message ?: "未知错误"}")
                        break
                    }
                    continue
                }
                downloadId = id
                var failed: AppUpdateInstaller.DownloadState.Failed? = null
                installer.stateFlow(id).collect { update ->
                    if (update is AppUpdateInstaller.DownloadState.Failed) {
                        failed = update
                    } else if (update !is AppUpdateInstaller.DownloadState.Idle) {
                        state = update
                    }
                }
                val failure = failed ?: break
                excluded = excluded + url
                if (candidates.all { it in excluded }) {
                    state = AppUpdateInstaller.DownloadState.Failed("${failure.reason}（已尝试全部下载源）")
                    break
                }
            }
        }
    }

    LaunchedEffect(state) {
        val current = state
        if (current is AppUpdateInstaller.DownloadState.Completed && installer.canInstallPackages()) {
            downloadId?.let { installer.install(it) }
            checker.ignoreForSession(prompt.version)
        }
    }

    AlertDialog(
        onDismissRequest = { checker.ignoreForSession(prompt.version) },
        title = { Text("发现新版本 v${prompt.version}") },
        text = {
            Column {
                Text("当前版本 v${prompt.installedVersion}。")
                when (val s = state) {
                    is AppUpdateInstaller.DownloadState.Idle -> {
                        if (prompt.apkUrl.isBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "未提供直接下载地址，可前往发布页手动下载。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (picking) {
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text("正在检测可用的下载源…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    is AppUpdateInstaller.DownloadState.Progress -> {
                        Spacer(Modifier.height(12.dp))
                        if (s.percent >= 0) {
                            LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text("正在下载 ${s.percent}%", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text("正在下载…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    is AppUpdateInstaller.DownloadState.Completed -> {
                        Spacer(Modifier.height(12.dp))
                        Text("下载完成，正在准备安装…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    is AppUpdateInstaller.DownloadState.Failed -> {
                        Spacer(Modifier.height(12.dp))
                        Text(s.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (sourceLabel != null && state !is AppUpdateInstaller.DownloadState.Completed) {
                    Spacer(Modifier.height(4.dp))
                    Text("下载源：${sourceLabel}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                when (val s = state) {
                    is AppUpdateInstaller.DownloadState.Completed -> {
                        if (!installer.canInstallPackages()) {
                            TextButton(onClick = { installer.openUnknownSourcesSettings() }) {
                                Text("去开启「安装未知应用」", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    is AppUpdateInstaller.DownloadState.Failed -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { checker.skip(prompt.version) }) { Text("跳过此版本") }
                            TextButton(onClick = { checker.ignoreForSession(prompt.version) }) { Text("本次忽略") }
                            TextButton(onClick = {
                                state = AppUpdateInstaller.DownloadState.Idle
                                startDownload()
                            }) { Text("重试下载") }
                        }
                    }
                    else -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { checker.skip(prompt.version) }) { Text("跳过此版本") }
                            TextButton(onClick = { checker.ignoreForSession(prompt.version) }) { Text("本次忽略") }
                            if (state !is AppUpdateInstaller.DownloadState.Progress && !picking) {
                                if (prompt.apkUrl.isNotBlank()) {
                                    TextButton(onClick = { startDownload() }) {
                                        Text("下载更新", fontWeight = FontWeight.SemiBold)
                                    }
                                } else {
                                    TextButton(onClick = {
                                        checker.ignoreForSession(prompt.version)
                                        runCatching { uriHandler.openUri(prompt.url) }
                                    }) { Text("前往下载") }
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}
