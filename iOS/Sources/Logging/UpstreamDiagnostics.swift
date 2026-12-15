import Foundation

/// Only log fixed endpoint names and local identifiers. Never copy a URL, request
/// headers, the browser's exception message or a server-supplied error into this log.
struct UpstreamDiagnostics: Sendable {
    enum Endpoint: String, Sendable {
        case tier = "GetAiStudioBenefitTier"
        case models = "ListModels"
        case generate = "GenerateContent"
        case page = "AIStudioPage"
        case logging = "GetLoggingContext"
        case terms = "AcceptTerms"
        case challenge = "Waa/Create"
        case interpreter = "WAAInterpreter"
    }

    let prefix: String

    init(accountID: UUID, requestID: String? = nil) {
        let request = requestID.flatMap { UUID(uuidString: $0) == nil ? nil : " [\($0)]" }
        prefix = "[\(accountID.uuidString.prefix(6))]" + (request ?? "")
    }

    func failure(
        _ error: Error, endpoint: Endpoint, metrics: UpstreamTimings?, elapsed: Duration
    ) -> String? {
        let ns = error as NSError
        guard !(error is CancellationError),
              ns.domain != NSURLErrorDomain || ns.code != URLError.cancelled.rawValue else { return nil }

        let code = ns.domain == NSURLErrorDomain ? URLError.Code(rawValue: ns.code) : nil
        let phase: UpstreamTimings.Phase
        switch code {
        case .cannotFindHost, .dnsLookupFailed: phase = .dns
        case .cannotConnectToHost: phase = .connect
        case .secureConnectionFailed, .serverCertificateHasBadDate, .serverCertificateUntrusted,
             .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid, .clientCertificateRejected,
             .clientCertificateRequired: phase = .tls
        default: phase = metrics?.phase ?? .unknown
        }
        let reason = code == .timedOut ? "超时" : "中断"
        let ms = metrics?.taskMs ?? Int(max(0, elapsed.wholeMilliseconds))
        var parts = [
            prefix, "上游传输\(reason)（\(phase.rawValue)）", "endpoint=\(endpoint.rawValue)",
            "taskMs=\(ms)", "domain=\(Self.domain(ns))", "code=\(ns.code)"
        ]
        if let domain = ns.userInfo["_kCFStreamErrorDomainKey"] as? NSNumber,
           let code = ns.userInfo["_kCFStreamErrorCodeKey"] as? NSNumber {
            parts.append("cf=\(domain.intValue):\(code.intValue)")
        }
        if let underlying = ns.userInfo[NSUnderlyingErrorKey] as? NSError {
            parts.append("underlying=\(Self.domain(underlying)):\(underlying.code)")
        }
        parts.append(metrics?.summary ?? "metrics=unavailable")
        return parts.joined(separator: " ")
    }

    private static func domain(_ error: NSError) -> String {
        switch error.domain {
        case NSURLErrorDomain, NSCocoaErrorDomain, NSPOSIXErrorDomain, "kCFErrorDomainCFNetwork",
             "NSOSStatusErrorDomain": return error.domain
        default: return "other"
        }
    }

    func logFailure(_ error: Error, endpoint: Endpoint, metrics: UpstreamTimings?, started: ContinuousClock.Instant) {
        if let line = failure(error, endpoint: endpoint, metrics: metrics, elapsed: started.duration(to: .now)) {
            DiagnosticLogger.shared.warn("UpstreamNet", line)
        }
    }
}

/// Copy only the timing fields of the last transaction. A missing timestamp alone
/// does not prove a specific failure (connection reuse, pooling, cached DNS, etc.).
struct UpstreamTimings: Sendable {
    var count = 1
    var taskStart: Date
    var end: Date
    var dnsStart: Date?
    var dnsEnd: Date?
    var connectStart: Date?
    var connectEnd: Date?
    var tlsStart: Date?
    var tlsEnd: Date?
    var requestStart: Date?
    var requestEnd: Date?
    var responseStart: Date?
    var responseEnd: Date?
    var networkProtocol: String?
    var reused = false
    var proxy = false
    var cellular = false

    enum Phase: String {
        case unknown = "阶段未知"
        case dns = "DNS 解析"
        case connect = "建立连接"
        case tcp = "建立 TCP 连接"
        case tls = "TLS 握手"
        case sending = "发送请求"
        case waiting = "等待上游首字节"
        case receiving = "接收上游响应"
    }

    var phase: Phase {
        if count == 0 || responseEnd != nil { return .unknown }
        if responseStart != nil { return .receiving }
        if requestEnd != nil { return .waiting }
        if requestStart != nil { return .sending }
        if reused || connectEnd != nil { return .unknown }
        if tlsStart != nil { return tlsEnd == nil ? .tls : .unknown }
        // connectStart may include a proxy or a non-TCP transport.
        if connectStart != nil {
            return !proxy && (networkProtocol == "h2" || networkProtocol == "http/1.1")
                ? .tcp : .connect
        }
        if dnsStart != nil && dnsEnd == nil { return .dns }
        return .unknown
    }

    var taskMs: Int { Int(max(0, end.timeIntervalSince(taskStart)) * 1000) }

    var summary: String {
        guard count > 0 else { return "txCount=0" }
        let proto: String
        switch networkProtocol {
        case "h2", "h3", "http/1.1", "http/1.0": proto = networkProtocol ?? "unknown"
        default: proto = "unknown"
        }
        let phase = self.phase
        var result = ["txCount=\(count)", "proto=\(proto)", "reused=\(reused)", "proxy=\(proxy)", "cellular=\(cellular)"]
        func add(_ name: String, _ start: Date?, _ finish: Date?, while active: Bool) {
            guard let start, let stop = finish ?? (active ? end : nil), stop >= start else { return }
            result.append("\(name)Ms=\(Int(stop.timeIntervalSince(start) * 1000))")
        }
        add("dns", dnsStart, dnsEnd, while: phase == .dns)
        add("connect", connectStart, connectEnd, while: phase == .connect || phase == .tcp || phase == .tls)
        add("tls", tlsStart, tlsEnd, while: phase == .tls)
        add("send", requestStart, requestEnd, while: phase == .sending)
        add("wait", requestEnd, responseStart, while: phase == .waiting)
        add("receive", responseStart, responseEnd, while: phase == .receiving)
        return result.joined(separator: " ")
    }
}

extension UpstreamTimings {
    init(_ metrics: URLSessionTaskMetrics) {
        self.init(count: metrics.transactionMetrics.count, taskStart: metrics.taskInterval.start, end: metrics.taskInterval.end)
        guard let tx = metrics.transactionMetrics.last else { return }
        dnsStart = tx.domainLookupStartDate
        dnsEnd = tx.domainLookupEndDate
        connectStart = tx.connectStartDate
        connectEnd = tx.connectEndDate
        tlsStart = tx.secureConnectionStartDate
        tlsEnd = tx.secureConnectionEndDate
        requestStart = tx.requestStartDate
        requestEnd = tx.requestEndDate
        responseStart = tx.responseStartDate
        responseEnd = tx.responseEndDate
        networkProtocol = tx.networkProtocolName
        reused = tx.isReusedConnection
        proxy = tx.isProxyConnection
        cellular = tx.isCellular
    }
}
