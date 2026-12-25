package com.gggateway.app

import java.util.Locale

/**
 * 根据节点名称与服务器地址自动推断地区分类，便于在代理页按地区查看与筛选。
 * 只做本地展示分类，不改变节点配置、策略组或连接行为。
 */
internal object ProxyRegions {
    const val OTHER = "其它地区"

    private data class Rule(
        val label: String,
        val keywords: List<String>,
        val code: Regex,
    )

    private fun code(vararg tokens: String): Regex =
        Regex("(?<![a-z])(" + tokens.joinToString("|") + ")(?![a-z])")

    private val rules = listOf(
        Rule("中国香港", listOf("香港", "hongkong", "hong kong", "hk-", "港岛"), code("hk")),
        Rule("中国澳门", listOf("澳门", "macau", "macao"), code("mo")),
        Rule("中国台湾", listOf("台湾", "台北", "台中", "高雄", "taiwan", "taipei"), code("tw")),
        Rule("新加坡", listOf("新加坡", "狮城", "singapore"), code("sg")),
        Rule("日本", listOf("日本", "东京", "大阪", "横滨", "japan", "tokyo", "osaka", "yokohama"), code("jp")),
        Rule("韩国", listOf("韩国", "首尔", "釜山", "korea", "seoul", "busan"), code("kr")),
        Rule("美国", listOf("美国", "洛杉矶", "纽约", "硅谷", "圣何塞", "西雅图", "达拉斯", "芝加哥", "迈阿密", "america", "losangeles", "newyork", "siliconvalley"), code("us", "usa")),
        Rule("英国", listOf("英国", "伦敦", "曼彻斯特", "uk", "london", "manchester"), code("uk", "gb")),
        Rule("德国", listOf("德国", "法兰克福", "germany", "frankfurt"), code("de")),
        Rule("法国", listOf("法国", "巴黎", "france", "paris"), code("fr")),
        Rule("荷兰", listOf("荷兰", "阿姆斯特丹", "netherlands", "amsterdam"), code("nl")),
        Rule("加拿大", listOf("加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver"), code("ca")),
        Rule("澳大利亚", listOf("澳大利亚", "澳洲", "悉尼", "墨尔本", "australia", "sydney", "melbourne"), code("au")),
        Rule("马来西亚", listOf("马来西亚", "吉隆坡", "malaysia", "kualalumpur"), code("my")),
        Rule("泰国", listOf("泰国", "曼谷", "thailand", "bangkok"), code("th")),
        Rule("越南", listOf("越南", "河内", "胡志明", "vietnam", "hanoi"), code("vn")),
        Rule("印度尼西亚", listOf("印尼", "印度尼西亚", "雅加达", "indonesia", "jakarta"), code("id")),
        Rule("印度", listOf("印度", "孟买", "india", "mumbai"), code("in")),
        Rule("俄罗斯", listOf("俄罗斯", "莫斯科", "russia", "moscow"), code("ru")),
        Rule("巴西", listOf("巴西", "圣保罗", "brazil", "saopaulo"), code("br")),
        Rule("土耳其", listOf("土耳其", "伊斯坦布尔", "turkey", "istanbul"), code("tr")),
    )

    /** 识别节点所属分类；名称优先，其次服务器域名（如 aws-sg02... 识别为新加坡）。 */
    fun of(node: ProxyNode): String {
        val text = (node.label + " " + node.server).lowercase(Locale.ROOT)
        for (rule in rules) {
            if (rule.keywords.any { text.contains(it) }) return rule.label
        }
        for (rule in rules) {
            if (rule.code.containsMatchIn(text)) return rule.label
        }
        return OTHER
    }

    /** 按出现数量降序分组，未识别的放在最后。 */
    fun group(nodes: List<ProxyNode>): List<Pair<String, List<ProxyNode>>> {
        if (nodes.isEmpty()) return emptyList()
        val byLabel = nodes.groupBy { of(it) }
        val known = rules.mapNotNull { rule -> byLabel[rule.label]?.let { rule.label to it } }
        val others = byLabel[OTHER]?.let { listOf(OTHER to it) }.orEmpty()
        return (known + others).filter { it.second.isNotEmpty() }.sortedByDescending { it.second.size }
    }
}
