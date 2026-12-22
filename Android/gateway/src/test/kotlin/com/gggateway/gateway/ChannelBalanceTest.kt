package com.gggateway.gateway

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChannelBalanceTest {

    private fun vertexRecord(
        model: String,
        status: InvocationStatus = InvocationStatus.SUCCESS,
        usd: Double? = null,
        upstream: String = model,
    ) = InvocationRecord(
        model = model,
        upstreamModel = upstream,
        status = status,
        channel = VertexModels.CHANNEL,
        estimatedUsd = usd,
    )

    @Test
    fun vertexBalanceSumsKeysAndRegionsAndSkipsCoolingRoutes() {
        val keys = listOf(
            VertexKey(id = "k1", key = "AQ.key1", label = "密钥一"),
            VertexKey(id = "k2", key = "AQ.key2", label = ""),
            VertexKey(id = "k3", key = "   ", label = "空 Key"),
        )
        val statuses = listOf(
            VertexKeyStatus(
                id = "k1", label = "密钥一", masked = "AQ.…1", cooling = false, cooldownUntil = 0L, uses = 3, errors = 1, lastError = "",
                routes = listOf(
                    VertexRouteStatus(model = "gemini-4-carbon", region = "eu.rep", cooling = false, cooldownUntil = 0L, usedInWindow = 1, limit = 2, cap = 3),
                    VertexRouteStatus(model = "gemini-4-carbon", region = "us.rep", cooling = true, cooldownUntil = 999L, usedInWindow = 2, limit = 2, cap = 3, lastError = "429"),
                ),
            ),
            VertexKeyStatus(id = "k2", label = "密钥二", masked = "AQ.…2", cooling = false, cooldownUntil = 0L, uses = 0, errors = 0, lastError = ""),
            VertexKeyStatus(id = "k3", label = "空 Key", masked = "", cooling = false, cooldownUntil = 0L, uses = 0, errors = 0, lastError = ""),
        )
        val records = listOf(
            // The base model comes from upstreamModel even when only the record model was stored.
            vertexRecord("ver-gemini-4-carbon", usd = 0.12, upstream = "ver-gemini-4-carbon"),
            vertexRecord("ver-gemini-4-carbon", status = InvocationStatus.ERROR),
            InvocationRecord(model = "rb-gemini-helium", upstreamModel = "rb-gemini-helium", status = InvocationStatus.SUCCESS, channel = RobinModels.CHANNEL),
            InvocationRecord(model = "pg-gemini", upstreamModel = "gemini", status = InvocationStatus.SUCCESS),
        )

        val balances = ChannelBalances.vertexModels(keys, statuses, records).associateBy { it.model }

        val carbon = balances.getValue("gemini-4-carbon")
        // 2 active keys (blank key skipped) × 2 regions (eu.rep + us.rep) = 4 routes.
        assertEquals(4, carbon.routes.size)
        assertEquals(VertexModels.displayId("gemini-4-carbon"), carbon.id)
        // k1/eu: 2-1=1, k1/us cooling: 0, k2/eu: 3, k2/us: 3
        assertEquals(7, carbon.remaining)
        assertEquals(2 + 2 + 3 + 3, carbon.capacity)
        assertEquals(1, carbon.blockedRoutes)
        assertEquals(1, carbon.todayCalls)
        assertEquals(1, carbon.todayErrors)
        assertEquals(0.12, carbon.todayUsd, 1e-9)

        val usRoute = carbon.routes.first { it.keyId == "k1" && it.region == "us.rep" }
        assertTrue(usRoute.blocked)
        assertEquals(0, usRoute.remaining)
        assertEquals(999L, usRoute.activeCooldownUntil)
        assertEquals("密钥二", carbon.routes.first { it.keyId == "k2" }.keyLabel)

        // Non 4-series models use a single global route per key with the base local rate.
        val pro = balances.getValue("gemini-3.1-pro-preview")
        assertEquals(2, pro.routes.size)
        // 2 active keys × 2 rpm each (local rate for 3.1-pro-preview).
        assertEquals(4, pro.remaining)
        assertEquals(4, pro.capacity)
        assertTrue(pro.routes.all { it.region == "global" && !it.blocked })
    }

    @Test
    fun vertexBalanceWholeKeyCooldownBlocksEveryRoute() {
        val keys = listOf(VertexKey(id = "k1", key = "AQ.key1", label = "密钥一"))
        val statuses = listOf(
            VertexKeyStatus(
                id = "k1", label = "密钥一", masked = "AQ.…1", cooling = true, cooldownUntil = 5_000L, uses = 1, errors = 1, lastError = "401",
                routes = listOf(
                    VertexRouteStatus(model = "gemini-3.1-flash-lite", region = "global", cooling = false, cooldownUntil = 0L, usedInWindow = 0, limit = 10, cap = 10),
                ),
            ),
        )
        val flash = ChannelBalances.vertexModels(keys, statuses, emptyList()).first { it.model == "gemini-3.1-flash-lite" }
        assertTrue(flash.routes.single().blocked)
        assertEquals(0, flash.remaining)
        assertEquals(5_000L, flash.routes.single().activeCooldownUntil)
    }
}
