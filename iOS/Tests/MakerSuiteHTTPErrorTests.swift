import Foundation
import XCTest
@testable import GGGateway

final class MakerSuiteHTTPErrorTests: XCTestCase {
    func testUsageLimitMessageUsesStructuredQuotaWhenPresent() {
        let message = "You've reached your usage limit for this model (resets in 10 hours, 48 minutes)."
        let generic = MakerSuiteHTTPError(statusCode: 429, rawBody: rpcError(8, message))
        XCTAssertEqual(generic.kind, .temporaryRateLimit)
        XCTAssertNil(generic.modelCooldown(for: "gemini-test"))

        for (metric, name, limit) in [
            (MakerSuiteHTTPError.DailyQuota.Metric.requests, "GenerateRequestsPerProjectPerUserPerModelPerDay", 150),
            (.tokens, "GenerateContentTokensPerProjectPerUserPerModelPerDay", 5_000_000)
        ] {
            var payload = Array(repeating: JSONValue.null, count: 33)
            let violation: JSONValue = .array([
                .null, .string("Per user per day limit exceeded."), .null, .null, .string(name),
                .array([.array([.string("model"), .string("gemini-test")])]), .string(String(limit))
            ])
            payload[28] = .array([.array([violation])])
            payload[32] = .array([.string("1795075200")])
            let type = "type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"
            let body = rpcError(8, message, details: [.array([.string(type), .array(payload)])])
            let daily = MakerSuiteHTTPError(statusCode: 429, rawBody: body)

            XCTAssertEqual(daily.kind, .dailyQuota)
            XCTAssertEqual(daily.dailyQuotas.first?.metric, metric)
            XCTAssertEqual(daily.dailyQuotas.first?.model, "gemini-test")
            XCTAssertEqual(daily.dailyQuotas.first?.limit, limit)
            XCTAssertEqual(daily.dailyQuotas.first?.resetsAt, Date(timeIntervalSince1970: 1_795_075_200))
            let beforeReset = Date(timeIntervalSince1970: 1_795_075_140)
            XCTAssertEqual(daily.modelCooldown(for: "gemini-test", now: beforeReset)?.until,
                           daily.dailyQuotas.first?.resetsAt)
        }
    }

    func testDailyQuotaWithoutExplicitLimitAndBothJSPBOffsets() {
        for violationIndex in [28, 29] {
            var payload = Array(repeating: JSONValue.null, count: violationIndex + 5)
            let violation: JSONValue = .array([
                .null,
                .string("Generate content tokens per user per day limit exceeded."),
                .null,
                .string("generativelanguage.googleapis.com/generate_content_tokens_per_model_per_user"),
                .string("GenerateContentTokensPerProjectPerUserPerModelPerDay"),
                .array([
                    .array([.string("model"), .string("gemini-3.1-flash-lite")]),
                    .array([.string("location"), .string("global")])
                ])
            ])
            payload[violationIndex] = .array([.array([violation])])
            payload[violationIndex + 4] = .array([.string("1796198400")])
            let type = "type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"
            let body = rpcError(8, "You exceeded your current quota.", details: [.array([.string(type), .array(payload)])])
            let daily = MakerSuiteHTTPError(statusCode: 429, rawBody: body)

            XCTAssertEqual(daily.kind, .dailyQuota)
            XCTAssertEqual(daily.dailyQuotas.first?.metric, .tokens)
            XCTAssertEqual(daily.dailyQuotas.first?.model, "gemini-3.1-flash-lite")
            XCTAssertNil(daily.dailyQuotas.first?.limit)
            XCTAssertEqual(daily.dailyQuotas.first?.resetsAt, Date(timeIntervalSince1970: 1_796_198_400))
            let beforeReset = Date(timeIntervalSince1970: 1_796_155_000)
            let cd = daily.modelCooldown(for: "gemini-3.1-flash-lite", now: beforeReset)
            XCTAssertEqual(cd?.until, Date(timeIntervalSince1970: 1_796_198_400))
            XCTAssertTrue(cd?.reason.lowercased().contains("token") == true)
        }
    }

    func testRelativeAndMinuteLimitsCanRetryWithoutCoolingTheModel() {
        for message in ["Your usage limit resets in 10 hours.", "Requests per minute limit exceeded."] {
            let failure = MakerSuiteHTTPError(statusCode: 429, rawBody: rpcError(8, message))
            XCTAssertEqual(MakerSuiteRetryAction(failure: failure, hasOutput: false, authRefreshUsed: false, retriesRemaining: 2),
                           .retrySameAccount)
            XCTAssertEqual(MakerSuiteRetryAction(failure: failure, hasOutput: false, authRefreshUsed: false, retriesRemaining: 0),
                           .tryNextAccount)
            XCTAssertNil(failure.modelCooldown(for: "gemini-test"))
        }

        var payload = Array(repeating: JSONValue.null, count: 33)
        let perMinuteViolation: JSONValue = .array([
            .null,
            .string("Requests per minute limit exceeded."),
            .null,
            .string("generativelanguage.googleapis.com/generate_requests_per_model_per_user"),
            .string("GenerateRequestsPerProjectPerUserPerModelPerMinute"),
            .array([.array([.string("model"), .string("gemini-3.1-flash-lite")])]),
            .string("15")
        ])
        payload[28] = .array([.array([perMinuteViolation])])
        let type = "type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"
        let structuredMinute = MakerSuiteHTTPError(
            statusCode: 429,
            rawBody: rpcError(8, "Requests per minute limit exceeded.", details: [.array([.string(type), .array(payload)])])
        )
        XCTAssertEqual(structuredMinute.kind, .temporaryRateLimit)
        XCTAssertTrue(structuredMinute.dailyQuotas.isEmpty)
        XCTAssertEqual(
            MakerSuiteRetryAction(failure: structuredMinute, hasOutput: false, authRefreshUsed: false, retriesRemaining: 2),
            .retrySameAccount
        )
        XCTAssertNil(structuredMinute.modelCooldown(for: "gemini-3.1-flash-lite"))

        // Cross-model attribution and combined requests + tokens daily violations
        var dualPayload = Array(repeating: JSONValue.null, count: 33)
        let reqViolation: JSONValue = .array([
            .null, .string("Per day limit exceeded."), .null, .null,
            .string("GenerateRequestsPerProjectPerUserPerModelPerDay"),
            .array([.array([.string("model"), .string("gemini-4-carbon")])])
        ])
        let tokViolation: JSONValue = .array([
            .null, .string("Per day limit exceeded."), .null, .null,
            .string("GenerateContentTokensPerProjectPerUserPerModelPerDay"),
            .array([.array([.string("model"), .string("gemini-4-carbon")])])
        ])
        dualPayload[28] = .array([.array([reqViolation, tokViolation])])
        dualPayload[32] = .array([.string("1796198400")])
        let dualError = MakerSuiteHTTPError(
            statusCode: 429,
            rawBody: rpcError(8, "You exceeded your current quota.", details: [.array([.string(type), .array(dualPayload)])])
        )
        XCTAssertTrue(dualError.matchingDailyQuotas(for: "gemini-4-neon").isEmpty)
        XCTAssertEqual(dualError.matchingDailyQuotas(for: "gemini-4-carbon").count, 2)
        let dualCD = dualError.modelCooldown(for: "gemini-4-carbon", now: Date(timeIntervalSince1970: 1_796_155_000))
        XCTAssertTrue(dualCD?.reason.contains("日请求") == true)
        XCTAssertTrue(dualCD?.reason.contains("日 token") == true)

        // Missing model uses short 60s generic cooldown instead of 6h lock; missing reset time uses 60s cooldown WITH confirmed daily reason
        let nowRef = Date(timeIntervalSince1970: 1_796_155_000)
        var noModelPayload = Array(repeating: JSONValue.null, count: 33)
        noModelPayload[28] = .array([.array([.array([
            .null, .string("Per day limit exceeded."), .null, .null,
            .string("GenerateRequestsPerProjectPerUserPerModelPerDay"), .array([])
        ])])])
        noModelPayload[32] = .array([.string("1796176600")])
        let noModelError = MakerSuiteHTTPError(
            statusCode: 429,
            rawBody: rpcError(8, "You exceeded your current quota.", details: [.array([.string(type), .array(noModelPayload)])])
        )
        let shortGenericCD = noModelError.modelCooldown(for: "gemini-4-neon", now: nowRef)
        XCTAssertEqual(shortGenericCD?.until, nowRef.addingTimeInterval(60))
        XCTAssertFalse(shortGenericCD?.reason.contains("日请求") == true)

        var noResetPayload = Array(repeating: JSONValue.null, count: 33)
        noResetPayload[28] = .array([.array([.array([
            .null, .string("Per day limit exceeded."), .null, .null,
            .string("GenerateRequestsPerProjectPerUserPerModelPerDay"),
            .array([.array([.string("model"), .string("gemini-4-neon")])])
        ])])])
        let noResetError = MakerSuiteHTTPError(
            statusCode: 429,
            rawBody: rpcError(8, "You exceeded your current quota.", details: [.array([.string(type), .array(noResetPayload)])])
        )
        let shortConfirmedCD = noResetError.modelCooldown(for: "gemini-4-neon", now: nowRef)
        XCTAssertEqual(shortConfirmedCD?.until, nowRef.addingTimeInterval(60))
        XCTAssertTrue(shortConfirmedCD?.reason.contains("日请求") == true)
    }

    func test401RefreshesOnceBeforeRequiringLogin() {
        let failure = MakerSuiteHTTPError(statusCode: 401, rawBody: rpcError(16, "Invalid authentication credentials."))
        XCTAssertEqual(MakerSuiteRetryAction(failure: failure, hasOutput: false, authRefreshUsed: false, retriesRemaining: 0),
                       .refreshSession)
        XCTAssertEqual(MakerSuiteRetryAction(failure: failure, hasOutput: false, authRefreshUsed: true, retriesRemaining: 0),
                       .requireLogin)
        XCTAssertNil(failure.modelCooldown(for: "gemini-test"))
    }

    func testOAuthUnauthorizedClientRejectsAs400WithoutRequiringLogin() {
        let raw = ")]}'\n[,[16,\"OAuth error: unauthorized_client.\",[[\"type.googleapis.com/google.internal.alkali.applications.makersuite.v1.AiStudioErrorDetails\",[null,[]]]]]]"
        let failure = MakerSuiteHTTPError(statusCode: 401, rawBody: raw)
        XCTAssertEqual(failure.kind, .invalidArgument)
        XCTAssertEqual(
            MakerSuiteRetryAction(failure: failure, hasOutput: false, authRefreshUsed: false, retriesRemaining: 2),
            .rejectRequest
        )
        XCTAssertEqual(MakerSuiteClient.UpstreamError.httpError(failure).statusCode, 400)
        XCTAssertNil(failure.modelCooldown(for: "gemini-4-hydrogen"))
    }

    func testLoginRequirementSurvivesSavingTheAccountWithoutDroppingItsCookies() throws {
        var session = StoredSession()
        session.cookies = [AuthCookieRecord(name: "SAPISID", value: "test-cookie")]
        var account = AccountProfile(id: UUID(), label: "Example", session: session)
        XCTAssertTrue(account.isAccountAvailable())
        account.loginRequired = true

        let restored = try JSONDecoder().decode(AccountProfile.self, from: JSONEncoder().encode(account))
        XCTAssertTrue(restored.session.hasSAPISID)
        XCTAssertFalse(restored.hasUsableLogin)
        XCTAssertFalse(restored.isAccountAvailable())
    }

    func testVerificationReturnsOriginalMessageAndHTTPStatus() {
        let message = "Your account must be verified before it can continue using the Gemini API.\nPlease verify it."
        let failure = MakerSuiteHTTPError(statusCode: 403, rawBody: rpcError(7, message))
        let reported = MakerSuiteClient.UpstreamError.httpError(failure)

        XCTAssertEqual(failure.kind, .verificationRequired)
        XCTAssertEqual(reported.errorDescription, message)
        XCTAssertEqual(reported.statusCode, 403)
        XCTAssertEqual(MakerSuiteClient.UpstreamError.accountsRequireVerification(message: message).errorDescription, message)
    }

    func testRegionErrorsAreDistinctFromGenericPermissionErrors() {
        let forbidden = MakerSuiteHTTPError(statusCode: 403, rawBody: rpcError(7, "Region not supported."))
        let topLevel = MakerSuiteHTTPError(statusCode: 403, rawBody: #"[7,"Region not supported."]"#)
        let xssiTopLevel = MakerSuiteHTTPError(statusCode: 400, rawBody: ")]}'\n[9,\"User location is not supported for the API use.\"]")
        let badRequest = MakerSuiteHTTPError(statusCode: 400, rawBody: rpcError(9, "User location is not supported for the API use."))
        let generic = MakerSuiteHTTPError(statusCode: 403, rawBody: rpcError(7, "The caller does not have permission"))

        XCTAssertEqual(forbidden.kind, .unsupportedRegion)
        XCTAssertEqual(topLevel.kind, .unsupportedRegion)
        XCTAssertEqual(topLevel.message, "Region not supported.")
        XCTAssertEqual(xssiTopLevel.kind, .unsupportedRegion)
        XCTAssertEqual(badRequest.kind, .unsupportedRegion)
        XCTAssertEqual(generic.kind, .authentication)
    }

    func testTransportErrorsClassifyTimeoutDNSAbortAndMidStreamLoss() {
        let timeout = MakerSuiteClient.UpstreamError.classifyTransportError(URLError(.timedOut))
        XCTAssertEqual(timeout?.statusCode, 504)
        XCTAssertTrue(timeout?.errorDescription?.contains("超时") == true)

        let dns = MakerSuiteClient.UpstreamError.classifyTransportError(URLError(.cannotFindHost))
        XCTAssertEqual(dns?.statusCode, 502)
        XCTAssertTrue(dns?.errorDescription?.contains("无法解析上游域名") == true)

        let midLoss = MakerSuiteClient.UpstreamError.classifyTransportError(URLError(.networkConnectionLost), hadOutput: true)
        XCTAssertEqual(midLoss?.statusCode, 502)
        XCTAssertTrue(midLoss?.errorDescription?.contains("生成中途断开连接") == true)

        let posixAbort = MakerSuiteClient.UpstreamError.classifyTransportError(
            NSError(domain: NSPOSIXErrorDomain, code: Int(ECONNABORTED), userInfo: [NSLocalizedDescriptionKey: "Software caused connection abort"])
        )
        XCTAssertEqual(posixAbort?.statusCode, 502)
        XCTAssertTrue(posixAbort?.errorDescription?.contains("本机网络中断") == true)
    }

    func testHighDemandAndStructuredRateLimitCanRetry() {
        let demand = MakerSuiteHTTPError(
            statusCode: 503, rawBody: rpcError(14, "This model is currently experiencing high demand.")
        )
        let routingGlitch404 = MakerSuiteHTTPError(
            statusCode: 404,
            rawBody: #"{"error":{"code":404,"message":"Ambiguous request for service '' and method '/GenerativeService.StreamGenerateContentPerUserQuota'.  Please use fully qualified (unique) service and method names to call this method.","status":"NOT_FOUND"}}"#
        )
        let real404 = MakerSuiteHTTPError(statusCode: 404, rawBody: rpcError(5, "models/gemini-2.5-flash is not found."))
        let unavailable = MakerSuiteHTTPError(statusCode: 503, rawBody: "Service unavailable")
        let info: JSONValue = .array([
            .string("type.googleapis.com/google.rpc.ErrorInfo"),
            .array([.string("RATE_LIMIT_EXCEEDED")])
        ])
        let limited = MakerSuiteHTTPError(statusCode: 429, rawBody: rpcError(8, "Resource exhausted", details: [info]))

        XCTAssertEqual(demand.kind, .highDemand)
        XCTAssertEqual(routingGlitch404.kind, .highDemand)
        XCTAssertNil(routingGlitch404.modelCooldown(for: "gemma-4-26b-a4b-it"))
        XCTAssertEqual(MakerSuiteRetryAction(failure: routingGlitch404, hasOutput: false, authRefreshUsed: false, retriesRemaining: 1), .retrySameAccount)
        XCTAssertEqual(MakerSuiteRetryAction(failure: real404, hasOutput: false, authRefreshUsed: false, retriesRemaining: 1), .rejectRequest)
        XCTAssertEqual(unavailable.kind, .other)
        XCTAssertEqual(limited.kind, .temporaryRateLimit)
    }

    func testRetryAfterIsAvailableForLocalAccountCooldowns() {
        let cooldown = MakerSuiteClient.UpstreamError.allCooldown(retryAfterSeconds: 120)
        XCTAssertEqual(cooldown.statusCode, 429)
        XCTAssertEqual(cooldown.retryAfterSeconds, 120)

        let upstreamRateLimit = MakerSuiteHTTPError(statusCode: 429, rawBody: "Rate limit exceeded")
        XCTAssertNil(MakerSuiteClient.UpstreamError.httpError(upstreamRateLimit).retryAfterSeconds)
        XCTAssertNil(MakerSuiteClient.UpstreamError.serviceNotRunning.retryAfterSeconds)
    }

    func testCooldownMessageUsesReadableDurationAndPreservesRetryAfter() {
        for (seconds, duration) in [
            (1, "1 秒"), (59, "59 秒"), (60, "1 分钟"), (90, "1 分钟 30 秒"),
            (3_599, "59 分钟 59 秒"), (3_600, "1 小时"), (3_601, "1 小时 1 分钟"),
            (7_199, "2 小时"), (38_880, "10 小时 48 分钟")
        ] {
            let error = MakerSuiteClient.UpstreamError.allCooldown(retryAfterSeconds: seconds)
            XCTAssertTrue(error.localizedDescription.contains("请在 \(duration)后重试"), "\(seconds) 秒")
            XCTAssertEqual(error.retryAfterSeconds, seconds)
        }
    }

    func testDecodesConfigWithoutRetrySettings() throws {
        let config = try JSONDecoder().decode(ProxyConfig.self, from: Data("{}".utf8))
        XCTAssertFalse(config.autoRetryEnabled)
        XCTAssertEqual(config.autoRetryCount, 1)
        XCTAssertEqual(config.autoRetryIntervalMilliseconds, 5_000)
    }

    func testRetryCountDoesNotEnableRetriesWithoutTheSwitch() throws {
        let decoder = JSONDecoder()
        let enabled = try decoder.decode(
            ProxyConfig.self, from: Data(#"{"autoRetryEnabled":true,"autoRetryCount":2,"autoRetryIntervalMilliseconds":8000}"#.utf8)
        )
        XCTAssertTrue(enabled.autoRetryEnabled)
        XCTAssertEqual(enabled.autoRetryCount, 2)
        XCTAssertEqual(enabled.autoRetryIntervalMilliseconds, 8_000)

        let disabled = try decoder.decode(
            ProxyConfig.self, from: Data(#"{"autoRetryCount":2,"autoRetryIntervalMilliseconds":3000}"#.utf8)
        )
        XCTAssertFalse(disabled.autoRetryEnabled)
        XCTAssertEqual(disabled.autoRetryCount, 2)
        XCTAssertEqual(disabled.autoRetryIntervalMilliseconds, 3_000)
    }

    func testDisabledRetrySettingsKeepTheirEditedValues() throws {
        var settings = ProxyConfig()
        settings.autoRetryCount = 3
        settings.autoRetryIntervalMilliseconds = 250
        let restored = try JSONDecoder().decode(ProxyConfig.self, from: JSONEncoder().encode(settings))

        XCTAssertFalse(restored.autoRetryEnabled)
        XCTAssertEqual(restored.autoRetryCount, 3)
        XCTAssertEqual(restored.autoRetryIntervalMilliseconds, 250)
    }

    private func rpcError(_ code: Int64, _ message: String, details: [JSONValue] = []) -> String {
        let body = JSONValue.array([.null, .array([.int(code), .string(message), .array(details)])]).encodedString()
        return ")]}'\n[," + String(body.dropFirst("[null,".count))
    }
}
