package com.gggateway.gateway

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Locale

/** 报错自动分类（本地错误中心用）。 */
enum class ErrorCategory(val label: String, val hint: String) {
    SIGNATURE("签名 / 验签", "WAA / 页面签名超时或无效：多为签名网页加载失败或网络不通，检查网络后重试或切换签名模式"),
    REGION("地区限制", "当前出口或账号地区不受支持：切换受支持地区的代理节点后重试"),
    AUTH("账号 / 认证", "登录失效、账号需要验证或未授权：重新登录 / 完成验证，或切换账号"),
    QUOTA("额度 / 限流", "额度、限流或冷却中：等待额度重置或切换账号 / Key"),
    NETWORK("网络 / 代理", "连接被重置、DNS 解析失败或超时：检查网络、代理节点与分流规则"),
    MODEL("模型 / 参数", "请求参数、模型名或工具调用签名问题：检查请求内容与模型"),
    CONFIG("服务配置", "渠道未启用、无可用账号或 WebView 不支持等服务配置问题"),
    OTHER("其他", "未归类错误"),
}

object ErrorClassifier {
    private val rules: List<Pair<ErrorCategory, List<String>>> = listOf(
        ErrorCategory.SIGNATURE to listOf("签名", "waa 初始化", "waa", "snapshot", "proof"),
        ErrorCategory.REGION to listOf("region not supported", "location is not supported", "地区", "country not supported"),
        ErrorCategory.AUTH to listOf("登录", "认证", "verification", "verify", "unauthorized", "401", "free_tier_verification_required",
            "重新授权", "未授权", "auth", "账号需"),
        ErrorCategory.QUOTA to listOf("429", "quota", "rate limit", "rate_limit", "冷却", "额度", "exhaust", "resource_exhausted", "请求过于频繁"),
        ErrorCategory.NETWORK to listOf("connection reset", "err_name_not_resolved", "err_connection", "err_network", "err_internet",
            "err_timed_out", "stream was reset", "protocol_error", "unexpected eof", "broken pipe", "socket", "connect",
            "timed out", "timeout", "超时", "中断", "无法连接", "network", "dns", "上游传输"),
        ErrorCategory.MODEL to listOf("invalid_argument", "invalid argument", "unknown model", "thought_signature", "not found",
            "unsupported", "参数", "模型不支持", "tool"),
        ErrorCategory.CONFIG to listOf("webview", "尚未", "暂无可用账号", "渠道未启用", "未配置", "需要付费", "此模型需要", "无可用账号"),
    )

    fun classify(record: InvocationRecord): ErrorCategory {
        val text = listOfNotNull(record.error, record.errorStatus, record.httpStatus?.toString(),
            record.events.lastOrNull()?.detail).joinToString(" ").lowercase(Locale.ROOT)
        if (text.isNotBlank()) {
            for ((category, keywords) in rules) {
                if (keywords.any { it in text }) return category
            }
        }
        return when (record.httpStatus) {
            401 -> ErrorCategory.AUTH
            429 -> ErrorCategory.QUOTA
            400, 404 -> ErrorCategory.MODEL
            502, 503, 504 -> ErrorCategory.NETWORK
            else -> ErrorCategory.OTHER
        }
    }
}

/** 一条本地报错条目（自动分类，独立于调用记录可手动清理 / 导出）。 */
@Serializable
data class ErrorEntry(
    val id: String = "",
    val time: Long = System.currentTimeMillis(),
    val category: String = ErrorCategory.OTHER.name,
    val model: String = "",
    val channel: String = "",
    val accountLabel: String = "",
    val httpStatus: Int? = null,
    val message: String = "",
    val requestId: String = "",
) {
    val categoryValue: ErrorCategory
        get() = ErrorCategory.entries.firstOrNull { it.name == category } ?: ErrorCategory.OTHER

    companion object {
        fun from(record: InvocationRecord): ErrorEntry = ErrorEntry(
            id = record.id,
            time = record.startedAt,
            category = ErrorClassifier.classify(record).name,
            model = record.model.ifBlank { record.upstreamModel },
            channel = record.channel,
            accountLabel = record.accountLabel,
            httpStatus = record.httpStatus,
            message = (record.error ?: "HTTP ${record.httpStatus ?: "—"}").takeUtf16Safe(4000),
            requestId = record.id,
        )
    }
}

/** 本地报错中心存储：应用私有目录下的 errors.jsonl，滚动保留最近 500 条。 */
class ErrorStore(private val dir: File) {
    companion object {
        const val MAX_ENTRIES = 500
    }

    private val lock = Any()
    private val file: File get() = File(dir, "errors.jsonl")
    private val mutableEntries = MutableStateFlow<List<ErrorEntry>>(emptyList())
    val entries = mutableEntries.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val rows = runCatching {
                if (!file.isFile) emptyList() else file.bufferedReader().useLines { lines ->
                    lines.mapNotNull { line -> runCatching { gatewayJson.decodeFromString<ErrorEntry>(line) }.getOrNull() }.toList()
                }
            }.getOrDefault(emptyList())
            mutableEntries.value = rows.filter { it.id.isNotBlank() }.distinctBy { it.id }
                .sortedByDescending { it.time }.take(MAX_ENTRIES)
        }
    }

    suspend fun record(entry: ErrorEntry) = withContext(Dispatchers.IO) {
        if (entry.id.isBlank()) return@withContext
        synchronized(lock) {
            runCatching {
                dir.mkdirs()
                file.appendBytes((gatewayJson.encodeToString(entry) + "\n").toByteArray(Charsets.UTF_8))
            }
            val next = (listOf(entry) + mutableEntries.value.filterNot { it.id == entry.id })
                .sortedByDescending { it.time }
            if (next.size > MAX_ENTRIES * 2) {
                val kept = next.take(MAX_ENTRIES)
                runCatching {
                    val temp = File(dir, "errors.jsonl.tmp")
                    temp.writeBytes(kept.joinToString("\n") { gatewayJson.encodeToString(it) }.plus("\n").toByteArray(Charsets.UTF_8))
                    if (!temp.renameTo(file)) {
                        temp.copyTo(file, overwrite = true)
                        temp.delete()
                    }
                }
                mutableEntries.value = kept
            } else {
                mutableEntries.value = next.take(MAX_ENTRIES)
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching { file.delete() }
            mutableEntries.value = emptyList()
        }
    }

    /** 可读文本报告：按分类汇总 + 每条报错。 */
    suspend fun exportText(): String = withContext(Dispatchers.IO) {
        val rows = mutableEntries.value
        val grouped = rows.groupBy { it.categoryValue }
        buildString {
            appendLine("汇星桥 · 报错报告")
            appendLine("共 ${rows.size} 条报错")
            appendLine()
            appendLine("== 分类汇总 ==")
            ErrorCategory.entries.forEach { category ->
                val count = grouped[category].orEmpty().size
                if (count > 0) appendLine("- ${category.label}：$count 条（${category.hint}）")
            }
            appendLine()
            ErrorCategory.entries.forEach { category ->
                val list = grouped[category].orEmpty()
                if (list.isEmpty()) return@forEach
                appendLine("== ${category.label}（${list.size} 条）==")
                list.forEach { entry ->
                    val time = QuotaDay.monthDayHourMinute(java.time.Instant.ofEpochMilli(entry.time))
                    appendLine("[$time] ${entry.model.ifBlank { "—" }} · 账号 ${entry.accountLabel.ifBlank { "—" }} · HTTP ${entry.httpStatus ?: "—"}")
                    appendLine("  ${entry.message.ifBlank { "—" }}")
                }
                appendLine()
            }
        }
    }

    /** 机器可读 JSON 数组（每条报错含分类、原始错误与请求 ID）。 */
    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        gatewayJson.encodeToString(mutableEntries.value)
    }
}
