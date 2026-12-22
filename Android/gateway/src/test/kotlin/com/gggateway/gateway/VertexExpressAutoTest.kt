package com.gggateway.gateway

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VertexExpressAutoTest {

    private fun projectJson(apiKey: String, projectId: String, region: String, tier: String = "TIER_FREE"): JsonObject =
        buildJsonObject {
            put("defaultApiKey", apiKey)
            put("projectId", projectId)
            put("projectNumber", "123456789")
            put("tier", tier)
            put("region", region)
            put("createTime", "2026-12-20T12:00:00Z")
        }

    private class FakeApi {
        val calls = CopyOnWriteArrayList<String>()
        val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
        val signUpRequests = CopyOnWriteArrayList<String>()
        val userInfoAuth = CopyOnWriteArrayList<String>()
        @Volatile var userInfoStatus = 200
        @Volatile var userInfoBody = """{"email":"demo@gmail.com"}"""
        @Volatile var tokenStatus = 200
        @Volatile var tokenBody = """{"access_token":"tok-1","scope":"https://www.googleapis.com/auth/cloud-platform"}"""
        @Volatile var existingByRegion: Map<String, JsonObject> = emptyMap()
        @Volatile var eligibilityByRegion: Map<String, String> = emptyMap()
        @Volatile var signUpProject: JsonObject? = null
        @Volatile var eligibilityFailuresRemaining = 0
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val base: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange ->
                try {
                    handle(exchange)
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.path
            val method = exchange.requestMethod
            val rawBody = exchange.requestBody.readBytes().decodeToString()
            if (path == "/token") {
                val params = rawBody.split('&').filter { it.isNotBlank() }.associate { pair ->
                    val idx = pair.indexOf('=')
                    URLDecoder.decode(pair.take(idx), "UTF-8") to URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }
                tokenRequests += params
                respond(exchange, tokenStatus, tokenBody)
                return
            }
            if (path == "/userinfo") {
                userInfoAuth += exchange.requestHeaders.getFirst("Authorization").orEmpty()
                respond(exchange, userInfoStatus, userInfoBody)
                return
            }
            val prefix = "/v1beta1/"
            if (!path.startsWith(prefix)) {
                respond(exchange, 404, """{"error":{"message":"not found"}}""")
                return
            }
            val rest = path.removePrefix(prefix)
            val slash = rest.indexOf('/')
            val host = rest.take(slash)
            val endpoint = rest.substring(slash + 1)
            calls += "$host|$method|$endpoint"
            val auth = exchange.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer tok-1") {
                respond(exchange, 401, """{"error":{"message":"unauthenticated"}}""")
                return
            }
            // The fake never serves the global host: every endpoint falls back to the regional host.
            if (host == "global") {
                respond(exchange, 404, """{"error":{"message":"not found"}}""")
                return
            }
            when (endpoint) {
                "vertexExpress:retrieveExpressProject" -> {
                    val project = existingByRegion[host]
                    if (project == null) respond(exchange, 404, """{"error":{"message":"not found"}}""")
                    else respond(exchange, 200, buildJsonObject { put("expressProject", project) }.toString())
                }
                "vertexExpress/Eligibility:check" -> {
                    if (eligibilityFailuresRemaining > 0) {
                        eligibilityFailuresRemaining--
                        respond(exchange, 503, """{"error":{"message":"temporarily unavailable"}}""")
                        return
                    }
                    val eligibility = eligibilityByRegion[host] ?: "ELIGIBILITY_STATUS_UNSPECIFIED"
                    respond(exchange, 200, buildJsonObject { put("eligibility", eligibility) }.toString())
                }
                "vertexExpress:signUp" -> {
                    signUpRequests += rawBody
                    val project = signUpProject
                    if (project == null) respond(exchange, 500, """{"error":{"message":"signUp not configured"}}""")
                    else respond(exchange, 200, project.toString())
                }
                else -> respond(exchange, 404, """{"error":{"message":"not found"}}""")
            }
        }

        private fun respond(exchange: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun client(api: FakeApi) = VertexExpressAutoClient(
        tokenEndpoint = api.base + "/token",
        globalBase = api.base + "/v1beta1/global",
        regionalBase = { region -> api.base + "/v1beta1/$region" },
        userInfoEndpoint = api.base + "/userinfo",
        retries = 1,
    )

    @Test
    fun pkceAndAuthUrlCarryPkceStateAndPromptModes() {
        val first = VertexExpressAuto.pkce()
        val second = VertexExpressAuto.pkce()
        assertNotEquals(first.verifier, second.verifier)
        assertTrue(first.verifier.length in 43..128)
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(first.verifier.toByteArray(Charsets.US_ASCII)))
        assertEquals(expected, first.challenge)

        val state = VertexExpressAuto.state()
        val redirect = "http://127.0.0.1:45678/"
        val silent = VertexExpressAuto.authUrl(redirect, state, first.challenge, VertexExpressAuto.AuthPrompt.DEFAULT)
        assertTrue(silent.startsWith(VertexExpressAuto.AUTH_ENDPOINT))
        assertTrue(silent.contains("client_id=${VertexExpressAuto.CLIENT_ID}"))
        assertTrue(silent.contains("code_challenge_method=S256"))
        assertTrue(silent.contains("code_challenge=${first.challenge}"))
        assertTrue(silent.contains("access_type=online"))
        assertTrue(silent.contains("state=$state"))
        assertTrue(silent.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A45678%2F"))
        assertFalse(silent.contains("prompt="))
        val scopeParam = silent.substringAfter("?").split('&').first { it.startsWith("scope=") }.removePrefix("scope=")
        val scopes = java.net.URLDecoder.decode(scopeParam, "UTF-8").split(' ').filter { it.isNotBlank() }
        assertEquals(setOf(VertexExpressAuto.SCOPE, VertexExpressAuto.EMAIL_SCOPE), scopes.toSet())

        val consent = VertexExpressAuto.authUrl(redirect, state, first.challenge, VertexExpressAuto.AuthPrompt.CONSENT)
        assertTrue(consent.contains("prompt=consent"))
        val select = VertexExpressAuto.authUrl(redirect, state, first.challenge, VertexExpressAuto.AuthPrompt.SELECT_ACCOUNT)
        assertTrue(select.contains("select_account"))
        assertTrue(select.contains("consent"))
    }

    @Test
    fun existingProjectIsReusedWithoutEligibilityOrSignUp() = runBlocking {
        val api = FakeApi()
        api.existingByRegion = mapOf("us-central1" to projectJson("AQ.existing", "proj-existing", "us-central1"))
        val stages = mutableListOf<String>()
        val result = client(api).acquire("tok-1") { stages += it }

        assertTrue(result.reused)
        assertEquals("us-central1", result.region)
        assertEquals("AQ.existing", result.project.apiKey)
        assertEquals("proj-existing", result.project.projectId)
        assertEquals("123456789", result.project.projectNumber)
        assertEquals("TIER_FREE", result.project.tier)
        assertTrue(stages.isNotEmpty())
        assertTrue(api.calls.any { it == "us-central1|GET|vertexExpress:retrieveExpressProject" })
        assertTrue(api.calls.none { it.contains("Eligibility") || it.contains("signUp") })
        assertTrue(api.signUpRequests.isEmpty())
    }

    @Test
    fun ineligibleRegionFallsThroughAndSignsUpNextEligibleRegion() = runBlocking {
        val api = FakeApi()
        api.eligibilityByRegion = mapOf("us-central1" to "INELIGIBLE", "europe-west1" to "ELIGIBLE")
        api.signUpProject = projectJson("AQ.new", "proj-new", "europe-west1")
        val result = client(api).acquire("tok-1")

        assertFalse(result.reused)
        assertEquals("europe-west1", result.region)
        assertEquals("AQ.new", result.project.apiKey)
        val interesting = api.calls.filter { call ->
            !call.startsWith("global|") && (call.contains("Eligibility") || call.contains("signUp"))
        }
        assertEquals(
            listOf(
                "us-central1|GET|vertexExpress/Eligibility:check",
                "europe-west1|GET|vertexExpress/Eligibility:check",
                "europe-west1|POST|vertexExpress:signUp",
            ),
            interesting,
        )
        assertTrue(api.calls.none { it.startsWith("asia-southeast1|") && (it.contains("Eligibility") || it.contains("signUp")) })
        assertEquals(1, api.signUpRequests.size)
        val body = api.signUpRequests.single()
        assertTrue(body.contains("\"region\":\"europe-west1\""))
        assertTrue(body.contains("\"tosAccepted\":true"))
        assertTrue(body.contains("\"getDefaultApiKey\":true"))
    }

    @Test
    fun allRegionsIneligibleReportsEachRegionWithoutSignUp() = runBlocking {
        val api = FakeApi()
        api.eligibilityByRegion = mapOf(
            "us-central1" to "INELIGIBLE",
            "europe-west1" to "ELIGIBILITY_CHECK_FAILED",
            "asia-southeast1" to "INELIGIBLE",
        )
        val error = assertFailsWith<VertexExpressAutoException> { client(api).acquire("tok-1") }
        val message = error.message.orEmpty()
        assertTrue(message.contains("us-central1：INELIGIBLE"), message)
        assertTrue(message.contains("europe-west1：ELIGIBILITY_CHECK_FAILED"), message)
        assertTrue(message.contains("asia-southeast1：INELIGIBLE"), message)
        assertTrue(api.signUpRequests.isEmpty())
    }

    /**
     * Mirrors the recorded results of the desktop script for the ineligible accounts
     * (`vertex-express-key_result.account2..4.txt` / `asia-southeast1.txt` / `europe-west1.txt`):
     * Google answered `{"eligibility":"INELIGIBLE"}` with an empty detail in every supported region.
     * The App flow must surface each region's status, never call signUp and never invent a key.
     */
    @Test
    fun recordedIneligibleAccountsFailEveryRegionWithoutSignUp() = runBlocking {
        val api = FakeApi()
        api.eligibilityByRegion = mapOf(
            "us-central1" to "INELIGIBLE",
            "europe-west1" to "INELIGIBLE",
            "asia-southeast1" to "INELIGIBLE",
        )
        val error = assertFailsWith<VertexExpressAutoException> { client(api).acquire("tok-1") }
        val message = error.message.orEmpty()
        assertTrue(message.contains("us-central1：INELIGIBLE"), message)
        assertTrue(message.contains("europe-west1：INELIGIBLE"), message)
        assertTrue(message.contains("asia-southeast1：INELIGIBLE"), message)
        assertEquals(
            listOf(
                ExpressRegionCheck("us-central1", "INELIGIBLE"),
                ExpressRegionCheck("europe-west1", "INELIGIBLE"),
                ExpressRegionCheck("asia-southeast1", "INELIGIBLE"),
            ),
            error.regions,
        )
        assertEquals(3, api.calls.count { it.endsWith("|GET|vertexExpress/Eligibility:check") && !it.startsWith("global|") })
        assertTrue(api.calls.none { it.endsWith("|POST|vertexExpress:signUp") })
        assertTrue(api.signUpRequests.isEmpty())
    }

    /** The script's `account5` result had `ELIGIBILITY=IN_SCOPE`; that status must be accepted as eligible. */
    @Test
    fun inScopeEligibilityIsAcceptedAndSignsUp() = runBlocking {
        val api = FakeApi()
        api.eligibilityByRegion = mapOf(
            "us-central1" to "INELIGIBLE",
            "europe-west1" to "INELIGIBLE",
            "asia-southeast1" to "IN_SCOPE",
        )
        api.signUpProject = projectJson("AQ.inscope", "first-zone-demo", "asia-southeast1")
        val result = client(api).acquire("tok-1")

        assertFalse(result.reused)
        assertEquals("asia-southeast1", result.region)
        assertEquals("AQ.inscope", result.project.apiKey)
        assertEquals("TIER_FREE", result.project.tier)
        assertEquals(1, api.signUpRequests.size)
        assertTrue(api.signUpRequests.single().contains("\"region\":\"asia-southeast1\""))
    }

    /**
     * Mirrors `account5` (existing project only in asia-southeast1): the flow checks every supported region
     * for an existing project, so it must find and reuse the non-default region without any signUp.
     */
    @Test
    fun existingProjectInNonDefaultRegionIsReused() = runBlocking {
        val api = FakeApi()
        api.existingByRegion = mapOf(
            "asia-southeast1" to projectJson("AQ.existing-asia", "first-zone-zgvnv", "asia-southeast1"),
        )
        val result = client(api).acquire("tok-1")

        assertTrue(result.reused)
        assertEquals("asia-southeast1", result.region)
        assertEquals("AQ.existing-asia", result.project.apiKey)
        assertEquals("first-zone-zgvnv", result.project.projectId)
        assertEquals(3, api.calls.count { it.endsWith("|GET|vertexExpress:retrieveExpressProject") && !it.startsWith("global|") })
        assertTrue(api.calls.none { it.contains("Eligibility") || it.contains("signUp") })
        assertTrue(api.signUpRequests.isEmpty())
    }

    @Test
    fun existingProjectWithoutKeySurfacesClearError() = runBlocking {
        val api = FakeApi()
        api.existingByRegion = mapOf("us-central1" to buildJsonObject { put("projectId", "proj-no-key") })
        val error = assertFailsWith<VertexExpressAutoException> { client(api).acquire("tok-1") }
        assertEquals("服务没有返回 API Key 或项目 ID，请稍后重试。", error.message)
        assertTrue(api.signUpRequests.isEmpty())
    }

    @Test
    fun transientServerErrorIsRetriedOnce() = runBlocking {
        val api = FakeApi()
        api.eligibilityByRegion = mapOf("us-central1" to "ELIGIBLE")
        api.signUpProject = projectJson("AQ.retry", "proj-retry", "us-central1")
        api.eligibilityFailuresRemaining = 1
        val result = client(api).acquire("tok-1")
        assertEquals("AQ.retry", result.project.apiKey)
        assertEquals(2, api.calls.count { it == "us-central1|GET|vertexExpress/Eligibility:check" })
        assertEquals(1, api.signUpRequests.size)
    }

    @Test
    fun exchangeCodePostsPkceFormAndRejectsWrongScope() = runBlocking {
        val api = FakeApi()
        assertEquals("tok-1", client(api).exchangeCode("code-1", "verifier-1", "http://127.0.0.1:9/"))
        val params = api.tokenRequests.single()
        assertEquals(VertexExpressAuto.CLIENT_ID, params["client_id"])
        assertEquals(VertexExpressAuto.CLIENT_SECRET, params["client_secret"])
        assertEquals("code-1", params["code"])
        assertEquals("verifier-1", params["code_verifier"])
        assertEquals("authorization_code", params["grant_type"])
        assertEquals("http://127.0.0.1:9/", params["redirect_uri"])

        api.tokenBody = """{"access_token":"tok-1","scope":"https://www.googleapis.com/auth/userinfo.email"}"""
        val scopeError = assertFailsWith<VertexExpressAutoException> {
            client(api).exchangeCode("code-2", "verifier-2", "http://127.0.0.1:9/")
        }
        assertEquals("Google 返回的授权范围不正确，已停止。", scopeError.message)

        api.tokenStatus = 400
        api.tokenBody = """{"error":"invalid_grant","error_description":"Bad Request"}"""
        val expired = assertFailsWith<VertexExpressAutoException> {
            client(api).exchangeCode("code-3", "verifier-3", "http://127.0.0.1:9/")
        }
        assertEquals("invalid_grant", expired.message)
        assertEquals(400, expired.status)
    }

    @Test
    fun fetchEmailReadsAccountEmailAndDegradesGracefully() = runBlocking {
        val api = FakeApi()
        assertEquals("demo@gmail.com", client(api).fetchEmail("tok-1"))
        assertEquals("Bearer tok-1", api.userInfoAuth.single())

        // userinfo missing email -> blank, never throws
        api.userInfoBody = """{"sub":"123"}"""
        assertEquals("", client(api).fetchEmail("tok-1"))

        // 401 / error body -> blank, acquire flow is not blocked
        api.userInfoStatus = 401
        api.userInfoBody = """{"error":{"message":"invalid_token"}}"""
        assertEquals("", client(api).fetchEmail("tok-1"))
    }

    @Test
    fun legacyVertexKeyJsonDecodesWithAutoMetadataDefaults() {
        val decoded = gatewayJson.decodeFromString(
            VertexKey.serializer(),
            """{"id":"k1","key":"AQ.old","label":"密钥一","addedAt":123}""",
        )
        assertEquals("AQ.old", decoded.key)
        assertEquals("密钥一", decoded.label)
        assertEquals(123L, decoded.addedAt)
        assertEquals("", decoded.projectId)
        assertEquals("", decoded.projectNumber)
        assertEquals("", decoded.region)
        assertEquals("", decoded.tier)
        assertEquals("", decoded.source)
        assertEquals("", decoded.accountEmail)
    }
}
