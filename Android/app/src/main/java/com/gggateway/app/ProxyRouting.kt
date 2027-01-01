package com.gggateway.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** 代理工作模式：按订阅策略组/规则分流，或全部流量走所选节点。 */
internal enum class ProxyMode(val id: String, val label: String) {
    RULE("rule", "规则分流"),
    GLOBAL("global", "全局代理");

    companion object {
        fun fromId(raw: String?): ProxyMode = entries.firstOrNull { it.id == raw } ?: RULE
    }
}

internal data class ProxyGroup(
    val name: String,
    val type: String,
    val members: List<String>,
    val url: String = "",
    val intervalSeconds: Int = 0,
    val tolerance: Int = 0,
)

internal data class ProxyRule(
    val kind: String,
    val value: String,
    val target: String,
    val noResolve: Boolean = false,
)

internal data class ProxyDns(
    val nameservers: List<String> = emptyList(),
    val fallbacks: List<String> = emptyList(),
    // 与 Clash 一致：订阅未显式写 ipv6: true 时不解析 AAAA（避免 AAAA 流量绕开隧道直连导致超时）
    val ipv6: Boolean = false,
)

/** 一次订阅解析的完整结果：真实节点 + 策略组 + 规则 + DNS（来自 Clash YAML）。 */
internal data class ProxySubscriptionContent(
    val nodes: List<ProxyNode>,
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<ProxyRule> = emptyList(),
    val dns: ProxyDns? = null,
    val infoNodesSkipped: Int = 0,
    val unsupportedRules: Int = 0,
    val rawRuleCount: Int = 0,
) {
    val hasRules: Boolean get() = rules.isNotEmpty()
}

/** 本地保存策略组 / 规则 / DNS（节点本身仍走原有 nodes_json）。 */
internal object ProxyRoutingCodec {
    fun encode(groups: List<ProxyGroup>, rules: List<ProxyRule>, dns: ProxyDns?): String {
        val root = JSONObject()
        root.put("v", 2)
        root.put("groups", JSONArray().also { array ->
            groups.forEach { group ->
                array.put(
                    JSONObject()
                        .put("name", group.name)
                        .put("type", group.type)
                        .put("members", JSONArray(group.members))
                        .put("url", group.url)
                        .put("interval", group.intervalSeconds)
                        .put("tolerance", group.tolerance),
                )
            }
        })
        root.put("rules", JSONArray().also { array ->
            rules.forEach { rule ->
                array.put(JSONArray().put(rule.kind).put(rule.value).put(rule.target).put(rule.noResolve))
            }
        })
        dns?.let {
            root.put(
                "dns",
                JSONObject()
                    .put("nameservers", JSONArray(it.nameservers))
                    .put("fallbacks", JSONArray(it.fallbacks))
                    .put("ipv6", it.ipv6),
            )
        }
        return root.toString()
    }

    fun decode(raw: String): Triple<List<ProxyGroup>, List<ProxyRule>, ProxyDns?> {
        if (raw.isBlank()) return Triple(emptyList(), emptyList(), null)
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return Triple(emptyList(), emptyList(), null)
        // v1 曾把订阅未写的 ipv6 一律存成 true，升级后按默认 false 迁移。
        val legacyIpv6Default = root.optInt("v", 1) < 2
        val groups = mutableListOf<ProxyGroup>()
        root.optJSONArray("groups")?.let { array ->
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                if (name.isEmpty()) continue
                val members = mutableListOf<String>()
                obj.optJSONArray("members")?.let { m ->
                    for (j in 0 until m.length()) m.optString(j).trim().takeIf { it.isNotEmpty() }?.let(members::add)
                }
                groups += ProxyGroup(
                    name = name,
                    type = obj.optString("type").ifBlank { "select" }.lowercase(Locale.ROOT),
                    members = members,
                    url = obj.optString("url"),
                    intervalSeconds = obj.optInt("interval"),
                    tolerance = obj.optInt("tolerance"),
                )
            }
        }
        val rules = mutableListOf<ProxyRule>()
        root.optJSONArray("rules")?.let { array ->
            for (i in 0 until array.length()) {
                val item = array.optJSONArray(i) ?: continue
                val kind = item.optString(0).trim().uppercase(Locale.ROOT)
                if (kind.isEmpty()) continue
                rules += ProxyRule(kind, item.optString(1).trim(), item.optString(2).trim(), item.optBoolean(3, false))
            }
        }
        val dns = root.optJSONObject("dns")?.let { obj ->
            ProxyDns(
                nameservers = obj.optJSONArray("nameservers").toStringList(),
                fallbacks = obj.optJSONArray("fallbacks").toStringList(),
                ipv6 = if (legacyIpv6Default) false else obj.optBoolean("ipv6", false),
            )
        }
        return Triple(groups, rules, dns)
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until length()) optString(i).trim().takeIf { it.isNotEmpty() }?.let(out::add)
        return out
    }
}

/** 国内 IP 段规则集（sing-box binary rule-set）：供订阅里的 GEOIP,CN 规则使用。 */
internal object ProxyGeoIp {
    const val ASSET = "geoip-cn.srs"
    const val RULE_SET_TAG = "geoip-cn"

    /** 把 assets 里的 geoip-cn.srs 同步到 filesDir/proxy，返回可用的绝对路径；没有则返回 null。 */
    fun ensure(context: Context): String? {
        val target = File(File(context.filesDir, "proxy").apply { mkdirs() }, ASSET)
        val bytes = runCatching { context.assets.open(ASSET).use { it.readBytes() } }.getOrNull()
        if (bytes == null) return target.takeIf { it.isFile && it.length() > 0 }?.absolutePath
        return runCatching {
            if (!target.isFile || target.length() != bytes.size.toLong()) target.writeBytes(bytes)
            target.absolutePath
        }.getOrNull()
    }
}

/**
 * 规则模式 sing-box 配置生成：把 Clash 订阅的 proxy-groups / rules / dns 翻译成
 * sing-box 的 selector / urltest 出站、route 规则与 DNS 分流。
 *
 * 翻译约定：
 * - 策略组的首个有效成员为 REJECT / DIRECT 时，指向该组的规则直接翻译为 reject / direct
 *   （sing-box 1.14 没有 block 与 fallback 出站）；
 * - fallback / url-test / load-balance 组统一翻译为 urltest（按 url 自动择优）；
 * - 开启 sniff 动作，使 TUN 中发往真实 IP 的 TLS/HTTP/QUIC 流量恢复域名后再匹配规则；
 * - GEOIP,CN 通过内置 geoip-cn.srs（rule_set）匹配，缺失时跳过并计入 skipped；
 * - DNS：直连域名（DIRECT 目标 + .cn）走国内 DNS，其余走经代理的远程 DoH；
 *   节点服务器域名走 default_domain_resolver（国内直连 DNS）。
 */
internal object ProxyRuleConfig {
    private const val TAG_DIRECT = "direct"
    private const val TAG_FALLBACK_PROXY = "proxy"
    private const val DNS_DIRECT = "dns-direct"
    private const val DNS_REMOTE = "dns-remote"
    private const val DNS_LOCAL = "dns-local"
    private const val DEFAULT_PROBE_URL = "http://www.gstatic.com/generate_204"

    private sealed class Target {
        data object Direct : Target()
        data class Reject(val drop: Boolean = false) : Target()
        data class Outbound(val tag: String) : Target()
        data object Unresolved : Target()
    }

    private fun isRejectName(name: String): Boolean =
        name.equals("REJECT", ignoreCase = true) || name.equals("REJECT-DROP", ignoreCase = true)

    private fun isDirectName(name: String): Boolean =
        name.equals("DIRECT", ignoreCase = true) || name.equals("PASS", ignoreCase = true)

    /** 订阅里的信息假节点（剩余流量/到期/官网提示），不参与自动择优测速。 */
    private fun isInfoNodeName(name: String): Boolean =
        listOf("剩余流量", "套餐到期", "到期时间", "官网", "建议：", "建议:", "流量重置", "距离下次").any { it in name }

    fun build(sub: ProxySubscriptionContent, defaultTag: String?, geoipPath: String?): String {
        val nodes = sub.nodes
        require(nodes.isNotEmpty()) { "没有可用的代理节点" }
        val nodeTags = nodes.map { it.tag }.toSet()
        val groupByName = sub.groups.associateBy { it.name }

        // ---- 策略组分类：默认落点决定该组指向 REJECT / DIRECT / 代理 ----
        val groupKinds = mutableMapOf<String, String>()
        fun classify(name: String, seen: MutableSet<String> = mutableSetOf()): String {
            groupKinds[name]?.let { return it }
            if (!seen.add(name)) return "proxy"
            val group = groupByName[name] ?: return when {
                isRejectName(name) -> "reject"
                isDirectName(name) -> "direct"
                name in nodeTags -> "proxy"
                else -> "unknown"
            }
            var kind = "unknown"
            for (member in group.members) {
                val resolved = when {
                    isRejectName(member) -> "reject"
                    isDirectName(member) -> "direct"
                    member in groupByName -> classify(member, seen)
                    member in nodeTags -> "proxy"
                    else -> continue
                }
                kind = resolved
                break
            }
            if (kind == "unknown") kind = "proxy"
            groupKinds[name] = kind
            return kind
        }

        fun targetFor(raw: String): Target {
            val name = raw.trim()
            if (name.isEmpty()) return Target.Unresolved
            return when {
                isRejectName(name) -> Target.Reject(name.equals("REJECT-DROP", ignoreCase = true))
                isDirectName(name) -> Target.Direct
                name in groupByName -> when (classify(name)) {
                    "reject" -> Target.Reject(false)
                    "direct" -> Target.Direct
                    "proxy" -> Target.Outbound(name)
                    else -> Target.Unresolved
                }
                name in nodeTags -> Target.Outbound(name)
                name.equals("PROXY", ignoreCase = true) -> sub.groups.firstOrNull()?.let { targetFor(it.name) } ?: Target.Unresolved
                else -> Target.Unresolved
            }
        }

        fun actionFor(target: Target): JSONObject = when (target) {
            is Target.Direct -> JSONObject().put("action", "route").put("outbound", TAG_DIRECT)
            is Target.Reject -> JSONObject().put("action", "reject").apply { if (target.drop) put("method", "drop") }
            is Target.Outbound -> JSONObject().put("action", "route").put("outbound", target.tag)
            Target.Unresolved -> JSONObject().put("action", "route").put("outbound", TAG_DIRECT)
        }

        // ---- 最终落点（MATCH）与主策略组 ----
        val matchRule = sub.rules.firstOrNull { it.kind == "MATCH" }
        val finalTarget = matchRule?.let { targetFor(it.target) } ?: Target.Unresolved
        var needFallbackProxy = finalTarget !is Target.Outbound
        val primaryGroup = (finalTarget as? Target.Outbound)?.tag
            ?.takeIf { it in groupByName && classify(it) == "proxy" }

        // ---- 生成策略组出站 ----
        val groupOutbounds = JSONArray()
        val proxyGroupTags = mutableSetOf<String>()
        for (group in sub.groups) {
            if (classify(group.name) != "proxy") continue
            val members = mutableListOf<String>()
            for (member in group.members) {
                when {
                    member == group.name -> {}
                    isDirectName(member) || isRejectName(member) -> {}
                    member in nodeTags -> if (member !in members) members += member
                    member in groupByName && classify(member) == "proxy" -> if (member !in members) members += member
                }
            }
            if (group.type == "url-test" || group.type == "fallback" || group.type == "load-balance") {
                members.removeAll { isInfoNodeName(it) }
            }
            if (members.isEmpty()) members += nodes.map { it.tag }.filterNot { isInfoNodeName(it) }
            if (members.isEmpty()) continue
            val type = if (group.type == "url-test" || group.type == "fallback" || group.type == "load-balance") "urltest" else "selector"
            val obj = JSONObject().put("type", type).put("tag", group.name).put("outbounds", JSONArray(members))
            if (type == "selector") {
                val chosen = if (group.name == primaryGroup) {
                    defaultTag?.takeIf { it.isNotBlank() && it in members } ?: members.first()
                } else {
                    members.first()
                }
                obj.put("default", chosen)
            } else {
                val url = group.url.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: DEFAULT_PROBE_URL
                obj.put("url", url)
                // sing-box 要求 urltest 的 interval <= idle_timeout；订阅里常见 86400s（24h），
                // 直接写入会被内核拒绝启动（interval must be less or equal than idle_timeout）。
                // 这里把探测间隔限制在 1~10 分钟，并显式给出 30 分钟 idle_timeout。
                // 自动择优要跟得上节点质量变化：间隔压到最多 3 分钟，变卡更快切换。
                val seconds = (group.intervalSeconds.takeIf { it > 0 } ?: 180).coerceIn(60, 180)
                obj.put("interval", "${seconds}s")
                obj.put("idle_timeout", "30m")
                obj.put("tolerance", if (group.tolerance > 0) group.tolerance else 50)
            }
            groupOutbounds.put(obj)
            proxyGroupTags += group.name
        }

        // ---- 路由规则（按订阅顺序，连续同字段同动作合并为数组） ----
        val routeRules = JSONArray()
        routeRules.put(JSONObject().put("action", "sniff").put("timeout", "300ms"))
        routeRules.put(JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", TAG_DIRECT))

        val dnsDirectDomains = linkedSetOf<String>()
        val dnsDirectSuffixes = linkedSetOf<String>()
        val dnsDirectKeywords = linkedSetOf<String>()

        var batch: JSONObject? = null
        var batchField: String? = null
        var batchAction: String? = null
        fun flush() {
            val current = batch
            val action = batchAction
            if (current != null && action != null) {
                val extras = JSONObject(action)
                for (key in extras.keys()) current.put(key, extras.get(key))
                routeRules.put(current)
            }
            batch = null
            batchField = null
            batchAction = null
        }
        fun append(field: String, value: String, action: JSONObject) {
            val encoded = action.toString()
            if (batch == null || batchField != field || batchAction != encoded) {
                flush()
                batch = JSONObject().put(field, JSONArray())
                batchField = field
                batchAction = encoded
            }
            batch!!.getJSONArray(field).put(value)
        }

        var skippedRules = 0
        var geoipSkipped = 0
        for (rule in sub.rules) {
            if (rule.kind == "MATCH") continue
            val target = targetFor(rule.target)
            if (target is Target.Unresolved) {
                skippedRules++
                continue
            }
            when (rule.kind) {
                "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD" -> {
                    val value = rule.value.trim().lowercase(Locale.ROOT)
                    if (value.isEmpty()) {
                        skippedRules++
                        continue
                    }
                    val field = when (rule.kind) {
                        "DOMAIN" -> "domain"
                        "DOMAIN-SUFFIX" -> "domain_suffix"
                        else -> "domain_keyword"
                    }
                    append(field, value, actionFor(target))
                    if (target is Target.Direct) {
                        when (field) {
                            "domain" -> dnsDirectDomains += value
                            "domain_suffix" -> dnsDirectSuffixes += value
                            "domain_keyword" -> dnsDirectKeywords += value
                        }
                    }
                }
                "IP-CIDR", "IP-CIDR6" -> {
                    val value = rule.value.trim()
                    if (!value.contains('/')) {
                        skippedRules++
                        continue
                    }
                    append("ip_cidr", value, actionFor(target))
                }
                "GEOIP" -> {
                    val country = rule.value.trim()
                    if (country.equals("CN", ignoreCase = true) && geoipPath != null) {
                        flush()
                        val obj = JSONObject().put("rule_set", JSONArray().put(ProxyGeoIp.RULE_SET_TAG))
                        val action = actionFor(target)
                        for (key in action.keys()) obj.put(key, action.get(key))
                        routeRules.put(obj)
                    } else if (country.equals("LAN", ignoreCase = true) || country.equals("PRIVATE", ignoreCase = true)) {
                        // 私有地址已在最前面直连，无需额外规则
                    } else {
                        geoipSkipped++
                    }
                }
                else -> skippedRules++
            }
        }
        flush()

        // ---- 收尾：MATCH / 默认出站 ----
        val needsFallbackOutbound: Boolean
        val finalOutbound: String
        when (finalTarget) {
            is Target.Outbound -> {
                finalOutbound = finalTarget.tag
                needsFallbackOutbound = false
            }
            is Target.Direct -> {
                finalOutbound = TAG_DIRECT
                needsFallbackOutbound = true
            }
            is Target.Reject -> {
                routeRules.put(actionFor(finalTarget))
                finalOutbound = TAG_DIRECT
                needsFallbackOutbound = true
            }
            Target.Unresolved -> {
                if (proxyGroupTags.isEmpty() && sub.groups.none { classify(it.name) == "proxy" }) {
                    finalOutbound = TAG_FALLBACK_PROXY
                    needsFallbackOutbound = true
                } else {
                    // 订阅没有 MATCH，落到第一个可用的代理策略组
                    val firstProxyGroup = sub.groups.firstOrNull { classify(it.name) == "proxy" }?.name ?: TAG_FALLBACK_PROXY
                    finalOutbound = firstProxyGroup
                    needsFallbackOutbound = firstProxyGroup == TAG_FALLBACK_PROXY
                }
            }
        }
        val proxyOutbounds = JSONArray()
        if (needsFallbackOutbound) {
            proxyOutbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", TAG_FALLBACK_PROXY)
                    .put("outbounds", JSONArray(nodes.map { it.tag }))
                    .put("default", defaultTag?.takeIf { it in nodeTags } ?: nodes.first().tag),
            )
        }
        val detourTag = when {
            finalOutbound != TAG_DIRECT -> finalOutbound
            proxyGroupTags.isNotEmpty() -> sub.groups.first { classify(it.name) == "proxy" }.name
            else -> TAG_FALLBACK_PROXY
        }

        // ---- DNS：直连域名走国内 DNS，其余走经代理的远程 DoH ----
        val directServer = firstIpv4(sub.dns?.nameservers) ?: "223.5.5.5"
        val servers = JSONArray()
            .put(JSONObject().put("type", "udp").put("tag", DNS_DIRECT).put("server", directServer))
            .put(JSONObject().put("type", "https").put("tag", DNS_REMOTE).put("server", "1.1.1.1").put("detour", detourTag))
            .put(JSONObject().put("type", "local").put("tag", DNS_LOCAL))
        val dnsRules = JSONArray()
        val suffixes = linkedSetOf<String>().apply {
            addAll(dnsDirectSuffixes)
            add(".cn")
        }
        if (dnsDirectDomains.isNotEmpty() || suffixes.isNotEmpty() || dnsDirectKeywords.isNotEmpty()) {
            val rule = JSONObject().put("action", "route").put("server", DNS_DIRECT)
            if (dnsDirectDomains.isNotEmpty()) rule.put("domain", JSONArray(dnsDirectDomains))
            if (suffixes.isNotEmpty()) rule.put("domain_suffix", JSONArray(suffixes))
            if (dnsDirectKeywords.isNotEmpty()) rule.put("domain_keyword", JSONArray(dnsDirectKeywords))
            dnsRules.put(rule)
        }
        val dns = JSONObject()
            .put("servers", servers)
            .put("rules", dnsRules)
            .put("final", DNS_REMOTE)
        if (sub.dns?.ipv6 != true) dns.put("strategy", "ipv4_only")
        if (proxyOutbounds.length() == 0 && detourTag == TAG_FALLBACK_PROXY) {
            // MATCH → DIRECT 且没有任何代理策略组时，仍保证存在一个可承载远程 DNS 的出口
            proxyOutbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", TAG_FALLBACK_PROXY)
                    .put("outbounds", JSONArray(nodes.map { it.tag }))
                    .put("default", defaultTag?.takeIf { it in nodeTags } ?: nodes.first().tag),
            )
        }

        // ---- 组装 outbounds ----
        val outbounds = JSONArray()
        for (node in nodes) outbounds.put(node.outbound)
        for (i in 0 until proxyOutbounds.length()) outbounds.put(proxyOutbounds.get(i))
        for (i in 0 until groupOutbounds.length()) outbounds.put(groupOutbounds.get(i))
        outbounds.put(JSONObject().put("type", "direct").put("tag", TAG_DIRECT))

        val route = JSONObject()
            .put("rules", routeRules)
            .put("final", finalOutbound)
            .put("auto_detect_interface", true)
            .put("default_domain_resolver", DNS_DIRECT)
        if (geoipPath != null) {
            route.put(
                "rule_set",
                JSONArray().put(
                    JSONObject()
                        .put("tag", ProxyGeoIp.RULE_SET_TAG)
                        .put("type", "local")
                        .put("format", "binary")
                        .put("path", geoipPath),
                ),
            )
        }

        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", dns)
            .put("inbounds", JSONArray().put(tunInbound()))
            .put("outbounds", outbounds)
            .put("route", route)
            .toString()
    }

    internal fun tunInbound(): JSONObject = JSONObject()
        .put("type", "tun")
        .put("tag", "tun-in")
        // 同时配置 IPv4/IPv6：Android VpnService 只有在 TUN 带 IPv6 地址时才能加 ::/0 路由，
        // 否则双栈网络下应用访问 AAAA 目标会绕过隧道直连（被墙/超时），表现为代理时好时坏。
        .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
        .put("mtu", 1500)
        .put("auto_route", true)
        .put("strict_route", false)
        // mixed：TCP 走内核协议栈（省 CPU、省电），UDP 走 gvisor，兼顾性能与兼容性
        .put("stack", "mixed")

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    internal fun firstIpv4(values: List<String>?): String? {
        if (values == null) return null
        for (raw in values) {
            val value = raw.trim()
            if (IPV4.matches(value)) return value
            val host = value.substringAfter("://").substringBefore('/').substringBefore(':')
            if (host.isNotEmpty() && IPV4.matches(host)) return host
        }
        return null
    }
}
