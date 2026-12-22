package com.gggateway.app

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** 应用内下载 APK 并触发系统安装器安装。下载走系统 DownloadManager，无需存储权限（minSdk 29）。 */
internal class AppUpdateInstaller(private val context: Context) {
    private val downloadManager = context.getSystemService(DownloadManager::class.java)

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Progress(val percent: Int) : DownloadState
        data object Completed : DownloadState
        data class Failed(val reason: String) : DownloadState
    }

    fun enqueue(apkUrl: String, version: String): Long {
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("汇星桥 v$version")
            .setDescription("正在下载更新，完成后可安装")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "汇星桥-v$version.apk")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
        return downloadManager.enqueue(request)
    }

    fun stateFlow(downloadId: Long): Flow<DownloadState> = flow {
        while (true) {
            val state = queryState(downloadId)
            emit(state)
            if (state is DownloadState.Completed || state is DownloadState.Failed) break
            delay(400)
        }
    }

    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.packageManager.canRequestPackageInstalls()
        else true

    fun openUnknownSourcesSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    fun install(downloadId: Long) {
        val uri = downloadManager.getUriForDownloadedFile(downloadId) ?: return
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }

    private fun queryState(downloadId: Long): DownloadState {
        val query = DownloadManager.Query().setFilterById(downloadId)
        val cursor = try {
            downloadManager.query(query)
        } catch (_: Exception) {
            return DownloadState.Failed("无法查询下载状态")
        }
        cursor.use {
            if (!it.moveToFirst()) return DownloadState.Idle
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            return when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> DownloadState.Completed
                DownloadManager.STATUS_FAILED -> DownloadState.Failed("下载失败（代码 $reason）")
                DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED, DownloadManager.STATUS_PENDING -> {
                    val percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
                    DownloadState.Progress(percent)
                }
                else -> DownloadState.Idle
            }
        }
    }
}
