package com.gggateway.app

import com.gggateway.gateway.ProxyPortRanges
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.util.Locale

/**
 * 网络代理（VPN）的订阅解析与 sing-box 配置生成。
 * 解析 Clash YAML 订阅（节点 / 策略组 / 规则 / DNS），规则模式交由 [ProxyRuleConfig] 生成配置，
 * 全局模式仍生成「所有流量经所选节点」的简化配置。
 */
internal data class ProxyNode(
    val tag: String,
    val type: String,
    val server: String,
    val port: Int,
    val outbound: JSONObject,
) {
    val label: String get() = tag
    /** 端口跳跃（Hysteria2）节点没有单一端口，展示端口区间而不是误导性的 ":0"。 */
    val detail: String
        get() {
            if (port > 0) return "$server:$port"
            val ranges = outbound.optJSONArray("server_ports")
            if (ranges != null && ranges.length() > 0) {
                val first = ranges.optString(0).replace(':', '-')
                val suffix = if (ranges.length() > 1) " 等 ${ranges.length()} 段" else ""
                return "$server:$first$suffix"
            }
            return server
        }
}

internal object ProxyConfig {
    private const val DNS_REMOTE = "dns-remote"
    private const val PROXY_TAG = "proxy"

    /** 机场常见的信息节点（流量/到期提示/官网/公告），不是真实线路。 */
    private val INFO_NODE_NAME = Regex(
        "^(剩余流量|套餐到期|到期时间|流量重置|官网|放丢失官网|防丢失|建议[:：]|请切换|公告|欢迎使用|网址|客服)",
    )
    private val SUPPORTED_RULE_KINDS = setOf(
        "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "IP-CIDR", "IP-CIDR6", "GEOIP", "MATCH",
    )

    fun parseSubscription(content: String): ProxySubscriptionContent {
        val text = content.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) error("订阅内容为空")
        val yamlText = if (Regex("(?m)^proxies\\s*:").containsMatchIn(text)) text else decodeBase64Text(text)?.takeIf {
            Regex("(?m)^proxies\\s*:").containsMatchIn(it)
        } ?: text
        val root = runCatching {
            Yaml(SafeConstructor(LoaderOptions())).load<Any?>(yamlText)
        }.getOrElse { throw IllegalArgumentException("订阅不是有效的 YAML：${it.message?.take(120)}") } as? Map<*, *>
            ?: throw IllegalArgumentException("订阅格式无法识别（需要 Clash YAML 配置）")
        val proxies = root["proxies"] as? List<*> ?: throw IllegalArgumentException("订阅里没有 proxies 节点列表")
        val nodes = mutableListOf<ProxyNode>()
        val used = HashSet<String>()
        var skipped = 0
        var infoSkipped = 0
        for (item in proxies) {
            val map = item as? Map<*, *> ?: continue
            val baseName = map.str("name").ifBlank { map.str("server") }
            if (INFO_NODE_NAME.containsMatchIn(baseName.trim())) {
                infoSkipped++
                continue
            }
            val outbound = runCatching { convertProxy(map, baseName) }.getOrNull()
            if (outbound == null) {
                skipped++
                continue
            }
            var tag = baseName.ifBlank { "节点" }
            var n = 2
            while (!used.add(tag)) {
                tag = "$baseName #${n++}"
            }
            outbound.put("tag", tag)
            val type = outbound.optString("type")
            val server = map.str("server")
            val port = map.int("port")
            nodes += ProxyNode(tag, type, server, port, outbound)
        }
        if (nodes.isEmpty()) {
            throw IllegalArgumentException(if (skipped > 0) "订阅中的 ${skipped} 个节点类型暂不支持" else "订阅里没有可用节点")
        }
        val groups = parseGroups(root["proxy-groups"])
        val rawRules = root["rules"] as? List<*>
        val rules = parseRules(rawRules)
        val unsupported = countUnsupportedRules(rawRules)
        val dns = parseDns(root["dns"])
        return ProxySubscriptionContent(
            nodes = nodes,
            groups = groups,
            rules = rules,
            dns = dns,
            infoNodesSkipped = infoSkipped,
            unsupportedRules = unsupported,
            rawRuleCount = rawRules?.size ?: 0,
        )
    }

    private fun parseGroups(raw: Any?): List<ProxyGroup> {
        val list = raw as? List<*> ?: return emptyList()
        val groups = mutableListOf<ProxyGroup>()
        for (item in list) {
            val map = item as? Map<*, *> ?: continue
            val name = map.str("name").trim()
            if (name.isEmpty()) continue
            val members = mutableListOf<String>()
            (map["proxies"] as? List<*>)?.forEach { member ->
                val text = member?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) members += text
            }
            groups += ProxyGroup(
                name = name,
                type = map.str("type").trim().lowercase(Locale.ROOT).ifBlank { "select" },
                members = members,
                url = map.str("url").trim(),
                intervalSeconds = map.int("interval"),
                tolerance = map.int("tolerance"),
            )
        }
        return groups
    }

    private fun parseRules(raw: Any?): List<ProxyRule> {
        val list = raw as? List<*> ?: return emptyList()
        val rules = mutableListOf<ProxyRule>()
        for (item in list) {
            val text = item?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text.startsWith("#") || text.startsWith("(")) continue
            val kind = text.substringBefore(',').trim().uppercase(Locale.ROOT)
            if (kind !in SUPPORTED_RULE_KINDS) continue
            val parts = text.split(',').map { it.trim() }
            when (kind) {
                "MATCH" -> {
                    val target = parts.getOrNull(1).orEmpty()
                    if (target.isNotEmpty()) rules += ProxyRule("MATCH", "", target)
                }
                "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "GEOIP" -> {
                    val value = parts.getOrNull(1).orEmpty()
                    val target = parts.getOrNull(2).orEmpty()
                    if (value.isNotEmpty() && target.isNotEmpty()) rules += ProxyRule(kind, value, target)
                }
                "IP-CIDR", "IP-CIDR6" -> {
                    val value = parts.getOrNull(1).orEmpty()
                    val target = parts.getOrNull(2).orEmpty()
                    val noResolve = parts.drop(3).any { it.equals("no-resolve", ignoreCase = true) }
                    if (value.isNotEmpty() && target.isNotEmpty()) rules += ProxyRule(kind, value, target, noResolve)
                }
            }
        }
        return rules
    }

    private fun countUnsupportedRules(raw: Any?): Int {
        val list = raw as? List<*> ?: return 0
        var count = 0
        for (item in list) {
            val text = item?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text.startsWith("#") || text.startsWith("(")) continue
            val kind = text.substringBefore(',').trim().uppercase(Locale.ROOT)
            if (kind !in SUPPORTED_RULE_KINDS) count++
        }
        return count
    }

    private fun parseDns(raw: Any?): ProxyDns? {
        val map = raw as? Map<*, *> ?: return null
        fun hosts(key: String): List<String> {
            val list = map[key] as? List<*> ?: return emptyList()
            return list.mapNotNull { entry -> entry?.toString()?.trim()?.takeIf { it.isNotEmpty() } }
        }
        val nameservers = hosts("nameserver")
        val fallbacks = hosts("fallback")
        // Clash 默认 ipv6: false（不解析 AAAA）；只有订阅明确写 true 才启用。
        val ipv6 = when (val value = map["ipv6"]) {
            is Boolean -> value
            is String -> value.equals("true", ignoreCase = true)
            is Number -> value.toInt() != 0
            else -> false
        }
        if (nameservers.isEmpty() && fallbacks.isEmpty() && map["ipv6"] == null) return null
        return ProxyDns(nameservers = nameservers, fallbacks = fallbacks, ipv6 = ipv6)
    }

    fun encodeNodes(nodes: List<ProxyNode>): String {
        val array = JSONArray()
        for (node in nodes) array.put(node.outbound)
        return array.toString()
    }

    fun decodeNodes(raw: String): List<ProxyNode> {
        if (raw.isBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val nodes = mutableListOf<ProxyNode>()
        for (i in 0 until array.length()) {
            val outbound = array.optJSONObject(i) ?: continue
            val tag = outbound.optString("tag")
            if (tag.isBlank()) continue
            nodes += ProxyNode(
                tag = tag,
                type = outbound.optString("type"),
                server = outbound.optString("server"),
                port = outbound.optInt("server_port"),
                outbound = outbound,
            )
        }
        return nodes
    }

    /**
     * 生成 sing-box 配置。
     * - 规则模式（订阅含可用规则）：交给 [ProxyRuleConfig]，按策略组与规则分流；
     * - 全局模式（或订阅没有规则）：所有流量经所选节点，私有地址直连。
     */
    fun buildSingBoxConfig(
        sub: ProxySubscriptionContent,
        mode: ProxyMode,
        selectedTag: String?,
        autoSelect: Boolean,
        geoipPath: String? = null,
    ): String {
        require(sub.nodes.isNotEmpty()) { "没有可用的代理节点" }
        if (mode == ProxyMode.RULE && sub.rules.isNotEmpty()) {
            return ProxyRuleConfig.build(sub, defaultTag = if (autoSelect) null else selectedTag, geoipPath = geoipPath)
        }
        val fallback = sub.nodes.first().tag
        val selected = selectedTag?.takeIf { tag -> sub.nodes.any { it.tag == tag } } ?: fallback
        return buildGlobalConfig(sub.nodes, selected, ipv6 = sub.dns?.ipv6 == true)
    }

    /**
     * 全局模式：TUN 入站 + 所有流量经所选节点出站，私有地址（含局域网回源）直连。
     * 选择器默认指向所选节点，切换节点时重建配置即可。
     */
    fun buildGlobalConfig(nodes: List<ProxyNode>, selectedTag: String, ipv6: Boolean = false): String {
        require(nodes.isNotEmpty()) { "没有可用的代理节点" }
        val selected = nodes.firstOrNull { it.tag == selectedTag } ?: nodes.first()
        val outbounds = JSONArray()
        val groupMembers = JSONArray()
        for (node in nodes) {
            groupMembers.put(node.tag)
            outbounds.put(node.outbound)
        }
        groupMembers.put("direct")
        outbounds.put(
            JSONObject()
                .put("type", "selector")
                .put("tag", PROXY_TAG)
                .put("outbounds", groupMembers)
                .put("default", selected.tag),
        )
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))

        val dns = JSONObject()
            .put(
                "servers",
                JSONArray()
                    .put(JSONObject().put("type", "https").put("tag", DNS_REMOTE).put("server", "1.1.1.1").put("detour", PROXY_TAG))
                    .put(JSONObject().put("type", "local").put("tag", "dns-local")),
            )
            .put("final", DNS_REMOTE)
        // 订阅未启用 IPv6 时不让上游返回 AAAA，避免设备优先走 IPv6 目标造成额外超时。
        if (!ipv6) dns.put("strategy", "ipv4_only")

        val route = JSONObject()
            .put(
                "rules",
                JSONArray().put(JSONObject().put("ip_is_private", true).put("outbound", "direct")),
            )
            .put("final", PROXY_TAG)
            .put("auto_detect_interface", true)
            .put("default_domain_resolver", "dns-local")

        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", dns)
            .put("inbounds", JSONArray().put(ProxyRuleConfig.tunInbound()))
            .put("outbounds", outbounds)
            .put("route", route)
            .toString()
    }

    // -----------------------------------------------------------------------------------------
    // Clash 节点 → sing-box outbound
    // -----------------------------------------------------------------------------------------

    private fun convertProxy(proxy: Map<*, *>, name: String): JSONObject? {
        val type = proxy.str("type").lowercase(Locale.ROOT)
        val server = proxy.str("server")
        val port = proxy.int("port")
        val isHysteria2 = type == "hysteria2" || type == "hy2"
        if (server.isBlank()) return null
        // Hysteria2 支持「端口跳跃」（ports）：订阅可能只给 ports 而不给单 port，
        // 此时不能因为 port<=0 就整节点丢弃，交给 convertHysteria2 从 ports 取首个端口。
        if (port <= 0 && !isHysteria2) return null
        return when (type) {
            "ss", "shadowsocks" -> convertShadowsocks(proxy, server, port)
            "vmess" -> convertVmess(proxy, server, port, name)
            "vless" -> convertVless(proxy, server, port, name)
            "trojan" -> convertTrojan(proxy, server, port, name)
            "hysteria2", "hy2" -> convertHysteria2(proxy, server, port)
            "socks5", "socks" -> convertSocks(proxy, server, port)
            "http" -> convertHttp(proxy, server, port)
            else -> null
        }
    }

    private fun convertShadowsocks(proxy: Map<*, *>, server: String, port: Int): JSONObject {
        val out = JSONObject()
            .put("type", "shadowsocks")
            .put("server", server)
            .put("server_port", port)
            .put("method", proxy.str("cipher").ifBlank { "aes-256-gcm" })
            .put("password", proxy.str("password"))
        val plugin = proxy.str("plugin")
        if (plugin.isNotBlank()) {
            val opts = proxy["plugin-opts"] as? Map<*, *>
            when (plugin) {
                "obfs" -> {
                    val mode = opts?.str("mode") ?: "http"
                    val host = opts?.str("host").orEmpty()
                    out.put("plugin", "obfs-local")
                    out.put("plugin_opts", "obfs=$mode" + if (host.isNotBlank()) ";obfs-host=$host" else "")
                }
                "v2ray-plugin" -> {
                    val mode = opts?.str("mode").orEmpty()
                    val host = opts?.str("host").orEmpty()
                    val path = opts?.str("path").orEmpty()
                    val tls = opts?.bool("tls") == true
                    val parts = mutableListOf("mode=${mode.ifBlank { "websocket" }}")
                    if (host.isNotBlank()) parts += "host=$host"
                    if (path.isNotBlank()) parts += "path=$path"
                    if (tls) parts += "tls"
                    out.put("plugin", "v2ray-plugin")
                    out.put("plugin_opts", parts.joinToString(";"))
                }
            }
        }
        return out
    }

    private fun convertVmess(proxy: Map<*, *>, server: String, port: Int, name: String): JSONObject {
        val out = JSONObject()
            .put("type", "vmess")
            .put("server", server)
            .put("server_port", port)
            .put("uuid", proxy.str("uuid"))
            .put("security", proxy.str("cipher").ifBlank { "auto" })
            .put("alter_id", proxy.int("alterId"))
        if (proxy.bool("tls")) {
            out.put("tls", tlsOptions(proxy, force = true, defaultSni = name) ?: JSONObject().put("enabled", true))
        }
        applyTransport(out, proxy)
        return out
    }

    private fun convertVless(proxy: Map<*, *>, server: String, port: Int, name: String): JSONObject {
        val out = JSONObject()
            .put("type", "vless")
            .put("server", server)
            .put("server_port", port)
            .put("uuid", proxy.str("uuid"))
        val flow = proxy.str("flow")
        if (flow.isNotBlank()) out.put("flow", flow)
        tlsOptions(proxy, force = proxy.bool("tls") || proxy["reality-opts"] is Map<*, *>, defaultSni = name)?.let {
            out.put("tls", it)
        }
        applyTransport(out, proxy)
        return out
    }

    private fun convertTrojan(proxy: Map<*, *>, server: String, port: Int, name: String): JSONObject {
        val out = JSONObject()
            .put("type", "trojan")
            .put("server", server)
            .put("server_port", port)
            .put("password", proxy.str("password"))
        out.put("tls", tlsOptions(proxy, force = true, defaultSni = name) ?: JSONObject().put("enabled", true))
        applyTransport(out, proxy)
        return out
    }

    private fun convertHysteria2(proxy: Map<*, *>, server: String, port: Int): JSONObject? {
        // Clash 的 hysteria2 支持端口跳跃 ports（如 "20000-30000"），对应 sing-box 的 server_ports。
        // 有端口跳跃时用 server_ports（与 server_port 冲突，不能同时设置）；否则退回单端口 server_port。
        val portRanges = ProxyPortRanges.parse(proxy.str("ports"))
        val out = JSONObject()
            .put("type", "hysteria2")
            .put("server", server)
            .put("password", proxy.str("password"))
        if (portRanges.isNotEmpty()) {
            val ranges = JSONArray()
            for (range in portRanges) ranges.put(range.toSingBox())
            out.put("server_ports", ranges)
        } else {
            if (port <= 0) return null
            out.put("server_port", port)
        }
        val obfs = proxy.str("obfs")
        if (obfs.isNotBlank()) {
            out.put(
                "obfs",
                JSONObject().put("type", obfs).put("password", proxy.str("obfs-password")),
            )
        }
        proxy.str("up").bandwidthMbps()?.let { out.put("up_mbps", it) }
        proxy.str("down").bandwidthMbps()?.let { out.put("down_mbps", it) }
        out.put("tls", tlsOptions(proxy, force = true) ?: JSONObject().put("enabled", true))
        return out
    }

    private fun convertSocks(proxy: Map<*, *>, server: String, port: Int): JSONObject {
        val out = JSONObject()
            .put("type", "socks")
            .put("server", server)
            .put("server_port", port)
            .put("version", "5")
        val user = proxy.str("username")
        if (user.isNotBlank()) {
            out.put("username", user)
            out.put("password", proxy.str("password"))
        }
        if (proxy.bool("tls")) out.put("tls", tlsOptions(proxy, force = true))
        return out
    }

    private fun convertHttp(proxy: Map<*, *>, server: String, port: Int): JSONObject {
        val out = JSONObject()
            .put("type", "http")
            .put("server", server)
            .put("server_port", port)
        val user = proxy.str("username")
        if (user.isNotBlank()) {
            out.put("username", user)
            out.put("password", proxy.str("password"))
        }
        if (proxy.bool("tls")) out.put("tls", tlsOptions(proxy, force = true))
        return out
    }

    private fun tlsOptions(proxy: Map<*, *>, force: Boolean, defaultSni: String = ""): JSONObject? {
        if (!force && !proxy.bool("tls")) return null
        val tls = JSONObject().put("enabled", true)
        val sni = proxy.str("servername").ifBlank { proxy.str("sni") }.ifBlank { proxy.str("peer") }
            .ifBlank { defaultSni.takeIf { proxy.bool("tls") || proxy["reality-opts"] is Map<*, *> }.orEmpty() }
        if (sni.isNotBlank()) tls.put("server_name", sni)
        if (proxy.bool("skip-cert-verify")) tls.put("insecure", true)
        (proxy["alpn"] as? List<*>)?.mapNotNull { it?.toString() }?.takeIf { it.isNotEmpty() }?.let {
            tls.put("alpn", JSONArray(it))
        }
        val reality = proxy["reality-opts"] as? Map<*, *>
        val fingerprint = proxy.str("client-fingerprint").ifBlank { if (reality != null) "chrome" else "" }
        if (fingerprint.isNotBlank()) {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))
        }
        if (reality != null) {
            tls.put(
                "reality",
                JSONObject()
                    .put("enabled", true)
                    .put("public_key", reality.str("public-key").ifBlank { reality.str("public_key") })
                    .put("short_id", reality.str("short-id").ifBlank { reality.str("short_id") }),
            )
        }
        return tls
    }

    private fun applyTransport(out: JSONObject, proxy: Map<*, *>) {
        val network = proxy.str("network").lowercase(Locale.ROOT)
        when (network) {
            "ws" -> {
                val opts = proxy["ws-opts"] as? Map<*, *>
                val transport = JSONObject().put("type", "ws").put("path", opts?.str("path").orEmpty().ifBlank { "/" })
                val headers = opts?.get("headers") as? Map<*, *>
                if (headers != null && headers.isNotEmpty()) {
                    val h = JSONObject()
                    for ((k, v) in headers) if (k != null && v != null) h.put(k.toString(), v.toString())
                    transport.put("headers", h)
                }
                opts?.int("max-early-data")?.takeIf { it > 0 }?.let { transport.put("max_early_data", it) }
                opts?.str("early-data-header-name")?.takeIf { it.isNotBlank() }?.let {
                    transport.put("early_data_header_name", it)
                }
                out.put("transport", transport)
            }
            "grpc" -> {
                val opts = proxy["grpc-opts"] as? Map<*, *>
                val service = opts?.str("grpc-service-name").orEmpty()
                out.put("transport", JSONObject().put("type", "grpc").put("service_name", service))
            }
            "http", "h2" -> {
                val opts = proxy["h2-opts"] as? Map<*, *> ?: proxy["http-opts"] as? Map<*, *>
                val transport = JSONObject().put("type", "http").put("path", opts?.str("path").orEmpty().ifBlank { "/" })
                val hosts = (opts?.get("host") as? List<*>)?.mapNotNull { it?.toString() }
                    ?: (opts?.get("host") as? String)?.split(',')?.map { it.trim() }
                if (!hosts.isNullOrEmpty()) transport.put("host", JSONArray(hosts))
                out.put("transport", transport)
            }
        }
    }

    private fun decodeBase64Text(text: String): String? = runCatching {
        val clean = text.filterNot { it.isWhitespace() }
        android.util.Base64.decode(clean, android.util.Base64.DEFAULT or android.util.Base64.URL_SAFE).toString(Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun String.bandwidthMbps(): Int? {
        val match = Regex("(\\d+)").find(this) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }

    private fun Map<*, *>.str(key: String): String = when (val value = this[key]) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> ""
    }

    private fun Map<*, *>.bool(key: String): Boolean = when (val value = this[key]) {
        is Boolean -> value
        is String -> value.equals("true", ignoreCase = true)
        is Number -> value.toInt() != 0
        else -> false
    }

    private fun Map<*, *>.int(key: String): Int = when (val value = this[key]) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull() ?: 0
        else -> 0
    }
}
