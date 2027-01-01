package com.gggateway.desktop

import com.gggateway.desktop.proxy.ProxyConfig
import com.gggateway.desktop.proxy.ProxyDns
import com.gggateway.desktop.proxy.ProxyGeoIp
import com.gggateway.desktop.proxy.ProxyGroup
import com.gggateway.desktop.proxy.ProxyMode
import com.gggateway.desktop.proxy.ProxyNode
import com.gggateway.desktop.proxy.ProxyRoutingCodec
import com.gggateway.desktop.proxy.ProxyRule
import com.gggateway.desktop.proxy.ProxySubscriptionContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/** 一个本地保存的代理订阅：节点、策略组、规则、DNS 与当前模式/选择互不合并。 */
internal data class ProxySubscription(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val url: String = "",
    val nodes: List<ProxyNode> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<ProxyRule> = emptyList(),
    val dns: ProxyDns? = null,
    val mode: ProxyMode = ProxyMode.RULE,
    val selectedTag: String = "",
    val autoSelect: Boolean = true,
    val updatedAt: Long = 0L,
) {
    val content: ProxySubscriptionContent get() = ProxySubscriptionContent(nodes, groups, rules, dns)
    val hasRules: Boolean get() = rules.isNotEmpty()

    /** 规则模式但订阅没有可用规则时退回全局代理。 */
    val effectiveMode: ProxyMode get() = if (mode == ProxyMode.RULE && hasRules) ProxyMode.RULE else ProxyMode.GLOBAL

    val highlightedTag: String
        get() = if (effectiveMode == ProxyMode.RULE && autoSelect) "" else {
            selectedTag.takeIf { tag -> nodes.any { it.tag == tag } } ?: nodes.firstOrNull()?.tag.orEmpty()
        }

    val selected: ProxyNode? get() = nodes.firstOrNull { it.tag == selectedTag } ?: nodes.firstOrNull()

    val modeLabel: String
        get() = if (effectiveMode == ProxyMode.RULE) {
            if (autoSelect) "规则模式 · 自动选择（策略组择优）" else "规则模式 · 节点：" + (selected?.tag ?: "自动选择")
        } else {
            "全局模式 · 节点：" + selected?.tag.orEmpty()
        }

    val targetLabel: String
        get() = listOf(name.trim(), modeLabel).filter { it.isNotBlank() }.joinToString(" · ")
}

/** 桌面端 sing-box 配置后处理：TUN 入站（auto_route / strict_route）+ 本地 mixed 入站 + DNS 劫持。 */
internal object DesktopSingBoxConfig {
    fun decorate(baseJson: String, tun: Boolean, mixedPort: Int): String {
        val root = JSONObject(baseJson)
        val inbounds = JSONArray()
        if (tun) {
            val tunObj = JSONObject()
                .put("type", "tun")
                .put("tag", "tun-in")
                // 同时配置 IPv4 / IPv6，保证双栈网络下不会绕过隧道
                .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
                .put("mtu", 1500)
                .put("auto_route", true)
                .put("strict_route", true)
                .put("stack", "mixed")
            inbounds.put(tunObj)
        }
        inbounds.put(
            JSONObject()
                .put("type", "mixed")
                .put("tag", "mixed-in")
                .put("listen", "127.0.0.1")
                .put("listen_port", mixedPort),
        )
        root.put("inbounds", inbounds)

        if (tun) {
            val route = root.optJSONObject("route") ?: JSONObject()
            val rules = route.optJSONArray("rules") ?: JSONArray()
            val merged = JSONArray()
            // TUN 抓到的 DNS 请求交给 sing-box 内置 DNS 分流
            merged.put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            for (i in 0 until rules.length()) merged.put(rules.opt(i))
            route.put("rules", merged)
            route.put("auto_detect_interface", true)
            root.put("route", route)
        }
        return root.toString()
    }
}

/**
 * 桌面端代理管理器：
 * - 订阅（Clash YAML）解析、保存、切换；
 * - 生成 sing-box 配置并管理本机 sing-box.exe 子进程（TUN 全局代理 + 127.0.0.1 mixed 本地端口）；
 * - 自动下载官方 sing-box Windows 内核（或通过环境变量 HXQ_SINGBOX_PATH 指定）。
 */
internal class DesktopProxyManager(private val scope: CoroutineScope, private val paths: DesktopPaths) {

    private val json = JSONObject()

    val subscriptions = MutableStateFlow<List<ProxySubscription>>(emptyList())
    val activeId = MutableStateFlow("")
    val current = MutableStateFlow<ProxySubscription?>(null)

    val running = MutableStateFlow(false)
    val busy = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    val tunEnabled = MutableStateFlow(true)
    val mixedPort = MutableStateFlow(2080)
    val isAdmin = MutableStateFlow(false)

    private var process: Process? = null
    private val expectedStop = AtomicBoolean(false)
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()

    init {
        isAdmin.value = detectAdmin()
        load()
    }

    private fun detectAdmin(): Boolean {
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return true
        return runCatching {
            val p = ProcessBuilder("net", "session").redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        }.getOrDefault(false)
    }

    // ---------------- 持久化 ----------------

    private fun load() {
        val file = paths.proxySubscriptionsFile
        if (!file.isFile) {
            refreshCurrent()
            return
        }
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val list = mutableListOf<ProxySubscription>()
            val arr = root.optJSONArray("subs") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val nodes = runCatching { ProxyConfig.decodeNodes(obj.optString("nodes")) }.getOrDefault(emptyList())
                if (nodes.isEmpty()) continue
                val (groups, rules, dns) = ProxyRoutingCodec.decode(obj.optString("routing"))
                list += ProxySubscription(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = obj.optString("name"),
                    url = obj.optString("url"),
                    nodes = nodes,
                    groups = groups,
                    rules = rules,
                    dns = dns,
                    mode = ProxyMode.fromId(obj.optString("mode")),
                    selectedTag = obj.optString("selectedTag"),
                    autoSelect = obj.optBoolean("autoSelect", true),
                    updatedAt = obj.optLong("updatedAt", 0L),
                )
            }
            subscriptions.value = list
            val active = root.optString("active")
            activeId.value = if (list.any { it.id == active }) active else list.firstOrNull()?.id.orEmpty()
            refreshCurrent()
        }.onFailure {
            message.value = "读取本地代理订阅失败：${it.message ?: it.javaClass.simpleName}"
        }
    }

    private fun save() {
        runCatching {
            val root = JSONObject()
            root.put("active", activeId.value)
            root.put("v", 1)
            val arr = JSONArray()
            subscriptions.value.forEach { sub ->
                arr.put(
                    JSONObject()
                        .put("id", sub.id)
                        .put("name", sub.name)
                        .put("url", sub.url)
                        .put("mode", sub.mode.id)
                        .put("selectedTag", sub.selectedTag)
                        .put("autoSelect", sub.autoSelect)
                        .put("updatedAt", sub.updatedAt)
                        .put("nodes", ProxyConfig.encodeNodes(sub.nodes))
                        .put("routing", ProxyRoutingCodec.encode(sub.groups, sub.rules, sub.dns)),
                )
            }
            root.put("subs", arr)
            val file = paths.proxySubscriptionsFile
            val tmp = File(file.parentFile, "subscriptions.json.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { message.value = "保存代理订阅失败：${it.message ?: it.javaClass.simpleName}" }
    }

    fun refreshCurrent() {
        val sub = subscriptions.value.firstOrNull { it.id == activeId.value }
        current.value = sub
    }

    // ---------------- 订阅拉取与解析 ----------------

    private data class FetchedSubscription(val body: String, val name: String)

    private fun fetch(url: String): FetchedSubscription {
        val target = URL(url.trim())
        require(target.protocol == "http" || target.protocol == "https") { "订阅地址必须以 http:// 或 https:// 开头" }
        val connection = (target.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ClashMetaForAndroid/2.11.0")
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(160).orEmpty()
                error("订阅下载失败（HTTP $code）" + if (detail.isNotBlank()) "：$detail" else "")
            }
            val name = nameFromHeaders(connection.getHeaderField("profile-title"), connection.getHeaderField("content-disposition"))
            val body = connection.inputStream.use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    total += read
                    if (total > 4 * 1024 * 1024) error("订阅内容超过 4 MB，已中止")
                    buffer.write(chunk, 0, read)
                }
                String(buffer.toByteArray(), Charsets.UTF_8)
            }
            return FetchedSubscription(body, name)
        } finally {
            connection.disconnect()
        }
    }

    private fun nameFromHeaders(profileTitle: String?, contentDisposition: String?): String {
        val title = parseProfileTitle(profileTitle)
        if (title.isNotEmpty()) return title
        return parseDispositionName(contentDisposition)
    }

    private fun parseProfileTitle(raw: String?): String {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.startsWith("base64:", ignoreCase = true)) {
            val bytes = runCatching { Base64.getMimeDecoder().decode(text.substring(7).trim()) }.getOrNull() ?: return ""
            text = String(bytes, Charsets.UTF_8)
        } else if (text.contains('%')) {
            text = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
        }
        return sanitizeName(text)
    }

    private fun parseDispositionName(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)''([^;]+)").find(text)?.let { match ->
            val decoded = runCatching { URLDecoder.decode(match.groupValues[1].trim(), "UTF-8") }.getOrNull()
            if (!decoded.isNullOrBlank()) return sanitizeName(decoded)
        }
        Regex("filename\\s*=\\s*\"([^\"]+)\"").find(text)?.let { return sanitizeName(it.groupValues[1]) }
        Regex("filename\\s*=\\s*([^;]+)").find(text)?.let { return sanitizeName(it.groupValues[1]) }
        return ""
    }

    private fun sanitizeName(raw: String): String {
        val flattened = raw.filterNot { it.isISOControl() }.replace(Regex("\\s+"), " ").trim()
        if (flattened.isEmpty()) return ""
        return flattened.replace(Regex("(?i)\\.(ya?ml|txt|conf)$"), "").trim().take(40).trim()
    }

    private fun hostOf(url: String): String = runCatching { URL(url.trim()).host }.getOrDefault("").removePrefix("www.")

    /** 添加新订阅或更新同 URL 订阅，并设为当前启用。返回该订阅。 */
    suspend fun addSubscription(url: String, nameHint: String = ""): ProxySubscription = withContext(Dispatchers.IO) {
        val link = url.trim()
        require(link.isNotEmpty()) { "请输入订阅链接" }
        busy.value = true
        try {
            val fetched = fetch(link)
            val parsed = ProxyConfig.parseSubscription(fetched.body)
            val existing = subscriptions.value.firstOrNull { it.url == link }
            val autoName = hostOf(link)
            val given = sanitizeName(nameHint)
            val name = given.ifEmpty {
                if (existing != null && existing.name.isNotBlank() && existing.name != hostOf(existing.url)) existing.name
                else fetched.name.ifEmpty { autoName }
            }
            val nodes = parsed.nodes
            val now = System.currentTimeMillis()
            val updated: ProxySubscription
            if (existing != null) {
                val tagStillValid = existing.selectedTag.takeIf { old -> nodes.any { it.tag == old } } ?: nodes.first().tag
                updated = existing.copy(
                    name = if (given.isNotBlank() || (existing.name.isBlank() || existing.name == hostOf(existing.url))) name else existing.name,
                    nodes = nodes,
                    groups = parsed.groups,
                    rules = parsed.rules,
                    dns = parsed.dns,
                    selectedTag = tagStillValid,
                    updatedAt = now,
                )
                subscriptions.value = subscriptions.value.map { if (it.id == existing.id) updated else it }
            } else {
                updated = ProxySubscription(
                    name = name.ifEmpty { autoName },
                    url = link,
                    nodes = nodes,
                    groups = parsed.groups,
                    rules = parsed.rules,
                    dns = parsed.dns,
                    mode = ProxyMode.RULE,
                    selectedTag = nodes.first().tag,
                    autoSelect = true,
                    updatedAt = now,
                )
                subscriptions.value = subscriptions.value + updated
            }
            activeId.value = updated.id
            save()
            refreshCurrent()
            val extras = buildList {
                if (parsed.infoNodesSkipped > 0) add("忽略信息节点 ${parsed.infoNodesSkipped} 个")
                if (parsed.unsupportedRules > 0) add("忽略不支持规则 ${parsed.unsupportedRules} 条")
            }
            message.value = "订阅已就绪：${updated.name} · ${nodes.size} 个节点" + if (extras.isNotEmpty()) "（${extras.joinToString("，")}）" else ""
            updated
        } finally {
            busy.value = false
        }
    }

    suspend fun refreshSubscription(id: String = activeId.value) = withContext(Dispatchers.IO) {
        val sub = subscriptions.value.firstOrNull { it.id == id } ?: error("找不到该订阅")
        require(sub.url.isNotBlank()) { "这个订阅没有保存链接" }
        addSubscription(sub.url, sub.name)
        restartIfRunning()
    }

    suspend fun activate(id: String) = withContext(Dispatchers.IO) {
        if (subscriptions.value.none { it.id == id }) return@withContext
        activeId.value = id
        save()
        refreshCurrent()
        restartIfRunning()
    }

    suspend fun removeSubscription(id: String) = withContext(Dispatchers.IO) {
        subscriptions.value = subscriptions.value.filterNot { it.id == id }
        if (activeId.value == id) activeId.value = subscriptions.value.firstOrNull()?.id.orEmpty()
        save()
        refreshCurrent()
        if (current.value == null) stopProxy() else restartIfRunning()
    }

    suspend fun setMode(mode: ProxyMode) = withContext(Dispatchers.IO) {
        updateActive { it.copy(mode = mode) }
        if (mode == ProxyMode.RULE) updateActive { it.copy(autoSelect = true) }
        persistAndRestart()
    }

    suspend fun selectNode(tag: String) = withContext(Dispatchers.IO) {
        updateActive { sub ->
            if (sub.nodes.none { it.tag == tag }) sub
            else sub.copy(selectedTag = tag, autoSelect = false)
        }
        persistAndRestart()
    }

    suspend fun setAutoSelect(auto: Boolean) = withContext(Dispatchers.IO) {
        updateActive { it.copy(autoSelect = auto) }
        persistAndRestart()
    }

    private fun updateActive(change: (ProxySubscription) -> ProxySubscription) {
        val id = activeId.value
        subscriptions.value = subscriptions.value.map { if (it.id == id) change(it) else it }
        refreshCurrent()
    }

    private suspend fun persistAndRestart() {
        save()
        restartIfRunning()
    }

    suspend fun setTunEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        if (tunEnabled.value == enabled) return@withContext
        tunEnabled.value = enabled
        restartIfRunning()
    }

    // ---------------- sing-box 内核与进程 ----------------

    private val githubMirrors = listOf("", "https://gh-proxy.com/")

    /** 依次尝试直连与镜像下载到目标文件；全部失败抛出最后一个异常。 */
    private fun downloadTo(url: String, dest: File) {
        var lastError: Exception? = null
        for (prefix in githubMirrors) {
            val candidate = prefix + url
            try {
                http.newCall(Request.Builder().url(candidate).header("User-Agent", "huixingqiao-desktop").build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    resp.body?.byteStream()?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                }
                if (dest.isFile && dest.length() > 0L) return
                error("响应为空")
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: error("download failed")
    }

    /** sing-box 官方 Windows 包不含 wintun.dll（TUN 虚拟网卡驱动），缺失时从 wintun.net 补齐。 */
    private fun ensureWintun(): Boolean {
        val dll = File(paths.singBoxDir, "wintun.dll")
        if (dll.isFile && dll.length() > 0L) return true
        return runCatching {
            // 支持离线：HXQ_WINTUN_ZIP 指向本地 wintun-*.zip 时不再联网
            val localZip = System.getenv("HXQ_WINTUN_ZIP")?.trim().orEmpty().takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
            val tmp = localZip ?: File(paths.singBoxDir, "wintun.zip")
            if (localZip == null) downloadTo("https://www.wintun.net/builds/wintun-0.14.1.zip", tmp)
            ZipInputStream(tmp.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.replace('\\', '/').endsWith("amd64/wintun.dll", ignoreCase = true)) {
                        dll.outputStream().use { zis.copyTo(it) }
                        break
                    }
                }
            }
            if (localZip == null) tmp.delete()
            dll.isFile && dll.length() > 0L
        }.getOrDefault(false)
    }

    private suspend fun ensureCore(): Boolean = withContext(Dispatchers.IO) {
        val exe = paths.singBoxExe
        if (exe.isFile && exe.length() > 0L) {
            // 旧版本/离线拷贝可能只有 sing-box.exe 而没有 wintun.dll，TUN 启动前补齐
            if (!File(paths.singBoxDir, "wintun.dll").isFile) ensureWintun()
            return@withContext true
        }
        val envPath = System.getenv("HXQ_SINGBOX_PATH")?.trim().orEmpty()
        if (envPath.isNotEmpty()) {
            val src = File(envPath)
            if (!src.isFile) {
                message.value = "HXQ_SINGBOX_PATH 指向的文件不存在：$envPath"
                return@withContext false
            }
            val hasWintun = File(src.parentFile, "wintun.dll").isFile
            runCatching {
                src.copyTo(exe, overwrite = true)
                for (extra in listOf("wintun.dll", "libcronet.dll")) {
                    File(src.parentFile, extra).takeIf { it.isFile }?.copyTo(File(paths.singBoxDir, extra), overwrite = true)
                }
            }.onFailure { message.value = "复制 sing-box 内核失败：${it.message}"; return@withContext false }
            if (!hasWintun) ensureWintun()
            return@withContext true
        }
        // 支持离线安装：HXQ_SINGBOX_ZIP 指向本地 sing-box-*-windows-amd64.zip 时跳过联网下载
        val localZip = System.getenv("HXQ_SINGBOX_ZIP")?.trim().orEmpty().takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        if (localZip != null) {
            message.value = "正在从本地压缩包安装 sing-box 内核：${localZip.name}…"
        } else {
            message.value = "首次使用：正在下载 sing-box 内核（约 30 MB，失败会自动尝试镜像）…"
        }
        try {
            var tag = "v1.14.11"
            var zipUrl = "https://github.com/SagerNet/sing-box/releases/download/$tag/sing-box-${tag.removePrefix("v")}-windows-amd64.zip"
            if (localZip == null) runCatching {
                val release = http.newCall(
                    Request.Builder().url("https://api.github.com/repos/SagerNet/sing-box/releases/latest")
                        .header("User-Agent", "huixingqiao-desktop").build(),
                ).execute().use { resp ->
                    if (!resp.isSuccessful) error("GitHub API HTTP ${resp.code}")
                    JSONObject(resp.body?.string().orEmpty())
                }
                val latestTag = release.optString("tag_name")
                val assets = release.optJSONArray("assets") ?: JSONArray()
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val n = a.optString("name")
                    if (n.startsWith("sing-box-") && n.endsWith("windows-amd64.zip")) {
                        tag = latestTag
                        zipUrl = a.optString("browser_download_url")
                        break
                    }
                }
            }.onFailure { /* 使用内置回退版本 */ }
            val tmpZip = localZip ?: File(paths.singBoxDir, "sing-box.zip")
            if (localZip != null) {
                tag = Regex("sing-box-(\\d+(?:\\.\\d+)+)").find(localZip.name)?.groupValues?.get(1)?.let { "v$it" } ?: "本地压缩包"
            } else {
                downloadTo(zipUrl, tmpZip)
            }
            var foundExe = false
            var foundWintun = false
            ZipInputStream(tmpZip.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val fileName = entry.name.substringAfterLast('/').lowercase()
                    if (fileName == "sing-box.exe" || fileName == "wintun.dll" || fileName == "libcronet.dll") {
                        val out = File(paths.singBoxDir, fileName)
                        out.outputStream().use { zis.copyTo(it) }
                        if (fileName == "sing-box.exe") foundExe = true
                        if (fileName == "wintun.dll") foundWintun = true
                    }
                }
            }
            if (localZip == null) tmpZip.delete()
            if (!foundExe) error("下载的压缩包中没有 sing-box.exe")
            val hasWintun = foundWintun || ensureWintun()
            message.value = "sing-box 内核已就绪（$tag）" + if (hasWintun) "" else "（wintun.dll 获取失败，TUN 可能无法启动）"
            true
        } catch (error: Exception) {
            message.value = "获取 sing-box 内核失败：${error.message ?: error.javaClass.simpleName}（也可手动下载 sing-box Windows 版，把 sing-box.exe 与 wintun.dll 放到 ${paths.singBoxDir.absolutePath}，或用 HXQ_SINGBOX_PATH 指定）"
            false
        }
    }

    private fun buildConfig(sub: ProxySubscription): String {
        val base = ProxyConfig.buildSingBoxConfig(
            sub = sub.content,
            mode = sub.effectiveMode,
            selectedTag = sub.selected?.tag,
            autoSelect = sub.autoSelect,
            geoipPath = ProxyGeoIp.ensure(paths.proxyDir),
        )
        return DesktopSingBoxConfig.decorate(base, tun = tunEnabled.value, mixedPort = mixedPort.value)
    }

    private fun runCheck(): String? {
        val p = ProcessBuilder(paths.singBoxExe.absolutePath, "check", "-c", paths.singBoxConfigFile.absolutePath)
            .directory(paths.singBoxDir)
            .redirectErrorStream(true)
            .start()
        val output = p.inputStream.bufferedReader().use { it.readText() }
        val code = p.waitFor()
        return if (code == 0) null else output.trim().takeLast(600).ifEmpty { "exit=$code" }
    }

    private fun tailLog(chars: Int = 600): String {
        val file = paths.singBoxLogFile
        if (!file.isFile) return ""
        return runCatching {
            val text = file.readText(Charsets.UTF_8).trim()
            if (text.length <= chars) text else text.takeLast(chars)
        }.getOrDefault("").lines().takeLast(6).joinToString(" | ")
    }

    private fun stopInternal() {
        expectedStop.set(true)
        val p = process
        process = null
        running.value = false
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
        }
    }

    suspend fun startProxy(): Boolean = withContext(Dispatchers.IO) {
        if (running.value) return@withContext true
        if (busy.value) return@withContext false
        busy.value = true
        try {
            val sub = current.value ?: run { message.value = "请先添加代理订阅"; return@withContext false }
            if (sub.nodes.isEmpty()) { message.value = "当前订阅没有可用节点"; return@withContext false }
            if (tunEnabled.value && !isAdmin.value) {
                message.value = "TUN 模式需要管理员权限：请关闭 TUN 仅使用本地混合端口，或右键以管理员身份重新运行本应用"
                return@withContext false
            }
            if (!ensureCore()) return@withContext false
            val config = buildConfig(sub)
            paths.singBoxConfigFile.writeText(config, Charsets.UTF_8)
            val check = runCheck()
            if (check != null) {
                message.value = "sing-box 配置校验未通过：$check"
                return@withContext false
            }
            paths.singBoxLogFile.writeText("")
            expectedStop.set(false)
            val pb = ProcessBuilder(
                paths.singBoxExe.absolutePath, "run",
                "-c", paths.singBoxConfigFile.absolutePath,
                "-D", paths.singBoxDir.absolutePath,
            )
                .directory(paths.singBoxDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(paths.singBoxLogFile))
            val p = pb.start()
            process = p
            running.value = true
            message.value = if (tunEnabled.value) {
                "代理已启动 · TUN 全局模式（系统流量经隧道）· 混合端口 127.0.0.1:${mixedPort.value}"
            } else {
                "代理已启动 · 本地混合端口 127.0.0.1:${mixedPort.value}（HTTP / SOCKS5，未启用 TUN）"
            }
            scope.launch {
                val code = withContext(Dispatchers.IO) { runCatching { p.waitFor() }.getOrDefault(-1) }
                val wasCurrent = synchronized(this@DesktopProxyManager) {
                    if (process === p) {
                        process = null
                        running.value = false
                        true
                    } else false
                }
                if (wasCurrent && !expectedStop.get() && code != 0) {
                    val tail = tailLog()
                    message.value = "sing-box 已退出（退出码 $code）" + if (tail.isNotBlank()) "：$tail" else ""
                }
            }
            delay(900)
            val alive = p.isAlive
            if (!alive) {
                val tail = tailLog()
                if (message.value?.startsWith("sing-box 已退出") != true) {
                    message.value = "sing-box 启动失败" + if (tail.isNotBlank()) "：$tail" else "（请检查节点与权限）"
                }
            }
            alive
        } catch (error: Exception) {
            message.value = "启动代理失败：${error.message ?: error.javaClass.simpleName}"
            false
        } finally {
            busy.value = false
        }
    }

    suspend fun stopProxy() = withContext(Dispatchers.IO) {
        if (busy.value) return@withContext
        busy.value = true
        try {
            stopInternal()
            message.value = "代理已停止"
        } finally {
            busy.value = false
        }
    }

    private suspend fun restartIfRunning() {
        if (!running.value) return
        withContext(Dispatchers.IO) { stopInternal() }
        delay(250)
        startProxy()
    }

    fun shutdown() {
        stopInternal()
    }
}
