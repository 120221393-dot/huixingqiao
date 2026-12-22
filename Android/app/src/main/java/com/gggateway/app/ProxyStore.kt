package com.gggateway.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal data class ProxySettings(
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

    /** 连接状态 / 通知里显示的目标描述。 */
    val targetLabel: String
        get() = if (effectiveMode == ProxyMode.RULE) {
            if (autoSelect) "规则模式 · 自动选择" else "规则模式 · " + (selected?.tag ?: "自动选择")
        } else {
            selected?.tag.orEmpty()
        }

    fun content(): ProxySubscriptionContent =
        ProxySubscriptionContent(nodes = nodes, groups = groups, rules = rules, dns = dns)
}

/** 本地保存代理订阅节点、策略组、规则与 DNS（不保存任何密钥类凭据，只保存用户自己导入的订阅与节点配置）。 */
internal object ProxyStore {
    private const val PREFS = "gg_proxy_settings"
    private const val KEY_URL = "subscription_url"
    private const val KEY_NODES = "nodes_json"
    private const val KEY_SELECTED = "selected_tag"
    private const val KEY_UPDATED = "updated_at"
    private const val KEY_MODE = "mode"
    private const val KEY_AUTO = "auto_select"
    private const val KEY_ROUTING = "routing_json"

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null
    private val _state = MutableStateFlow(ProxySettings())
    val state: StateFlow<ProxySettings> = _state.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        appContext = app
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val nodes = ProxyConfig.decodeNodes(p.getString(KEY_NODES, "").orEmpty())
        val (groups, rules, dns) = ProxyRoutingCodec.decode(p.getString(KEY_ROUTING, "").orEmpty())
        val stored = p.getString(KEY_SELECTED, "").orEmpty().takeIf { tag -> nodes.any { it.tag == tag } }
        val hasRules = rules.isNotEmpty()
        val mode = ProxyMode.fromId(p.getString(KEY_MODE, null))
        // 旧版本只有全局代理：没有规则时 autoSelect 默认关闭，保持原有行为。
        val auto = p.getBoolean(KEY_AUTO, hasRules && stored == null)
        _state.value = ProxySettings(
            subscriptionUrl = p.getString(KEY_URL, "").orEmpty(),
            nodes = nodes,
            selectedTag = stored.orEmpty(),
            updatedAt = p.getLong(KEY_UPDATED, 0L),
            mode = mode,
            autoSelect = auto,
            groups = groups,
            rules = rules,
            dns = dns,
        )
    }

    fun saveSubscription(url: String, content: ProxySubscriptionContent) {
        val previous = _state.value
        val previousTag = previous.selectedTag.takeIf { tag -> content.nodes.any { it.tag == tag } }.orEmpty()
        val hasRules = content.rules.isNotEmpty()
        val value = ProxySettings(
            subscriptionUrl = url,
            nodes = content.nodes,
            selectedTag = previousTag,
            updatedAt = System.currentTimeMillis(),
            // 新订阅带规则时默认「规则模式 + 自动选择」，贴近 Clash 行为；
            // 之后用户手动选节点或切全局都会记住。
            mode = if (hasRules) ProxyMode.RULE else ProxyMode.GLOBAL,
            autoSelect = hasRules,
            groups = content.groups,
            rules = content.rules,
            dns = content.dns,
        )
        _state.value = value
        prefs?.edit {
            putString(KEY_URL, url)
            putString(KEY_NODES, ProxyConfig.encodeNodes(content.nodes))
            putString(KEY_SELECTED, value.selectedTag)
            putString(KEY_MODE, value.mode.id)
            putBoolean(KEY_AUTO, value.autoSelect)
            putString(KEY_ROUTING, ProxyRoutingCodec.encode(content.groups, content.rules, content.dns))
            putLong(KEY_UPDATED, value.updatedAt)
        }
    }

    /** 手动点选节点：规则模式下覆盖主策略组的默认选择，全局模式下作为出口节点。 */
    fun select(tag: String) {
        val current = _state.value
        if (current.nodes.none { it.tag == tag }) return
        if (!current.autoSelect && current.selectedTag == tag) return
        _state.value = current.copy(selectedTag = tag, autoSelect = false)
        prefs?.edit {
            putString(KEY_SELECTED, tag)
            putBoolean(KEY_AUTO, false)
        }
    }

    /** 回到「自动选择」：规则模式交给订阅里的 url-test 策略组挑选。 */
    fun selectAuto() {
        val current = _state.value
        if (current.autoSelect) return
        _state.value = current.copy(autoSelect = true)
        prefs?.edit { putBoolean(KEY_AUTO, true) }
    }

    fun setMode(mode: ProxyMode) {
        val current = _state.value
        if (current.mode == mode) return
        var selected = current.selectedTag
        var auto = current.autoSelect
        if (mode == ProxyMode.GLOBAL && auto && current.nodes.none { it.tag == selected }) {
            selected = current.nodes.firstOrNull()?.tag.orEmpty()
            auto = false
        }
        _state.value = current.copy(mode = mode, selectedTag = selected, autoSelect = auto)
        prefs?.edit {
            putString(KEY_MODE, mode.id)
            putString(KEY_SELECTED, selected)
            putBoolean(KEY_AUTO, auto)
        }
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
}

internal object ProxySubscription {
    /** 下载 Clash 订阅文本。需在 IO 线程调用。 */
    suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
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
            val stream = connection.inputStream
            val bytes = stream.use { input ->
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
                buffer.toByteArray()
            }
            String(bytes, Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }
}
