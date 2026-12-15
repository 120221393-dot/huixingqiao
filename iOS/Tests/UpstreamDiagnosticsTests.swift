import Foundation
import XCTest
@testable import GGGateway

final class UpstreamDiagnosticsTests: XCTestCase {
    let account = UUID(uuidString: "F86D4A00-1234-5678-90AB-CDEF01234567")!
    let request = "b7a661b6-65d4-40f0-83db-44013ae2e48b"

    func testTimeoutWithMissingTimestampsDoesNotGuessDNSOrTCP() throws {
        let context = UpstreamDiagnostics(accountID: account)
        let start = Date(timeIntervalSince1970: 100)
        let sample = UpstreamTimings(taskStart: start, end: start.addingTimeInterval(10))
        let error = NSError(domain: NSURLErrorDomain, code: -1001, userInfo: [
            "_kCFStreamErrorDomainKey": 4, "_kCFStreamErrorCodeKey": -2102,
            NSUnderlyingErrorKey: NSError(domain: "kCFErrorDomainCFNetwork", code: -1001)
        ])
        let line = try XCTUnwrap(context.failure(error, endpoint: .models, metrics: sample, elapsed: .seconds(11)))
        for text in ["[F86D4A]", "阶段未知", "endpoint=ListModels", "code=-1001", "taskMs=10000",
                     "cf=4:-2102", "underlying=kCFErrorDomainCFNetwork:-1001", "proto=unknown"] {
            XCTAssertTrue(line.contains(text), line)
        }
        XCTAssertFalse(line.contains("waitMs="))
        let missing = try XCTUnwrap(context.failure(error, endpoint: .tier, metrics: nil, elapsed: .milliseconds(10001)))
        XCTAssertTrue(missing.contains("taskMs=10001"))
        XCTAssertTrue(missing.contains("metrics=unavailable"))
        XCTAssertTrue(missing.contains("阶段未知"))
    }

    func testTransportStagesUseLatestObservedMilestone() {
        let start = Date(timeIntervalSince1970: 100)
        var sample = UpstreamTimings(taskStart: start, end: start.addingTimeInterval(12))
        sample.dnsStart = start
        XCTAssertEqual(sample.phase, .dns)
        XCTAssertTrue(sample.summary.contains("dnsMs=12000"))
        sample.dnsEnd = start.addingTimeInterval(1)
        XCTAssertEqual(sample.phase, .unknown)
        sample.connectStart = sample.dnsEnd
        XCTAssertEqual(sample.phase, .connect)
        sample.networkProtocol = "h2"
        XCTAssertEqual(sample.phase, .tcp)
        sample.proxy = true
        XCTAssertEqual(sample.phase, .connect)
        sample.tlsStart = start.addingTimeInterval(2)
        XCTAssertEqual(sample.phase, .tls)
        XCTAssertTrue(sample.summary.contains("tlsMs=10000"))
        sample.tlsEnd = start.addingTimeInterval(3)
        sample.connectEnd = sample.tlsEnd
        XCTAssertEqual(sample.phase, .unknown)
        sample.requestStart = start.addingTimeInterval(4)
        XCTAssertEqual(sample.phase, .sending)
        sample.requestEnd = start.addingTimeInterval(5)
        XCTAssertEqual(sample.phase, .waiting)
        XCTAssertTrue(sample.summary.contains("waitMs=7000"))
        sample.responseStart = start.addingTimeInterval(7)
        XCTAssertEqual(sample.phase, .receiving)
        XCTAssertTrue(sample.summary.contains("waitMs=2000"))
        XCTAssertTrue(sample.summary.contains("receiveMs=5000"))
        sample.responseEnd = start.addingTimeInterval(8)
        XCTAssertEqual(sample.phase, .unknown)
    }

    func testReuseAndCancellation() throws {
        let context = UpstreamDiagnostics(accountID: account, requestID: request)
        var sample = UpstreamTimings(taskStart: Date(), end: Date(), reused: true)
        XCTAssertEqual(sample.phase, .unknown)
        sample.requestEnd = sample.taskStart
        XCTAssertEqual(sample.phase, .waiting)
        let line = try XCTUnwrap(context.failure(URLError(.timedOut), endpoint: .generate, metrics: sample, elapsed: .seconds(1)))
        XCTAssertTrue(line.contains(request))
        XCTAssertTrue(line.contains("等待上游首字节"))
        XCTAssertNil(context.failure(URLError(.cancelled), endpoint: .page, metrics: nil, elapsed: .zero))
        XCTAssertNil(context.failure(CancellationError(), endpoint: .logging, metrics: nil, elapsed: .zero))
    }

    func testExplicitErrorAndPrivacy() throws {
        let sensitive = "private-input-should-not-be-logged"
        let context = UpstreamDiagnostics(accountID: account, requestID: sensitive)
        let error = NSError(domain: NSURLErrorDomain, code: URLError.dnsLookupFailed.rawValue, userInfo: [
            NSLocalizedDescriptionKey: sensitive, NSURLErrorFailingURLStringErrorKey: "https://example.com/?key=\(sensitive)",
            NSUnderlyingErrorKey: NSError(domain: sensitive, code: -1)
        ])
        let line = try XCTUnwrap(context.failure(error, endpoint: .page, metrics: nil, elapsed: .milliseconds(51)))
        XCTAssertTrue(line.contains("DNS 解析"))
        XCTAssertFalse(line.contains(sensitive))
        XCTAssertFalse(line.contains(account.uuidString))
        XCTAssertFalse(line.contains("超时"))
    }

    func testWAAStepDistinguishesInternalTimeoutsAndExceptions() throws {
        let timeout = ["ggWAAError": "timeout"]
        XCTAssertTrue(try XCTUnwrap(WAAScriptStep.initialize.failure(in: timeout)).contains("VM 初始化超时"))
        XCTAssertTrue(try XCTUnwrap(WAAScriptStep.sign.failure(in: timeout)).contains("签名计算超时"))
        XCTAssertTrue(try XCTUnwrap(WAAScriptStep.renew.failure(in: timeout)).contains("续签快照计算超时"))
        XCTAssertNil(WAAScriptStep.initialize.failure(in: ["ok": true]))
        XCTAssertNil(WAAScriptStep.sign.failure(in: "!test"))
        let js = try XCTUnwrap(WAAScriptStep.sign.failure(in: [
            "ggWAAError": "exception", "name": "TypeError", "line": 7, "column": 12, "message": "secret"
        ] as [String: Any]))
        XCTAssertTrue(js.contains("TypeError"))
        XCTAssertTrue(js.contains("第 7 行第 12 列"))
        XCTAssertFalse(js.contains("secret"))
        let unexpected = WAAScriptStep.sign.failure(in: ["ggWAAError": "secret", "name": "secret"])
        XCTAssertFalse(try XCTUnwrap(unexpected).contains("secret"))
        let wk = NSError(domain: "WKErrorDomain", code: 4, userInfo: [
            "WKJavaScriptExceptionLineNumber": 19, "WKJavaScriptExceptionMessage": "secret"
        ])
        let native = WAAScriptStep.initialize.webKitFailure(wk)
        XCTAssertTrue(native.contains("第 19 行"))
        XCTAssertFalse(native.contains("secret"))
    }
}
