package com.gggateway.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.random.Random

/** 一个订阅的完整本地设置：节点、策略组、规则、DNS 与当前选择。 */
internal data class ProxySettings(
    val id: String = "",
    val name: String = "",
    val subscriptionUrl: String = "",
    val nodes: List<ProxyNode> = emptyList(),
    val selectedTag: String = "",
    val updatedAt: Long = 0L,
    val mode: ProxyMode = ProxyMode.RULE,
    val autoSelect: Boolean = true,
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<ProxyRule> = emptyList(),
    val dns: ProxyDns? = null,
) {
    val hasRules: Boolean get() = rules.isNotEmpty()

    /** 规则模式但订阅没有可用规则时退回全局代理。 */
    val effectiveMode: ProxyMode get() = if (mode == ProxyMode.RULE && hasRules) ProxyMode.RULE else ProxyMode.GLOBAL

    /** 列表里高亮选中的节点标签；规则模式 + 自动选择时为空（不指定单个节点）。 */
    val highlightedTag: String
        get() = if (effectiveMode == ProxyMode.RULE && autoSelect) {
            ""
        } else {
            selectedTag.takeIf { tag -> nodes.any { it.tag == tag } } ?: nodes.firstOrNull()?.tag.orEmpty()
        }

    val selected: ProxyNode? get() = nodes.firstOrNull { it.tag == selectedTag } ?: nodes.firstOrNull()

    /** 模式与出口描述（不含订阅名）。规则模式自动选择时注明由策略组择优。 */
    val modeLabel: String
        get() = if (effectiveMode == ProxyMode.RULE) {
            if (autoSelect) "规则模式 · 自动选择（策略组择优）" else "规则模式 · 节点：" + (selected?.tag ?: "自动选择")
        } else {
            "全局模式 · 节点：" + selected?.tag.orEmpty()
        }

    /** 连接状态 / 通知里显示的目标描述：订阅名 · 模式与出口。 */
    val targetLabel: String
        get() = listOf(name.trim(), modeLabel).filter { it.isNotBlank() }.joinToString(" · ")

    fun content(): ProxySubscriptionContent =
        ProxySubscriptionContent(nodes = nodes, groups = groups, rules = rules, dns = dns)
}

/**
 * 本地保存多个代理订阅，每个订阅的节点、策略组、规则、DNS、模式与节点选择各自独立保存，
 * 同一时刻只启用其中一个（当前订阅），互不合并。
 * 不保存任何密钥类凭据，只保存用户自己导入的订阅与节点配置。
 */
internal object ProxyStore {
    private const val PREFS = "gg_proxy_settings"
    private const val KEY_SUBS = "subscriptions_json"
    private const val SCHEMA = 2

    // v0.3.49 及更早的单订阅存储键，仅用于首次升级迁移。
    private const val KEY_URL = "subscription_url"
    private const val KEY_NODES = "nodes_json"
    private const val KEY_SELECTED = "selected_tag"
    private const val KEY_UPDATED = "updated_at"
    private const val KEY_MODE = "mode"
    private const val KEY_AUTO = "auto_select"
    private const val KEY_ROUTING = "routing_json"

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null
    private var activeId: String = ""

    private val _subscriptions = MutableStateFlow<List<ProxySettings>>(emptyList())
    val subscriptions: StateFlow<List<ProxySettings>> = _subscriptions.asStateFlow()

    /** 当前启用的订阅；没有订阅时为空对象（nodes 为空）。 */
    private val _state = MutableStateFlow(ProxySettings())
    val state: StateFlow<ProxySettings> = _state.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        appContext = app
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val stored = decodeAll(p.getString(KEY_SUBS, "").orEmpty())
        val subs = stored.first.toMutableList()
        var active = stored.second.takeIf { id -> id.isNotEmpty() && subs.any { it.id == id } }.orEmpty()
        if (subs.isEmpty()) {
            // 首次升级：把旧版单订阅迁移成订阅列表里的第一个订阅。
            val legacy = decodeLegacy(p)
            if (legacy != null) {
                subs += legacy
                active = legacy.id
            }
        }
        if (active.isEmpty()) active = subs.firstOrNull()?.id.orEmpty()
        activeId = active
        _subscriptions.value = subs
        _state.value = subs.firstOrNull { it.id == active } ?: ProxySettings()
        // 迁移或补全 activeId 后写回新结构。
        if (subs.isNotEmpty()) persist(subs, active)
    }

    /**
     * 新增一个订阅并立即设为当前订阅。若链接已存在，则更新已有订阅的内容并切到它。
     * 每个订阅相互独立，不会把节点合并进其它订阅。
     *
     * 名称优先级：本次手动填写的 [name] > 订阅响应头自带的名字 [remoteName] > 订阅域名。
     * 链接重复时：手填了新名字就改名；没填但原名称还是自动名（域名）且响应头带来真名，也一并更新。
     */
    fun addSubscription(
        url: String,
        content: ProxySubscriptionContent,
        name: String = "",
        remoteName: String = "",
    ): ProxySettings {
        val current = _subscriptions.value
        val cleanUrl = url.trim()
        val preferred = ProxySubscription.sanitizeName(name)
        val remote = ProxySubscription.sanitizeName(remoteName)
        val duplicate = current.firstOrNull { it.subscriptionUrl.trim() == cleanUrl }
        if (duplicate != null) {
            val renamed = when {
                preferred.isNotBlank() -> preferred
                remote.isNotBlank() && isAutoName(duplicate.name, duplicate.subscriptionUrl) -> remote
                else -> duplicate.name
            }
            if (renamed != duplicate.name) renameSubscription(duplicate.id, renamed)
            updateSubscription(duplicate.id, content, remote)
            activate(duplicate.id)
            return _subscriptions.value.first { it.id == duplicate.id }
        }
        val sub = ProxySettings(
            id = newId(current),
            name = preferred.ifBlank { remote }.ifBlank { suggestName(cleanUrl, current) },
            subscriptionUrl = cleanUrl,
            nodes = content.nodes,
            selectedTag = "",
            updatedAt = System.currentTimeMillis(),
            // 新订阅带规则时默认「规则模式 + 自动选择」，贴近 Clash 行为；
            // 之后用户手动选节点或切全局都会按订阅各自记住。
            mode = if (content.hasRules) ProxyMode.RULE else ProxyMode.GLOBAL,
            autoSelect = content.hasRules,
            groups = content.groups,
            rules = content.rules,
            dns = content.dns,
        )
        commit(current + sub, sub.id)
        return sub
    }

    /** 更新记录在案的订阅内容（沿用该订阅的 URL、名称、模式与仍有效的节点选择）。 */
    fun updateSubscription(id: String, content: ProxySubscriptionContent, remoteName: String = "") {
        val current = _subscriptions.value
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = current[index]
        val remote = ProxySubscription.sanitizeName(remoteName)
        // 名称还是自动生成的域名、且订阅这次返回了真名（profile-title / content-disposition）时更新为真名；
        // 用户手动改过的名字不覆盖。
        val nextName = if (remote.isNotBlank() && isAutoName(old.name, old.subscriptionUrl)) remote else old.name
        val updated = old.copy(
            name = nextName,
            nodes = content.nodes,
            groups = content.groups,
            rules = content.rules,
            dns = content.dns,
            selectedTag = old.selectedTag.takeIf { tag -> content.nodes.any { it.tag == tag } }.orEmpty(),
            updatedAt = System.currentTimeMillis(),
        )
        replace(updated)
    }

    /** 给订阅改名；传空则恢复自动名（订阅域名）。名称只保存在本机，不影响订阅内容。 */
    fun renameSubscription(id: String, name: String) {
        val current = _subscriptions.value
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = current[index]
        val clean = ProxySubscription.sanitizeName(name)
            .ifBlank { suggestName(old.subscriptionUrl, current.filterNot { it.id == id }) }
        if (clean == old.name) return
        replace(old.copy(name = clean))
    }

    /** 切换当前使用的订阅：只换启用对象，各订阅自己的节点与规则互不影响。 */
    fun activate(id: String) {
        if (id == activeId || _subscriptions.value.none { it.id == id }) return
        commit(_subscriptions.value, id)
    }

    /** 删除订阅；若删的是当前订阅，则自动启用剩下的第一个，全部删完则为空。 */
    fun removeSubscription(id: String) {
        val current = _subscriptions.value
        val remaining = current.filterNot { it.id == id }
        if (remaining.size == current.size) return
        val nextActive = if (id == activeId) remaining.firstOrNull()?.id.orEmpty() else activeId
        commit(remaining, nextActive)
    }

    /** 手动点选当前订阅的节点：规则模式下覆盖主策略组的默认选择，全局模式下作为出口节点。 */
    fun select(tag: String) {
        val current = _state.value
        if (current.id.isEmpty() || current.nodes.none { it.tag == tag }) return
        if (!current.autoSelect && current.selectedTag == tag) return
        replace(current.copy(selectedTag = tag, autoSelect = false))
    }

    /** 当前订阅回到「自动选择」：规则模式交给订阅里的 url-test 策略组挑选。 */
    fun selectAuto() {
        val current = _state.value
        if (current.id.isEmpty() || current.autoSelect) return
        replace(current.copy(autoSelect = true))
    }

    /** 切换当前订阅的工作模式。 */
    fun setMode(mode: ProxyMode) {
        val current = _state.value
        if (current.id.isEmpty() || current.mode == mode) return
        var selected = current.selectedTag
        var auto = current.autoSelect
        if (mode == ProxyMode.GLOBAL && auto && current.nodes.none { it.tag == selected }) {
            selected = current.nodes.firstOrNull()?.tag.orEmpty()
            auto = false
        }
        replace(current.copy(mode = mode, selectedTag = selected, autoSelect = auto))
    }

    /** 导出全部订阅的原始 JSON（与本地存储完全一致，供备份用）。 */
    fun exportRaw(): String = prefs?.getString(KEY_SUBS, "").orEmpty()

    /** 用备份里的订阅数据整体替换本地订阅，并立即刷新内存状态。 */
    fun replaceAll(raw: String) {
        val p = prefs ?: return
        p.edit { putString(KEY_SUBS, raw) }
        val stored = decodeAll(raw)
        val subs = stored.first
        val active = stored.second.takeIf { id -> id.isNotEmpty() && subs.any { it.id == id } }
            ?: subs.firstOrNull()?.id.orEmpty()
        activeId = active
        _subscriptions.value = subs
        _state.value = subs.firstOrNull { it.id == active } ?: ProxySettings()
    }

    fun configForService(): String {
        val current = _state.value
        require(current.nodes.isNotEmpty()) { "尚未导入可用的代理节点" }
        val geoipPath = appContext?.let { ProxyGeoIp.ensure(it) }
        return ProxyConfig.buildSingBoxConfig(
            sub = current.content(),
            mode = current.effectiveMode,
            selectedTag = current.selectedTag.takeIf { it.isNotBlank() },
            autoSelect = current.autoSelect,
            geoipPath = geoipPath,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 内部：状态发布与持久化
    // -----------------------------------------------------------------------------------------

    private fun replace(value: ProxySettings) {
        val subs = _subscriptions.value.map { if (it.id == value.id) value else it }
        commit(subs, activeId)
    }

    private fun commit(subs: List<ProxySettings>, active: String) {
        val chosen = active.takeIf { id -> subs.any { it.id == id } } ?: subs.firstOrNull()?.id.orEmpty()
        activeId = chosen
        _subscriptions.value = subs
        _state.value = subs.firstOrNull { it.id == chosen } ?: ProxySettings()
        persist(subs, chosen)
    }

    private fun persist(subs: List<ProxySettings>, active: String) {
        val p = prefs ?: return
        val root = JSONObject()
            .put("v", SCHEMA)
            .put("active", active)
            .put("subs", JSONArray().also { array -> subs.forEach { array.put(encode(it)) } })
        p.edit { putString(KEY_SUBS, root.toString()) }
    }

    private fun encode(value: ProxySettings): JSONObject = JSONObject()
        .put("id", value.id)
        .put("name", value.name)
        .put("url", value.subscriptionUrl)
        .put("nodes", JSONArray(ProxyConfig.encodeNodes(value.nodes)))
        .put("selected", value.selectedTag)
        .put("updated", value.updatedAt)
        .put("mode", value.mode.id)
        .put("auto", value.autoSelect)
        .put("routing", ProxyRoutingCodec.encode(value.groups, value.rules, value.dns))

    private fun decode(raw: JSONObject): ProxySettings? = runCatching {
        val id = raw.optString("id").trim()
        if (id.isEmpty()) return null
        val nodes = ProxyConfig.decodeNodes(raw.optJSONArray("nodes")?.toString().orEmpty())
        if (nodes.isEmpty()) return null
        val (groups, rules, dns) = ProxyRoutingCodec.decode(raw.optString("routing"))
        val hasRules = rules.isNotEmpty()
        val selected = raw.optString("selected").takeIf { tag -> nodes.any { it.tag == tag } }.orEmpty()
        ProxySettings(
            id = id,
            name = raw.optString("name").trim(),
            subscriptionUrl = raw.optString("url").trim(),
            nodes = nodes,
            selectedTag = selected,
            updatedAt = raw.optLong("updated", 0L),
            mode = ProxyMode.fromId(raw.optString("mode").ifBlank { null }),
            autoSelect = raw.optBoolean("auto", hasRules && selected.isEmpty()),
            groups = groups,
            rules = rules,
            dns = dns,
        )
    }.getOrNull()

    private fun decodeAll(raw: String): Pair<List<ProxySettings>, String> {
        if (raw.isBlank()) return emptyList<ProxySettings>() to ""
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList<ProxySettings>() to ""
        val subs = mutableListOf<ProxySettings>()
        val seen = HashSet<String>()
        root.optJSONArray("subs")?.let { array ->
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i)?.let { decode(it) } ?: continue
                if (!seen.add(item.id)) continue
                subs += item
            }
        }
        return subs to root.optString("active")
    }

    /** 旧版（单订阅）存储解码；没有旧数据时返回 null。 */
    private fun decodeLegacy(p: SharedPreferences): ProxySettings? {
        val nodes = ProxyConfig.decodeNodes(p.getString(KEY_NODES, "").orEmpty())
        if (nodes.isEmpty()) return null
        val (groups, rules, dns) = ProxyRoutingCodec.decode(p.getString(KEY_ROUTING, "").orEmpty())
        val url = p.getString(KEY_URL, "").orEmpty().trim()
        val stored = p.getString(KEY_SELECTED, "").orEmpty().takeIf { tag -> nodes.any { it.tag == tag } }.orEmpty()
        val hasRules = rules.isNotEmpty()
        return ProxySettings(
            id = newId(emptyList()),
            name = suggestName(url, emptyList()),
            subscriptionUrl = url,
            nodes = nodes,
            selectedTag = stored,
            updatedAt = p.getLong(KEY_UPDATED, 0L),
            // 旧版本只有全局代理：没有规则时 autoSelect 默认关闭，保持原有行为。
            mode = ProxyMode.fromId(p.getString(KEY_MODE, null)),
            autoSelect = p.getBoolean(KEY_AUTO, hasRules && stored.isEmpty()),
            groups = groups,
            rules = rules,
            dns = dns,
        )
    }

    private fun newId(existing: List<ProxySettings>): String {
        while (true) {
            val id = "s" + System.currentTimeMillis().toString(36) + Random.nextInt(100, 1000)
            if (existing.none { it.id == id }) return id
        }
    }

    /** 默认订阅名取订阅域名；重名时追加序号。 */
    private fun suggestName(url: String, existing: List<ProxySettings>): String {
        val host = hostOf(url)
        val taken = existing.map { it.name }.toSet()
        if (host !in taken) return host
        var n = 2
        while ("$host $n" in taken) n++
        return "$host $n"
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url.trim()).host }.getOrNull().orEmpty().trim().ifBlank { "订阅" }

    /** 是否是自动生成的默认名（空、订阅域名，或域名 + 序号）；自动名可以在拿到真名时被替换。 */
    private fun isAutoName(name: String, url: String): Boolean {
        val value = name.trim()
        if (value.isEmpty()) return true
        val host = hostOf(url)
        if (value == host) return true
        if (!value.startsWith(host)) return false
        val suffix = value.removePrefix(host).trim()
        return suffix.isNotEmpty() && suffix.all { it.isDigit() }
    }
}

internal data class FetchedSubscription(val body: String, val name: String = "")

internal object ProxySubscription {
    private const val MAX_NAME_LENGTH = 40

    /**
     * 下载 Clash 订阅文本，并尽量从响应头读出订阅自己的名字：
     * - `profile-title`（v2board / SSPanel 常见，可能是 `base64:...`）
     * - `content-disposition` 的 `filename*=` / `filename=`（含 `filename="xxx.yaml"`）
     * 读不到时 name 为空，由调用方退回订阅域名。需在 IO 线程调用。
     */
    suspend fun fetch(url: String): FetchedSubscription = withContext(Dispatchers.IO) {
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
            val name = nameFromHeaders(
                profileTitle = connection.getHeaderField("profile-title"),
                contentDisposition = connection.getHeaderField("content-disposition"),
            )
            val stream = connection.inputStream
            val body = stream.use { input ->
                val buffer = ByteArrayOutputStream()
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
            FetchedSubscription(body = body, name = name)
        } finally {
            connection.disconnect()
        }
    }

    /** 从订阅响应头解析订阅名：优先 profile-title，其次 content-disposition 的文件名。 */
    internal fun nameFromHeaders(profileTitle: String?, contentDisposition: String?): String {
        val title = parseProfileTitle(profileTitle)
        if (title.isNotEmpty()) return title
        return parseDispositionName(contentDisposition)
    }

    /** 清理订阅名：去控制字符、合并空白、去掉 .yaml/.yml/.txt/.conf 后缀并限长。 */
    internal fun sanitizeName(raw: String): String {
        val flattened = raw.filterNot { it.isISOControl() }.replace(Regex("\\s+"), " ").trim()
        if (flattened.isEmpty()) return ""
        val stripped = flattened.replace(Regex("(?i)\\.(ya?ml|txt|conf)$"), "").trim()
        return stripped.take(MAX_NAME_LENGTH).trim()
    }

    private fun parseProfileTitle(raw: String?): String {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.startsWith("base64:", ignoreCase = true)) {
            val bytes = runCatching {
                android.util.Base64.decode(text.substring(7).trim(), android.util.Base64.DEFAULT)
            }.getOrNull() ?: return ""
            text = String(bytes, Charsets.UTF_8)
        } else if (text.contains('%')) {
            text = runCatching { java.net.URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
        }
        return sanitizeName(text)
    }

    private fun parseDispositionName(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        // filename*=UTF-8''%E5%AE%9D%E5%8F%AF%E6%A2%A6.yaml
        val extended = Regex("(?i)filename\\*\\s*=\\s*([^;]+)").find(text)?.groupValues?.get(1)?.trim()
        if (!extended.isNullOrEmpty()) {
            val encoded = extended.substringAfter("''", extended)
            val decoded = runCatching { java.net.URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8") }.getOrDefault(encoded)
            val clean = sanitizeName(decoded)
            if (clean.isNotEmpty()) return clean
        }
        // filename="xxx.yaml" 或 filename=xxx.yaml
        val match = Regex("(?i)filename\\s*=\\s*(?:\"([^\"]+)\"|([^;\"\\s]+))").find(text) ?: return ""
        val value = match.groupValues[1].ifBlank { match.groupValues[2] }.trim()
        if (value.isEmpty()) return ""
        val decoded = runCatching { java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
        return sanitizeName(decoded)
    }
}
