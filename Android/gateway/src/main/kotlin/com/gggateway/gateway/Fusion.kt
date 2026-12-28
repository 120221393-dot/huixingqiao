package com.gggateway.gateway

import java.util.Locale
import java.util.concurrent.ThreadLocalRandom

/** Channels that can be fused into a single `fusion-<model>` model when fusion mode is enabled. */
enum class FusionChannel(val prefix: String, val label: String) {
    PLAYGROUND("pg-", "Playground"),
    VERTEX("ver-", "Vertex Express"),
    ROBIN("rb-", "Robin"),
    GEMINI_API("ai-", "Gemini API 免费 Key");

    companion object {
        fun ofPrefix(prefix: String): FusionChannel? = entries.firstOrNull { it.prefix == prefix }
    }
}

/** One fused model: a base model name available on two or more channels, with per-channel metadata kept. */
data class FusionEntry(
    val model: CatalogModel,
    val channels: List<FusionChannel>,
    val candidates: Map<FusionChannel, CatalogModel> = emptyMap(),
) {
    /** Channels that can serve this fused model with the requested thinking suffix. */
    fun eligible(thinking: String?): List<FusionChannel> = channels.filter { channel ->
        val candidate = candidates[channel] ?: return@filter thinking == null
        thinking == null || candidate.supportsThinkingVariant(thinking)
    }

    /** Picks a random eligible channel; [pick] is injectable for deterministic tests. */
    fun pick(thinking: String?, pick: (Int) -> Int = { ThreadLocalRandom.current().nextInt(it) }): FusionChannel? {
        val available = eligible(thinking)
        if (available.isEmpty()) return null
        return available[pick(available.size).coerceIn(0, available.size - 1)]
    }
}

/**
 * Fusion mode (`fusion-` models): merges the same base model across `pg-` / `ver-` / `rb-` / `ai-`
 * into a single virtual model id. Each request randomly picks one available channel; the original
 * channel-prefixed ids remain usable for clients that want a fixed channel.
 *
 * Bare fusion (`bare = true`, "同模型渠道融合"): every model is listed once using its plain upstream
 * name (no channel prefix). Requests are randomly routed across the channels that offer that model.
 */
object FusionModels {
    const val PREFIX = "fusion-"
    const val CHANNEL = "fusion"
    const val DISPLAY_CHANNEL = "融合模式"
    const val BARE_CHANNEL = "同模型渠道融合"
    const val BARE_DISPLAY_CHANNEL = "同模型渠道融合"

    fun isFusionName(raw: String): Boolean =
        raw.trim().removePrefix("models/").startsWith(PREFIX)

    fun baseName(raw: String): String =
        raw.trim().removePrefix("models/").removePrefix(PREFIX)

    fun displayId(base: String): String = PREFIX + base

    /**
     * [pgModels] must contain only actually available Playground models (backed by a signed-in account).
     * [extraModels] are the models exposed by Vertex Express / Robin / Gemini API channels.
     * When [bare] is true every available model becomes one unprefixed entry (single-channel models
     * included); otherwise only models offered by at least two channels are fused into `fusion-<model>`.
     */
    fun build(pgModels: List<CatalogModel>, extraModels: List<CatalogModel>, bare: Boolean = false): List<FusionEntry> {
        val grouped = LinkedHashMap<String, MutableList<Pair<FusionChannel, CatalogModel>>>()
        fun add(channel: FusionChannel, model: CatalogModel) {
            val key = model.name.trim().lowercase(Locale.ROOT)
            if (key.isEmpty()) return
            val list = grouped.getOrPut(key) { mutableListOf() }
            if (list.none { it.first == channel }) list += channel to model
        }
        pgModels.forEach { add(FusionChannel.PLAYGROUND, it) }
        extraModels.forEach { model ->
            val channel = FusionChannel.ofPrefix(model.prefix) ?: return@forEach
            if (channel != FusionChannel.PLAYGROUND) add(channel, model)
        }
        return grouped.mapNotNull { (name, items) ->
            // Classic fusion only merges models offered by at least two channels; single-channel models stay as-is.
            if (!bare && items.size < 2) return@mapNotNull null
            val representative = items.first().second
            val levels = CatalogModel.canonicalThinkingLevels.filter { level ->
                items.any { it.second.effectiveThinkingLevels.contains(level) }
            }
            val channels = items.map { it.first }
            val model = representative.copy(
                name = name,
                displayName = if (bare) {
                    representative.displayName.ifBlank { name }
                } else {
                    "融合 · ${representative.displayName.ifBlank { name }}"
                },
                description = (if (bare) "同模型渠道融合 · " else "融合模式 · ") +
                    channels.joinToString(" / ") { it.label } + "（后台随机调用）",
                prefix = if (bare) "" else PREFIX,
                minimumTier = null,
                requiresPaidPlan = false,
                thinkingLevels = levels.takeIf { it.isNotEmpty() },
            )
            FusionEntry(model, channels, items.associate { it.first to it.second })
        }.sortedBy { it.model.name }
    }
}
