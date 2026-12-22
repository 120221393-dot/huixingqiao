package com.gggateway.gateway

import java.util.Locale

/**
 * Local "balance" (quota remaining) view for the Vertex Express channel. Google does not expose
 * a real balance/credit endpoint, so these snapshots are derived from the gateway's own quota
 * windows, key status and the invocation records of the current quota cycle. Each channel has
 * its own snapshot type so the app can present them strictly separated.
 */
data class VertexRouteBalance(
    val keyId: String,
    val keyLabel: String,
    val keyIndex: Int,
    val region: String,
    val usedInWindow: Int,
    val limit: Int,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val keyCooling: Boolean,
    val keyCooldownUntil: Long,
    val lastError: String = "",
) {
    /** True when the route cannot accept a request right now (key-level or route-level cooldown). */
    val blocked: Boolean get() = keyCooling || cooling
    val remaining: Int get() = if (blocked) 0 else (limit - usedInWindow).coerceAtLeast(0)
    val activeCooldownUntil: Long get() = if (keyCooling) maxOf(keyCooldownUntil, cooldownUntil) else cooldownUntil
}

/** Per-minute quota balance of one `ver-*` model, summed over every configured key and region. */
data class VertexModelBalance(
    val model: String,
    val id: String,
    val routes: List<VertexRouteBalance>,
    val source: String,
    val todayCalls: Int = 0,
    val todayErrors: Int = 0,
    val todayUsd: Double = 0.0,
) {
    val remaining: Int get() = routes.sumOf { it.remaining }
    val capacity: Int get() = routes.sumOf { it.limit }
    val blockedRoutes: Int get() = routes.count { it.blocked }
}

object ChannelBalances {
    /**
     * Builds the balance of every Vertex Express model from the configured keys, their runtime
     * route windows and the records of the current quota cycle. Routes that were never used have
     * no runtime window yet and are counted as fully available at the model's base rate.
     */
    fun vertexModels(
        keys: List<VertexKey>,
        statuses: List<VertexKeyStatus>,
        cycleRecords: List<InvocationRecord>,
        modelNames: List<String> = VertexModels.NAMES,
    ): List<VertexModelBalance> {
        val statusById = statuses.associateBy { it.id }
        val active = keys.withIndex().filter { it.value.key.isNotBlank() }.map { (index, key) ->
            val status = statusById[key.id]
            VertexKeySlot(key, status, index + 1, status?.label ?: key.label.ifBlank { "密钥${index + 1}" })
        }
        val vertexRecords = cycleRecords.filter { it.channel == VertexModels.CHANNEL }
        return modelNames.map { raw ->
            val model = VertexModels.baseName(raw).lowercase(Locale.ROOT)
            val quota = VertexModels.quotaFor(model)
            val regions = if (VertexModels.isFourSeries(model)) listOf("eu.rep", "us.rep") else listOf("global")
            val routes = active.flatMap { slot ->
                val status = slot.status
                regions.map { region ->
                    val route = status?.routes?.firstOrNull { it.model == model && it.region == region }
                    VertexRouteBalance(
                        keyId = slot.key.id,
                        keyLabel = slot.label,
                        keyIndex = slot.index,
                        region = region,
                        usedInWindow = route?.usedInWindow ?: 0,
                        limit = route?.limit ?: quota.rpm,
                        cooling = route?.cooling ?: false,
                        cooldownUntil = route?.cooldownUntil ?: 0L,
                        keyCooling = status?.cooling ?: false,
                        keyCooldownUntil = status?.cooldownUntil ?: 0L,
                        lastError = route?.lastError.orEmpty(),
                    )
                }
            }
            val matching = vertexRecords.filter { vertexBase(it) == model }
            val ok = matching.filter { it.status == InvocationStatus.SUCCESS }
            VertexModelBalance(
                model = model,
                id = VertexModels.displayId(model),
                routes = routes,
                source = quota.source,
                todayCalls = ok.size,
                todayErrors = matching.count { it.status == InvocationStatus.ERROR },
                todayUsd = ok.sumOf { it.estimatedUsd ?: 0.0 },
            )
        }
    }

    private data class VertexKeySlot(val key: VertexKey, val status: VertexKeyStatus?, val index: Int, val label: String)

    private fun vertexBase(record: InvocationRecord): String =
        VertexModels.baseName(record.upstreamModel.ifBlank { record.model }).lowercase(Locale.ROOT)
}
