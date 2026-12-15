import Foundation

struct MakerSuiteHTTPError: Sendable {
    enum Kind: Equatable, Sendable {
        case authentication
        case verificationRequired
        case unsupportedRegion
        case highDemand
        case temporaryRateLimit
        case dailyQuota
        case invalidArgument
        case other
    }

    struct DailyQuota: Sendable {
        enum Metric: String, Sendable {
            case requests = "GenerateRequestsPerProjectPerUserPerModelPerDay"
            case tokens = "GenerateContentTokensPerProjectPerUserPerModelPerDay"
        }

        let metric: Metric
        let model: String?
        let limit: Int?
        let resetsAt: Date?

        var reason: String {
            if let limit {
                return metric == .requests ? "日请求额度已用尽（\(limit) 次）" : "日 token 额度已用尽（\(limit) token）"
            }
            return metric == .requests ? "日请求额度已用尽" : "日 token 额度已用尽"
        }
    }

    let statusCode: Int
    let rawBody: String
    let message: String
    let rpcStatus: String?
    let kind: Kind
    let dailyQuotas: [DailyQuota]

    init(statusCode: Int, rawBody: String) {
        self.statusCode = statusCode
        self.rawBody = rawBody
        let value = Self.parseBody(rawBody)
        let status = (value?[0]?.intValue != nil && value?[1]?.stringValue != nil ? value : nil)
            ?? value?.arrayValue?.first { $0[0]?.intValue != nil && $0[1]?.stringValue != nil }
        let error = value?["error"]
        rpcStatus = error?["status"]?.stringValue ?? Self.rpcStatusName(status?[0]?.intValue)
        let details = status?[2]?.arrayValue ?? error?["details"]?.arrayValue ?? []
        let message = error?["message"]?.stringValue ?? status?[1]?.stringValue
        let rawMessage = rawBody.trimmingCharacters(in: .whitespacesAndNewlines)
        self.message = message.flatMap { $0.isEmpty ? nil : $0 }
            ?? (rawMessage.isEmpty ? "Upstream HTTP \(statusCode)" : rawMessage)

        let normalized = self.message.split(whereSeparator: { $0.isWhitespace })
            .joined(separator: " ").lowercased()
        let sentence = normalized.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        let dailyQuotas = statusCode == 429 ? Self.parseDailyQuotas(details) : []
        self.dailyQuotas = dailyQuotas

        if (statusCode == 400 || statusCode == 403),
           sentence == "region not supported" || sentence == "user location is not supported for the api use" {
            kind = .unsupportedRegion
        } else if statusCode == 403,
                  normalized.hasPrefix("your account must be verified before it can continue using the gemini api") {
            kind = .verificationRequired
        } else if statusCode == 401 && normalized.contains("unauthorized_client") {
            kind = .invalidArgument
        } else if statusCode == 401 || (statusCode == 403 && sentence == "the caller does not have permission") {
            kind = .authentication
        } else if (statusCode == 503 && normalized.hasPrefix("this model is currently experiencing high demand"))
                    || (statusCode == 404 && normalized.hasPrefix("ambiguous request for service")) {
            kind = .highDemand
        } else if !dailyQuotas.isEmpty {
            kind = .dailyQuota
        } else if statusCode == 429,
                  normalized.contains("per minute")
                    || normalized.contains("reached your usage limit for this model")
                    || normalized.contains("resets in ")
                    || Self.hasRateLimitReason(details) {
            kind = .temporaryRateLimit
        } else if statusCode == 400, Self.isInvalidArgument(rpcStatus, normalized, details: details) {
            kind = .invalidArgument
        } else {
            kind = .other
        }
    }

    func matchingDailyQuotas(for model: String) -> [DailyQuota] {
        let canonical = PlaygroundModelCatalog.canonicalUpstreamModel(model)
        return dailyQuotas.filter { quota in
            guard let quotaModel = quota.model, !quotaModel.isEmpty else { return false }
            return PlaygroundModelCatalog.canonicalUpstreamModel(quotaModel) == canonical
        }
    }

    func modelCooldown(for model: String, now: Date = Date()) -> CooldownEntry? {
        switch statusCode {
        case 429 where kind != .temporaryRateLimit:
            let matching = matchingDailyQuotas(for: model)
            if !matching.isEmpty {
                var reasons: [String] = []
                for q in matching where !reasons.contains(q.reason) {
                    reasons.append(q.reason)
                }
                let combinedReason = "\(model) \(reasons.joined(separator: " · "))"
                let validResets = matching.compactMap(\.resetsAt).filter {
                    $0 > now && $0.timeIntervalSince(now) <= 48 * 60 * 60
                }
                if let resetsAt = validResets.max() {
                    return CooldownEntry(until: resetsAt, reason: combinedReason)
                }
                return CooldownEntry(until: now.addingTimeInterval(60), reason: combinedReason)
            }
            return CooldownEntry(until: now.addingTimeInterval(60), reason: "配额或速率受限 (HTTP 429)")
        case 500...599 where kind != .highDemand:
            return CooldownEntry(until: now.addingTimeInterval(15), reason: "上游服务异常 (HTTP \(statusCode))")
        default:
            return nil
        }
    }

    private static func parseBody(_ rawBody: String) -> JSONValue? {
        var text = rawBody.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix(")]}'") {
            text = String(text.dropFirst(4)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if text.hasPrefix("[,") {
            text = "[null," + String(text.dropFirst(2))
        }
        return try? JSONValue.parse(text)
    }

    static func httpStatus(forRPCCode code: Int) -> Int {
        switch code {
        case 1: return 503 // CANCELLED (upstream cancelled, distinct from local client 499)
        case 2: return 500 // UNKNOWN
        case 3: return 400 // INVALID_ARGUMENT
        case 4: return 504 // DEADLINE_EXCEEDED
        case 5: return 404 // NOT_FOUND
        case 6: return 409 // ALREADY_EXISTS
        case 7: return 403 // PERMISSION_DENIED
        case 8: return 429 // RESOURCE_EXHAUSTED
        case 9: return 400 // FAILED_PRECONDITION
        case 10: return 409 // ABORTED
        case 11: return 400 // OUT_OF_RANGE
        case 12: return 501 // UNIMPLEMENTED
        case 13: return 500 // INTERNAL
        case 14: return 503 // UNAVAILABLE
        case 15: return 500 // DATA_LOSS
        case 16: return 401 // UNAUTHENTICATED
        default: return 502
        }
    }

    static func fromRPCStatus(code: Int, rawBody: String) -> MakerSuiteHTTPError {
        MakerSuiteHTTPError(statusCode: httpStatus(forRPCCode: code), rawBody: rawBody)
    }

    private static func rpcStatusName(_ code: Int?) -> String? {
        switch code {
        case 1: return "CANCELLED"
        case 2: return "UNKNOWN"
        case 3: return "INVALID_ARGUMENT"
        case 4: return "DEADLINE_EXCEEDED"
        case 5: return "NOT_FOUND"
        case 6: return "ALREADY_EXISTS"
        case 7: return "PERMISSION_DENIED"
        case 8: return "RESOURCE_EXHAUSTED"
        case 9: return "FAILED_PRECONDITION"
        case 10: return "ABORTED"
        case 11: return "OUT_OF_RANGE"
        case 12: return "UNIMPLEMENTED"
        case 13: return "INTERNAL"
        case 14: return "UNAVAILABLE"
        case 15: return "DATA_LOSS"
        case 16: return "UNAUTHENTICATED"
        default: return nil
        }
    }

    private static func isInvalidArgument(_ status: String?, _ message: String, details: [JSONValue]) -> Bool {
        if status == "INVALID_ARGUMENT" || status == "OUT_OF_RANGE" { return true }
        let type = "type.googleapis.com/google.rpc.BadRequest"
        if details.contains(where: { $0[0]?.stringValue == type || $0["@type"]?.stringValue == type }) { return true }
        guard status == nil else { return false }
        return message.hasPrefix("invalid json payload")
            || message.hasPrefix("request contains an invalid argument")
            || message == "invalid argument" || message == "invalid argument."
    }

    private static func hasRateLimitReason(_ details: [JSONValue]) -> Bool {
        let errorInfoType = "type.googleapis.com/google.rpc.ErrorInfo"
        let geminiDetailType = "type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"
        for detail in details {
            if (detail[0]?.stringValue == errorInfoType && detail[1]?[0]?.stringValue == "RATE_LIMIT_EXCEEDED")
                || (detail["@type"]?.stringValue == errorInfoType && detail["reason"]?.stringValue == "RATE_LIMIT_EXCEEDED") {
                return true
            }
            if detail[0]?.stringValue == geminiDetailType, let slots = detail[1]?.arrayValue {
                for idx in [28, 29] where slots.indices.contains(idx) {
                    if let arr = slots[idx][0]?.arrayValue, arr.contains(where: isPerMinuteViolation) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private static func isPerMinuteViolation(_ violation: JSONValue) -> Bool {
        if let quotaID = violation[4]?.stringValue?.lowercased(), quotaID.contains("perminute") {
            return true
        }
        if let desc = violation[1]?.stringValue?.lowercased(), desc.contains("per minute") {
            return true
        }
        return false
    }

    private static func parseDailyQuotas(_ details: [JSONValue]) -> [DailyQuota] {
        let type = "type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"
        guard let payload = details.first(where: { $0[0]?.stringValue == type })?[1],
              let slots = payload.arrayValue else { return [] }

        // Protobuf field 29 is at [28] (0-based JSPB) or [29] (1-based JSPB with message_id slot).
        let candidateIndices = [28, 29] + slots.indices.filter { $0 != 28 && $0 != 29 }
        guard let violationSlot = candidateIndices.first(where: { idx in
            guard slots.indices.contains(idx), let arr = slots[idx][0]?.arrayValue else { return false }
            return arr.contains { parseMetric(from: $0) != nil }
        }), let violations = slots[violationSlot][0]?.arrayValue else {
            return []
        }

        // Protobuf field 33 is at violationSlot + 4 (e.g. [32] or [33]).
        let resetSlot = violationSlot + 4
        let resetsAt: Date? = {
            if slots.indices.contains(resetSlot), let ts = slots[resetSlot][0].flatMap(integer) {
                return Date(timeIntervalSince1970: TimeInterval(ts))
            }
            for idx in (violationSlot + 1)..<slots.count {
                if let ts = slots[idx][0].flatMap(integer), ts > 1_700_000_000 {
                    return Date(timeIntervalSince1970: TimeInterval(ts))
                }
            }
            return nil
        }()

        return violations.compactMap { violation in
            guard let metric = parseMetric(from: violation) else { return nil }
            let model = violation[5]?.arrayValue?.first { $0[0]?.stringValue == "model" }?[1]?.stringValue
            return DailyQuota(metric: metric, model: model, limit: violation[6].flatMap(integer), resetsAt: resetsAt)
        }
    }

    private static func parseMetric(from violation: JSONValue) -> DailyQuota.Metric? {
        if let rawQuotaID = violation[4]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !rawQuotaID.isEmpty {
            if let exact = DailyQuota.Metric(rawValue: rawQuotaID) {
                return exact
            }
            let lowerID = rawQuotaID.lowercased()
            guard lowerID.contains("perday") else { return nil }
            if lowerID.contains("token") { return .tokens }
            if lowerID.contains("request") { return .requests }
            return nil
        }
        let desc = (violation[1]?.stringValue ?? "").lowercased()
        guard desc.contains("per day"), !desc.contains("per minute") else { return nil }
        if let quotaMetric = violation[3]?.stringValue?.lowercased() {
            if quotaMetric.contains("generate_content_tokens_per_model_per_user") { return .tokens }
            if quotaMetric.contains("generate_requests_per_model_per_user") { return .requests }
        }
        return nil
    }

    private static func integer(_ value: JSONValue) -> Int? {
        value.intValue ?? value.stringValue.flatMap { Int($0) }
    }
}

enum MakerSuiteRetryAction: Equatable {
    case pauseRegion(String)
    case stopAfterOutput
    case rejectRequest
    case refreshSession
    case requireLogin
    case retrySameAccount
    case tryNextAccount

    init(failure: MakerSuiteHTTPError?, hasOutput: Bool, authRefreshUsed: Bool, retriesRemaining: Int) {
        if let failure, failure.kind == .unsupportedRegion {
            self = .pauseRegion(failure.message)
        } else if hasOutput {
            self = .stopAfterOutput
        } else if failure?.statusCode == 400 || failure?.kind == .invalidArgument || (failure?.statusCode == 404 && failure?.kind != .highDemand) {
            self = .rejectRequest
        } else if failure?.kind == .authentication, !authRefreshUsed {
            self = .refreshSession
        } else if failure?.statusCode == 401 && failure?.kind == .authentication {
            self = .requireLogin
        } else if retriesRemaining > 0, failure?.kind == .highDemand || failure?.kind == .temporaryRateLimit {
            self = .retrySameAccount
        } else {
            self = .tryNextAccount
        }
    }
}
