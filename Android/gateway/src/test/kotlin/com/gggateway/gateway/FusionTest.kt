package com.gggateway.gateway

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FusionTest {

    @Test fun buildMergesOnlyModelsSharedByTwoOrMoreChannels() {
        val pgModels = listOf(
            CatalogModel(name = "gemini-3-flash-preview", displayName = "Gemini 3 Flash Preview"),
            CatalogModel(name = "pg-only-model"),
        )
        val extras = listOf(
            VertexModels.model("gemini-3-flash-preview"),
            GeminiApiModels.model("gemini-3-flash-preview"),
            GeminiApiModels.model("ai-only-model"),
        )
        val entries = FusionModels.build(pgModels, extras)
        assertEquals(1, entries.size)
        val fused = entries.single()
        assertEquals("fusion-gemini-3-flash-preview", fused.model.id)
        assertEquals("gemini-3-flash-preview", fused.model.name)
        assertEquals(FusionModels.PREFIX, fused.model.prefix)
        assertEquals(listOf(FusionChannel.PLAYGROUND, FusionChannel.VERTEX, FusionChannel.GEMINI_API), fused.channels)
        assertNull(fused.model.minimumTier)
        assertTrue(fused.model.description.orEmpty().contains("随机"))
        assertContains(fused.model.description.orEmpty(), "Playground")
    }

    @Test fun buildKeepsThinkingUnionAndPicksOnlyEligibleChannels() {
        val pg = CatalogModel(name = "gemini-4-neon", thinkingLevels = listOf("LOW", "MEDIUM"))
        val vertex = CatalogModel(name = "gemini-4-neon", prefix = VertexModels.PREFIX, thinkingLevels = listOf("LOW", "HIGH"))
        val entry = FusionModels.build(listOf(pg), listOf(vertex)).single()
        assertEquals(listOf("LOW", "MEDIUM", "HIGH"), entry.model.effectiveThinkingLevels)
        assertEquals(listOf(FusionChannel.PLAYGROUND, FusionChannel.VERTEX), entry.eligible(null))
        assertEquals(listOf(FusionChannel.PLAYGROUND, FusionChannel.VERTEX), entry.eligible("LOW"))
        assertEquals(listOf(FusionChannel.PLAYGROUND), entry.eligible("MEDIUM"))
        assertEquals(listOf(FusionChannel.VERTEX), entry.eligible("HIGH"))
        assertEquals(FusionChannel.VERTEX, entry.pick("HIGH") { 0 })
        assertNull(entry.pick("XHIGH") { 0 })
        assertEquals(FusionChannel.PLAYGROUND, entry.pick(null) { 0 })
        assertEquals(FusionChannel.VERTEX, entry.pick(null) { 1 })
    }

    @Test fun catalogMergeExposesFusionModelsOnlyWhenEnabled() {
        val account = Account(
            label = "fusion-account",
            signedIn = true,
            models = listOf(
                CatalogModel(name = "gemini-3-flash-preview", displayName = "Gemini 3 Flash Preview"),
                CatalogModel(name = "gemini-3.8-flash", displayName = "Gemini 3.8 Flash"),
            ),
        )
        val extra = listOf(
            VertexModels.model("gemini-3-flash-preview"),
            VertexModels.model("gemini-3.8-flash"),
            GeminiApiModels.model("gemini-3.8-flash"),
        )

        val off = Catalog.merge(listOf(account), extra, fusion = false)
        assertTrue(off.fusionEntries.isEmpty())
        assertTrue(off.allModels.none { it.prefix == FusionModels.PREFIX })

        val on = Catalog.merge(listOf(account), extra, fusion = true)
        assertEquals(
            listOf("fusion-gemini-3-flash-preview", "fusion-gemini-3.8-flash"),
            on.fusionEntries.map { it.model.id },
        )
        val ids = on.allModels.map { it.id }
        assertContains(ids, "fusion-gemini-3-flash-preview")
        assertContains(ids, "fusion-gemini-3.8-flash")
        // Original channel ids remain listed so clients can still pin a channel.
        assertContains(ids, "pg-gemini-3-flash-preview")
        assertContains(ids, "ver-gemini-3-flash-preview")
        // Fusion entries are appended after the regular models.
        assertTrue(ids.last().startsWith(FusionModels.PREFIX), "last id was ${ids.last()}")

        val resolved = assertNotNull(on.resolve("fusion-gemini-3-flash-preview-high"))
        assertEquals("HIGH", resolved.thinking)
        assertEquals(FusionModels.PREFIX, resolved.model.prefix)
        assertEquals("fusion-gemini-3-flash-preview-high", resolved.requestId)
        assertNull(on.resolve("fusion-unknown-model"))
        assertNull(on.resolve("fusion-gemini-3-flash-preview-xhigh"), "unsupported thinking level must be rejected")

        val openAi = parseJson(on.list(ApiProtocol.OPENAI, emptyMap()).toString())
        val fusionJson = openAi["data"].items.first { it["id"].text == "fusion-gemini-3-flash-preview" }
        assertEquals("fusion", fusionJson["owned_by"].text)
        assertContains(fusionJson["id"].text.orEmpty(), "fusion-")
    }

    @Test fun catalogMergeDoesNotFusePlaygroundPreviewWithoutSignedInAccount() {
        val off = Catalog.merge(emptyList(), VertexModels.list(), fusion = true)
        assertTrue(off.usesDefaults)
        assertTrue(off.fusionEntries.isEmpty(), "built-in preview models must not be routed without a signed-in account")
    }
}
