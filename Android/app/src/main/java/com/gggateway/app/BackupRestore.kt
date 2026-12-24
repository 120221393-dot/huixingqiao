package com.gggateway.app

import com.gggateway.gateway.GatewayPreferences
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 本地备份 / 恢复：把全部本地数据打包成一个 zip，或从 zip 解包恢复。
 *
 * 备份文件是明文（含密钥、cookie），只用于本机迁移，切勿上传或转发。
 *
 * zip 结构：
 *   manifest.json    格式标识与创建时间
 *   settings.json    解密后的 [GatewayPreferences]（密钥/账户/凭证/设置）
 *   proxy.json       多订阅原始 JSON（[ProxyStore] 存储格式）
 *   data/...         调用记录、运行日志、抓包、模型配额等文件
 */
internal object BackupRestore {
    const val FORMAT = "hxq-backup"
    const val FORMAT_VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_SETTINGS = "settings.json"
    const val ENTRY_PROXY = "proxy.json"
    const val DATA_PREFIX = "data/"

    val codec: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    fun manifestJson(createdAt: Long): String = JSONObject()
        .put("format", FORMAT)
        .put("version", FORMAT_VERSION)
        .put("app", "huixingqiao")
        .put("createdAt", createdAt)
        .toString()

    fun writeTextEntry(zip: ZipOutputStream, name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    fun addFile(zip: ZipOutputStream, zipPath: String, file: File) {
        if (!file.isFile) return
        zip.putNextEntry(ZipEntry(zipPath))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    fun addDir(zip: ZipOutputStream, zipDir: String, dir: File) {
        val files = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in files) {
            if (child.isDirectory) addDir(zip, "$zipDir/${child.name}", child)
            else if (child.isFile) addFile(zip, "$zipDir/${child.name}", child)
        }
    }

    class Unpacked(
        val settings: GatewayPreferences,
        val proxy: String,
        val staging: File,
    )

    fun unpack(input: InputStream, staging: File): Unpacked {
        var settings: GatewayPreferences? = null
        var proxy: String? = null
        staging.mkdirs()
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                when {
                    entry.name == ENTRY_SETTINGS ->
                        settings = codec.decodeFromString<GatewayPreferences>(zip.readBytes().decodeToString())
                    entry.name == ENTRY_PROXY ->
                        proxy = zip.readBytes().decodeToString()
                    entry.name.startsWith(DATA_PREFIX) -> {
                        val rel = entry.name.removePrefix(DATA_PREFIX)
                        if (rel.isNotBlank() && !rel.contains("..")) {
                            val target = File(staging, rel)
                            target.parentFile?.mkdirs()
                            target.outputStream().use { out -> zip.copyTo(out) }
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return Unpacked(
            settings = settings ?: throw IllegalArgumentException("备份文件缺少设置数据"),
            proxy = proxy ?: throw IllegalArgumentException("备份文件缺少订阅数据"),
            staging = staging,
        )
    }
}
