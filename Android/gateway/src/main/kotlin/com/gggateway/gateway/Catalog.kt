package com.gggateway.gateway

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

@Serializable
data class CatalogModel(
    val name: String = "",
    val displayName: String = name,
    val version: String? = null,
    val description: String? = null,
    val inputLimit: Long? = null,
    val outputLimit: Long? = null,
    val continuationLimit: Long? = null,
    val minimumTier: AccountTier? = null,
    val thinkingLevels: List<String>? = null,
    val requiresPaidPlan: Boolean? = null,
    /** Model-id prefix: `pg-` for the account-pool channel, `ver-` for Vertex Express, `rb-` for Robin. */
    val prefix: String = "pg-",
) {
    val id: String get() = "$prefix$name"
    /** 最低订阅等级标记（供 /v1/models 与客户端按等级展示）：free / pro / ultra。 */
    val minimumTierName: String get() = minimumTier?.quotaTier?.name?.lowercase() ?: "free"
    val totalOutput: Long? get() = continuationLimit ?: outputLimit
    val effectiveRequiresPaidPlan: Boolean
        get() = requiresPaidPlan ?: Catalog.builtInRequiresPaidPlan(name)

    val effectiveThinkingLevels: List<String>
        get() {
            val raw = thinkingLevels ?: Catalog.fallbackThinkingLevels(name)
            val allowed = raw.map { it.trim().uppercase() }.toSet()
            return canonicalThinkingLevels.filter { it in allowed }
        }

    val supportsThinkingLevelControl: Boolean
        get() = effectiveThinkingLevels.isNotEmpty()

    fun supportedThinkingVariants(): List<Pair<String, String>> =
        effectiveThinkingLevels.map { level -> "-${level.lowercase()}" to level }

    fun supportsThinkingVariant(level: String): Boolean =
        level.trim().uppercase() in effectiveThinkingLevels

    fun clampThinkingLevel(level: String): String? {
        val supported = effectiveThinkingLevels
        if (supported.isEmpty()) return null
        val normalized = level.trim().uppercase()
        if (normalized in supported) return normalized
        val rank = thinkingLevelRank(normalized) ?: return null
        val ranked = supported.mapNotNull { candidate -> thinkingLevelRank(candidate)?.let { candidate to it } }
        if (ranked.isEmpty()) return null
        val lowest = ranked.first()
        val highest = ranked.last()
        return when {
            rank < lowest.second -> lowest.first
            rank > highest.second -> highest.first
            else -> ranked.minBy { (_, candidateRank) -> kotlin.math.abs(candidateRank - rank) }.first
        }
    }

    fun availableTo(tier: AccountTier): Boolean {
        if (minimumTier == AccountTier.UNKNOWN) return false
        if (tier == AccountTier.UNKNOWN) return true
        val required = minimumTier ?: return !(effectiveRequiresPaidPlan && tier.isTrial)
        if (effectiveRequiresPaidPlan && tier.isTrial) return false
        return when (required.quotaTier) {
            AccountTier.ULTRA -> tier == AccountTier.ULTRA || tier == AccountTier.ULTRA_TRIAL
            AccountTier.PRO -> tier == AccountTier.PRO || tier == AccountTier.PRO_TRIAL ||
                tier == AccountTier.ULTRA || tier == AccountTier.ULTRA_TRIAL
            else -> true
        }
    }

    companion object {
        val canonicalThinkingLevels = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH")

        internal fun thinkingLevelRank(level: String): Int? = when (level.trim().uppercase()) {
            "MINIMAL" -> 0
            "LOW" -> 1
            "MEDIUM" -> 2
            "HIGH" -> 3
            "XHIGH" -> 4
            "MAX" -> 5
            else -> null
        }
    }
}

data class CatalogEntry(val model: CatalogModel, val accountIds: Set<String>) {
    val requiresTier: AccountTier? get() = model.minimumTier.takeIf { accountIds.isEmpty() }
}

data class ModelSpec(val requestId: String, val model: CatalogModel, val thinking: String? = null)

enum class ModelFamily(val label: String) {
    ALL("全部"), GEMINI_3("Gemini 3"), GEMINI_4("Gemini 4"), GEMMA("Gemma");

    fun includes(model: CatalogModel): Boolean = when (this) {
        ALL -> true
        GEMINI_3 -> Regex("^gemini-3(?:[.-].*|$)").matches(model.name)
        GEMINI_4 -> Regex("^gemini-4(?:[.-].*|$)").matches(model.name)
        GEMMA -> model.name == "gemma" || model.name.startsWith("gemma-")
    }
}

data class Catalog(
    val entries: List<CatalogEntry>,
    val usesDefaults: Boolean,
    /** Vertex Express / Robin / Gemini API models (`ver-` / `rb-` / `ai-` prefixes) served by the same gateway. */
    val vertexModels: List<CatalogModel> = emptyList(),
    /** Virtual `fusion-` models (only populated when fusion mode is enabled). */
    val fusionEntries: List<FusionEntry> = emptyList(),
    /** 同模型渠道融合（无前缀）条目：每个模型只出现一次，名称不带渠道前缀（仅在该开关开启时填充）。 */
    val bareEntries: List<FusionEntry> = emptyList(),
    /** 是否处于同模型渠道融合（无前缀）列表模式。 */
    val bareFusion: Boolean = false,
) {
    val models: List<CatalogModel> get() = entries.filter { it.requiresTier == null }.map { it.model }

    /**
     * Every model-id exposed by /v1/models and /v1beta/models.
     * In bare fusion mode only the unprefixed fused ids are listed (one per model);
     * otherwise: account pool, extra channels, then `fusion-` models.
     */
    val allModels: List<CatalogModel>
        get() = if (bareFusion && bareEntries.isNotEmpty()) bareEntries.map { it.model }
        else models + vertexModels + fusionEntries.map { it.model }

    // Only direct requests use this fallback. The public listing stays tied to discovery.
    internal fun requestEntry(name: String): CatalogEntry? =
        entries.firstOrNull { it.model.name == name }
            ?: builtIn.firstOrNull { it.name == name }?.let { CatalogEntry(it, emptySet()) }

    fun accepts(account: Account, upstreamModel: String): Boolean {
        val canonical = canonicalUpstreamModel(upstreamModel)
        if (canonical.isEmpty() || resolve(canonical) == null) return false
        val entry = entries.firstOrNull { it.model.name == canonical }
        if (entry != null) return entry.accepts(account, usesDefaults)
        val directory = account.models?.filterNot { isExcludedAlias(it.name) }
        if (!directory.isNullOrEmpty()) {
            return directory.any { it.name == canonical && it.availableTo(account.tier) }
        }
        return builtInTierAllows(canonical, account.tier)
    }

    fun resolve(raw: String): ModelSpec? {
        val requested = raw.trim().removePrefix("models/")
        if (FusionModels.isFusionName(requested)) {
            var fusedName = requested.removePrefix(FusionModels.PREFIX)
            val suffix = thinkingSuffixes.firstOrNull { fusedName.endsWith(it) }
            val thinking = suffix?.removePrefix("-")?.uppercase()
            if (suffix != null) fusedName = fusedName.removeSuffix(suffix)
            if (isExcludedAlias(fusedName)) return null
            val fused = fusionEntries.firstOrNull { it.model.name == fusedName } ?: return null
            if (thinking != null && !fused.model.supportsThinkingVariant(thinking)) return null
            return ModelSpec(requested, fused.model, thinking)
        }
        if (bareFusion) resolveBare(requested)?.let { return it }
        var name = requested.removePrefix("pg-")
        val suffix = thinkingSuffixes.firstOrNull { name.endsWith(it) }
        val thinking = suffix?.removePrefix("-")?.uppercase()
        if (suffix != null) name = name.removeSuffix(suffix)
        if (isExcludedAlias(name)) return null
        val known = requestEntry(name)?.model
            ?: return null
        if (thinking != null && !known.supportsThinkingVariant(thinking)) return null
        return ModelSpec(requested, known, thinking)
    }

    /** 同模型渠道融合：解析无前缀模型名（含思考档位后缀），返回虚拟模型规格。 */
    private fun resolveBare(requested: String): ModelSpec? {
        var name = requested
        val suffix = thinkingSuffixes.firstOrNull { name.endsWith(it) }
        val thinking = suffix?.removePrefix("-")?.uppercase()
        if (suffix != null) name = name.removeSuffix(suffix)
        if (isExcludedAlias(name)) return null
        val entry = bareEntries.firstOrNull { it.model.name == name } ?: return null
        if (thinking != null && !entry.model.supportsThinkingVariant(thinking)) return null
        return ModelSpec(requested, entry.model, thinking)
    }

    fun list(protocol: ApiProtocol, query: Map<String, String>): JsonElement = when (protocol) {
        ApiProtocol.GEMINI -> {
            val start = query["pageToken"]?.let { cursor(it) + 1 } ?: 0
            val candidates = allModels.drop(start)
            val page = candidates.take(size(query["pageSize"], 50))
            objectOf("models" to JsonArray(page.map { details(it, protocol) }),
                "nextPageToken" to value(page.lastOrNull()?.id?.takeIf { candidates.size > page.size }))
        }
        else -> objectOf("object" to value("list"), "data" to JsonArray(allModels.map { details(it, protocol) }))
    }

    private fun cursor(id: String): Int = allModels.indexOfFirst { it.id == id }.also {
        require(it >= 0) { "Invalid model list pagination parameters" }
    }

    private fun size(raw: String?, default: Int): Int = raw?.let {
        requireNotNull(it.toIntOrNull()?.takeIf { it > 0 }) { "Invalid model list pagination parameters" }.coerceAtMost(1000)
    } ?: default

    companion object {
        // Capability codes from MakerSuite ListModels:
        // 1 = text output, 19 = image generation, 20 = video generation, 21 = image output,
        // 22 = audio/music output, 26 = live bidi, 37 = speech TTS, 53 = music generation.
        private const val CAPABILITY_TEXT_OUTPUT = 1
        private val NON_CHAT_CAPABILITIES = setOf(19, 20, 21, 22, 26, 37, 53)
        private val validId = Regex("[a-z0-9_.-]+")
        val thinkingSuffixes = listOf("-minimal", "-low", "-medium", "-high", "-xhigh")

        // ListModels field 72[6] thinking level enum codes (5 is EXTRA_HIGH, represented internally as XHIGH).
        private val listModelsThinkingLevelCodes = mapOf(
            1 to "LOW",
            2 to "MEDIUM",
            3 to "HIGH",
            4 to "MINIMAL",
            5 to "XHIGH",
        )

        fun fallbackThinkingLevels(model: String): List<String> {
            val lower = model.trim().lowercase()
            return when {
                lower == "gemini-helium" ->
                    listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH")
                lower == "gemini-4-hydrogen" || lower == "gemini-4-neon" ->
                    listOf("LOW", "MEDIUM", "HIGH", "XHIGH")
        lower in setOf("gemini-3-flash-preview", "gemini-3.1-flash-lite", "gemini-3.5-flash-lite") ->
            listOf("MINIMAL", "LOW", "MEDIUM", "HIGH")
                lower.startsWith("gemini-3") || lower.startsWith("gemini-4") ->
                    listOf("LOW", "MEDIUM", "HIGH")
                else -> emptyList()
            }
        }

        fun supportsThinkingVariant(model: String, level: String): Boolean =
            level.trim().uppercase() in fallbackThinkingLevels(model)

        val defaultUpstreamModels: List<String>
            get() = builtIn.map { it.name }

        fun canonicalUpstreamModel(raw: String): String {
            var name = raw.trim().removePrefix("models/")
            if (name.isEmpty()) return ""
            val suffix = thinkingSuffixes.firstOrNull { name.endsWith(it, ignoreCase = true) }
            if (suffix != null) name = name.dropLast(suffix.length)
            name = name.removePrefix("pg-")
            return name
        }

        fun canonicalDisplayModel(raw: String): String {
            val upstream = canonicalUpstreamModel(raw)
            if (upstream.isEmpty()) return ""
            return if (upstream.startsWith("pg-")) upstream else "pg-$upstream"
        }

        fun isExcludedAlias(upstreamModel: String): Boolean =
            upstreamModel.trim().lowercase().endsWith("-latest")

        fun isKnownBuiltInModel(upstreamModel: String): Boolean {
            val canonical = canonicalUpstreamModel(upstreamModel)
            return canonical in defaultUpstreamModels
        }

        fun builtInRequiresPaidPlan(upstreamModel: String): Boolean = when (canonicalUpstreamModel(upstreamModel)) {
            "gemini-4-neon", "gemini-4-carbon" -> true
            else -> false
        }

        fun builtInTierAllows(upstreamModel: String, tier: AccountTier): Boolean {
            if (tier == AccountTier.UNKNOWN) return true
            return when (canonicalUpstreamModel(upstreamModel)) {
                "gemini-4-neon" -> tier == AccountTier.PRO || tier == AccountTier.ULTRA
                "gemini-3.1-pro-preview" -> tier == AccountTier.PRO || tier == AccountTier.PRO_TRIAL ||
                    tier == AccountTier.ULTRA || tier == AccountTier.ULTRA_TRIAL
                "gemini-4-carbon" -> tier == AccountTier.ULTRA
                else -> true
            }
        }

        private fun parseThinkingLevels(node: JsonElement?): List<String> {
            val codes = node.items.mapNotNull { it.integer }
            if (codes.isEmpty()) return emptyList()
            val mapped = codes.mapNotNull { listModelsThinkingLevelCodes[it] }.toSet()
            return CatalogModel.canonicalThinkingLevels.filter { it in mapped }
        }

        fun parse(body: String): List<CatalogModel> {
            val rows = parseJson(body)[0] as? JsonArray ?: error("ListModels 返回了无法识别的模型目录")
            require(rows.isEmpty() || rows.any { it[0].text?.startsWith("models/") == true && it[7] is JsonArray }) {
                "ListModels 返回了无法识别的模型目录"
            }
            return rows.mapNotNull { row ->
                val name = row[0].text?.takeIf { it.startsWith("models/") }?.removePrefix("models/") ?: return@mapNotNull null
                val capabilities = row[64].items.mapNotNull { it.integer }
                // row[78] (proto 79) is Interactions API config: type 1 (row[78][3] == 1) is Interactions/Agent-only,
                // while type 2 is dual-mode (supports both GenerateContent chat and Interactions).
                val isInteractionsOnly = row[78][3].integer == 1
                val hasNonChatPayload = row[66].items.isNotEmpty() || row[68].items.isNotEmpty() ||
                    row[70].items.isNotEmpty() || row[75].items.isNotEmpty() ||
                    row[76].items.isNotEmpty() || isInteractionsOnly || row[89].items.isNotEmpty()
                if (!name.matches(validId) || isExcludedAlias(name) || row[7].items.none { it.text == "generateContent" } ||
                    CAPABILITY_TEXT_OUTPUT !in capabilities || capabilities.any { it in NON_CHAT_CAPABILITIES } ||
                    hasNonChatPayload) return@mapNotNull null
                val limit = row[6].long
                val modes = row[82].items.mapNotNull { it.integer }
                // Capabilities: 25 = thinking, 52 = thinking_level.
                val thinkingLevels = if (52 in capabilities) {
                    parseThinkingLevels(row[71][6]).ifEmpty {
                        fallbackThinkingLevels(name).ifEmpty { listOf("LOW", "MEDIUM", "HIGH") }
                    }
                } else {
                    emptyList()
                }
                val requiresPaidPlan = row[95].boolean == true || row[95].integer == 1
                // Capability 91 only advertises native continuation checkpoints (currently gemini-4-* / helium),
                // but long-output continuation is enabled for every Playground model; if an upstream rejects the
                // continuation parameters PlaygroundClient retries the same request without them.
                val declaredContinuation = listOfNotNull(row[85].long, limit).firstOrNull { it > 0 } ?: 0L
                val continuationLimit = maxOf(DEFAULT_CONTINUATION_LIMIT, declaredContinuation)
                CatalogModel(name, row[3].text ?: name, row[2].text, row[4].text, row[5].long, limit,
                    continuationLimit,
                    if (3 in modes) AccountTier.PRO else AccountTier.ULTRA.takeIf { 4 in modes },
                    thinkingLevels,
                    requiresPaidPlan)
            }.distinctBy { it.name }
        }

        fun merge(accounts: List<Account>, vertexModels: List<CatalogModel> = emptyList(),
                  fusion: Boolean = false, bareFusion: Boolean = false): Catalog {
            val loggedIn = accounts.filter { it.enabled && it.signedIn && !it.loginRequired }
            val defaults = loggedIn.none { account ->
                account.models.orEmpty().any { it.name.matches(validId) && !isExcludedAlias(it.name) }
            }
            val entries = linkedMapOf<String, CatalogEntry>()
            for (account in loggedIn) {
                for (raw in if (defaults) builtIn else account.models.orEmpty()) {
                    // Older saved catalogs (and upstream models without continuation metadata) get the
                    // continuation ceiling here so long-output continuation is on for every Playground model.
                    val candidate = if (raw.continuationLimit == null) raw.copy(continuationLimit = DEFAULT_CONTINUATION_LIMIT) else raw
                    if (!candidate.name.matches(validId) || isExcludedAlias(candidate.name)) continue
                    val previous = entries[candidate.name]
                    val ids = previous?.accountIds.orEmpty()
                    val eligible = candidate.availableTo(account.tier)
                    val model = when {
                        previous == null || ids.isEmpty() && eligible -> candidate
                        ids.isEmpty() && candidate.minimumTier == AccountTier.PRO -> previous.model.copy(
                            minimumTier = AccountTier.PRO,
                            requiresPaidPlan = candidate.effectiveRequiresPaidPlan,
                            thinkingLevels = previous.model.thinkingLevels ?: candidate.thinkingLevels,
                        )
                        (eligible || ids.isEmpty()) &&
                            previous.model.thinkingLevels == null && candidate.thinkingLevels != null ->
                            previous.model.copy(thinkingLevels = candidate.thinkingLevels)
                        else -> previous.model
                    }
                    entries[candidate.name] = CatalogEntry(model, if (eligible) ids + account.id else ids)
                }
            }
            // 未登录账号时仍保留内置目录的等级标记，避免免费账号误以为 Neon/Carbon 可用。
            if (defaults && loggedIn.isEmpty()) {
                // 没有已登录的 Playground 账号时，内置目录仅作为预览，不参与融合模型。
                val fusionEntries = if (fusion) FusionModels.build(emptyList(), vertexModels) else emptyList()
                val bareEntries = if (bareFusion) FusionModels.build(emptyList(), vertexModels, bare = true) else emptyList()
                return Catalog(builtIn.map { CatalogEntry(it, emptySet()) }, true, vertexModels, fusionEntries, bareEntries, bareFusion)
            }
            val sorted = entries.values.sortedBy { it.model.name }
            val pgAvailable = sorted.filter { it.requiresTier == null && it.accountIds.isNotEmpty() }.map { it.model }
            val fusionEntries = if (fusion) FusionModels.build(pgAvailable, vertexModels) else emptyList()
            val bareEntries = if (bareFusion) FusionModels.build(pgAvailable, vertexModels, bare = true) else emptyList()
            return Catalog(sorted, defaults, vertexModels, fusionEntries, bareEntries, bareFusion)
        }

        private val builtIn = listOf("gemini-3-flash-preview", "gemini-3.1-flash-lite", "gemini-3.1-pro-preview",
            "gemini-3.5-flash-lite", "gemini-3.8-flash",
            "gemini-4-carbon", "gemini-4-hydrogen", "gemini-4-neon", "gemini-helium").map { name ->
            val limit = when (name) {
                "gemini-4-carbon" -> 32_768L
                else -> 65_536L
            }
            val tier = when (name) {
                "gemini-4-neon", "gemini-3.1-pro-preview" -> AccountTier.PRO
                "gemini-4-carbon" -> AccountTier.ULTRA
                else -> null
            }
            val requiresPaidPlan = builtInRequiresPaidPlan(name)
            CatalogModel(
                name = name,
                outputLimit = limit,
                continuationLimit = DEFAULT_CONTINUATION_LIMIT,
                minimumTier = tier,
                thinkingLevels = fallbackThinkingLevels(name),
                requiresPaidPlan = requiresPaidPlan,
            )
        }

        /** Total output ceiling (tokens) when upstream checkpoints are used to continue long answers. */
        const val DEFAULT_CONTINUATION_LIMIT = 1_048_576L

        fun details(model: CatalogModel, protocol: ApiProtocol): JsonElement = when (protocol) {
            ApiProtocol.GEMINI -> objectOf("name" to value("models/${model.id}"), "baseModelId" to value(model.name),
                "displayName" to value(model.displayName), "version" to value(model.version), "description" to value(model.description),
                "inputTokenLimit" to value(model.inputLimit), "outputTokenLimit" to value(model.totalOutput),
                "minimumTier" to value(model.minimumTierName),
                "requiresPaidPlan" to value(model.effectiveRequiresPaidPlan),
                "supportedGenerationMethods" to wireList(value("generateContent"), value("streamGenerateContent")))
            else -> objectOf("id" to value(model.id), "object" to value("model"), "created" to value(1_700_000_000),
                "owned_by" to value(when (model.prefix) {
                    VertexModels.PREFIX -> "google-vertex-express"
                    GeminiApiModels.PREFIX -> "google-aistudio-free"
                    RobinModels.PREFIX -> "google-robin"
                    FusionModels.PREFIX -> "fusion"
                    "" -> "fusion"
                    else -> "google-aistudio-playground"
                }),
                "minimum_tier" to value(model.minimumTierName),
                "requires_paid_plan" to value(model.effectiveRequiresPaidPlan),
                "context_length" to value(model.inputLimit), "max_output_tokens" to value(model.totalOutput))
        }
    }
}
