package com.gggateway.gateway

/**
 * 解析 Clash 订阅里 Hysteria2 的「端口跳跃」字段（`ports`）。
 *
 * Clash 里该字段是字符串，例如：
 *   "20000-30000"          单区间
 *   "20000,20001-30000"    逗号分隔的多个单端口 / 闭区间
 *   "443"                  单端口
 *
 * app 层把它翻译成 sing-box hysteria2 出站的 `server_ports`（字符串数组）。
 * sing-box 的端口范围用冒号分隔（`start:end`），单端口也要展开成 `port:port`；
 * 用连字符（`start-end`）会导致内核报 `bad port range`。
 * 这里只做纯解析，不依赖 Android / JSON，便于在 JVM 上直接单测。
 */
object ProxyPortRanges {
    private const val MAX_PORT = 65_535

    /** 闭区间 [first, last]，单端口时 first == last，统一输出为 `start:end`。 */
    data class Range(val first: Int, val last: Int) {
        fun toSingBox(): String = "$first:$last"
    }

    /** 按出现顺序解析，忽略非法段并去重。空 / 非法输入返回空列表。 */
    fun parse(raw: String): List<Range> {
        if (raw.isBlank()) return emptyList()
        val result = mutableListOf<Range>()
        val seen = HashSet<String>()
        for (part in raw.split(',')) {
            val token = part.trim()
            if (token.isEmpty()) continue
            val range = parseSegment(token) ?: continue
            if (seen.add(range.toSingBox())) result += range
        }
        return result
    }

    private fun parseSegment(token: String): Range? {
        val dash = token.indexOf('-')
        if (dash <= 0) {
            val port = token.toIntOrNull() ?: return null
            if (port !in 1..MAX_PORT) return null
            return Range(port, port)
        }
        val first = token.substring(0, dash).trim().toIntOrNull() ?: return null
        val last = token.substring(dash + 1).trim().toIntOrNull() ?: return null
        if (first !in 1..MAX_PORT || last !in 1..MAX_PORT || first > last) return null
        return Range(first, last)
    }
}
