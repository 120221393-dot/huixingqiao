import Foundation
import XCTest
@testable import GGGateway

@MainActor
final class ModelQuotaStoreTests: XCTestCase {
    func testQuotaConservationAcrossEarly429CrossMetric429AndOverCap() {
        let suiteName = "com.gggateway.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ModelQuotaStore(userDefaults: defaults)
        let now = Date(timeIntervalSince1970: 1_796_150_000)
        let until = now.addingTimeInterval(3_600)

        var sessionPro = StoredSession()
        sessionPro.cookies = [AuthCookieRecord(name: "SAPISID", value: "v")]
        sessionPro.accountTier = .pro

        var accEarly429 = AccountProfile(id: UUID(), label: "提前429", session: sessionPro)
        accEarly429.cooldowns["gemini-4-neon"] = CooldownEntry(until: until, reason: "gemini-4-neon 日请求额度已用尽")

        var accTok429 = AccountProfile(id: UUID(), label: "Token429", session: sessionPro)
        accTok429.cooldowns["gemini-4-neon"] = CooldownEntry(until: until, reason: "gemini-4-neon 日 token 额度已用尽")

        let accOverCap = AccountProfile(id: UUID(), label: "超预设未429", session: sessionPro)
        let accHealthy = AccountProfile(id: UUID(), label: "正常账号", session: sessionPro)

        let usage: [UUID: [String: ModelCycleUsage]] = [
            accEarly429.id: ["gemini-4-neon": ModelCycleUsage(calls: 12, tokens: 900_000)],
            accTok429.id: ["gemini-4-neon": ModelCycleUsage(calls: 19, tokens: 15_000_000)],
            accOverCap.id: ["gemini-4-neon": ModelCycleUsage(calls: 68, tokens: 2_800_000)],
            accHealthy.id: ["gemini-4-neon": ModelCycleUsage(calls: 20, tokens: 1_200_000)]
        ]

        let accounts = [accEarly429, accTok429, accOverCap, accHealthy]
        let (used, _) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: accounts,
            usageByAccount: usage,
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        let poolRow = used[0]
        // 4 Pro accounts * 50 = 200 cap; only accHealthy has 30 remaining!
        // accOverCap (68 > 50) clamps remaining to 0 without subtracting 18 from accHealthy.
        XCTAssertEqual(poolRow.capRequests, 200)
        XCTAssertEqual(poolRow.remainingRequests, 30)
        XCTAssertEqual(poolRow.solidRequests + poolRow.lockedRequests + poolRow.remainingRequests, poolRow.capRequests)
        XCTAssertEqual(poolRow.solidTokens + poolRow.lockedTokens + (poolRow.capTokens - poolRow.solidTokens - poolRow.lockedTokens), poolRow.capTokens)
        XCTAssertFalse(poolRow.isRestricted)

        let overSingle = store.accountStat(for: accOverCap, upstreamModel: "gemini-4-neon", usage: usage[accOverCap.id]?["gemini-4-neon"], period: .current, now: now)
        XCTAssertFalse(overSingle.isRestricted)
        XCTAssertTrue(overSingle.overCapWithoutRestriction)
        XCTAssertEqual(overSingle.remainingRequests, 0)
        XCTAssertEqual(overSingle.lockedRequests, 0)
        XCTAssertEqual(overSingle.solidRequests, 50)
    }

    func testImportPreviewDiffApplyAndRestore() throws {
        let suiteName = "com.gggateway.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ModelQuotaStore(userDefaults: defaults)
        XCTAssertEqual(store.sourceLabel, "默认")

        let json = """
        {
          "version": 1,
          "tiers": {
            "Pro": {
              "pg-gemini-4-neon": { "maxRequests": 220, "maxTokens": 6000000 }
            }
          }
        }
        """
        let preview = try store.previewImport(jsonString: json, knownModels: ["gemini-4-neon"])
        XCTAssertEqual(preview.changes.count, 2)
        store.applyImport(preview)
        XCTAssertEqual(store.sourceLabel, "自定义")
        XCTAssertTrue(store.isModified(upstreamModel: "gemini-4-neon", tier: .pro))
        XCTAssertEqual(store.cap(for: "pg-gemini-4-neon-xhigh", tier: .pro), ModelQuotaCap(maxRequests: 220, maxTokens: 6_000_000))

        store.setCap(ModelQuotaCap(maxRequests: 250, maxTokens: 6_000_000), for: "gemini-4-neon", tier: .pro)
        XCTAssertTrue(store.isModified(upstreamModel: "gemini-4-neon", tier: .pro))
        store.restoreDefault(for: "gemini-4-neon", tier: .pro)
        XCTAssertFalse(store.isModified(upstreamModel: "gemini-4-neon", tier: .pro))
        XCTAssertEqual(store.cap(for: "gemini-4-neon", tier: .pro), ModelQuotaCap(maxRequests: 50, maxTokens: 15_000_000))
        XCTAssertEqual(store.cap(for: "pg-gemini-4-neon-xhigh", tier: .ultra), ModelQuotaCap(maxRequests: 100, maxTokens: 15_000_000))
        XCTAssertEqual(store.cap(for: "gemini-4-carbon", tier: .ultra), ModelQuotaCap(maxRequests: 150, maxTokens: 20_000_000))
        XCTAssertEqual(store.cap(for: "gemini-4-argon", tier: .ultra), .unknown)
        XCTAssertEqual(store.cap(for: "gemini-4-neon", tier: .free), ModelQuotaCap(maxRequests: 0, maxTokens: 0))
        XCTAssertEqual(store.cap(for: "gemini-4-carbon", tier: .pro), ModelQuotaCap(maxRequests: 0, maxTokens: 0))
        XCTAssertEqual(store.sourceLabel, "默认")

        store.restoreAllDefaults()
        XCTAssertEqual(store.sourceLabel, "默认")
        XCTAssertEqual(store.cap(for: "gemini-4-neon", tier: .pro).maxRequests, 50)
    }

    func testDisabledAndIneligibleAccountsExcludedFromCurrentRemainingWhilePreservingPreviousCycle() {
        let suiteName = "com.gggateway.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ModelQuotaStore(userDefaults: defaults)
        var sessionFree = StoredSession()
        sessionFree.cookies = [AuthCookieRecord(name: "SAPISID", value: "v")]
        sessionFree.accountTier = .free

        let disabledFree = AccountProfile(id: UUID(), label: "停用Free", isEnabled: false, session: sessionFree)
        let activeFree = AccountProfile(id: UUID(), label: "正常Free", isEnabled: true, session: sessionFree)

        // 1. Single disabled account has 0 remaining in current cycle
        let (_, unusedWhenAllDisabled) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: [disabledFree],
            usageByAccount: [:],
            period: .current,
            scopedAccountID: nil
        )
        XCTAssertEqual(unusedWhenAllDisabled.first?.remainingRequests, 0)

        // 2. Catalog requires Pro -> Free account has 0 remaining
        let proEntry = PlaygroundCatalogEntry(model: PlaygroundCatalogModel(
            upstreamModel: "gemini-4-neon", displayName: "Neon", accessModes: [3]
        ))
        let (_, unusedIneligible) = store.computeModelStats(
            models: ["gemini-4-neon"],
            catalogEntries: [proEntry],
            usesDefaults: false,
            accounts: [activeFree],
            usageByAccount: [:],
            period: .current,
            scopedAccountID: nil
        )
        XCTAssertEqual(unusedIneligible.first?.remainingRequests, 0)

        // 3. Disabling an account today preserves its historical calls in previous cycle
        let prevUsage: [UUID: [String: ModelCycleUsage]] = [
            disabledFree.id: ["gemini-4-neon": ModelCycleUsage(calls: 7, tokens: 10_000)],
            activeFree.id: ["gemini-4-neon": ModelCycleUsage(calls: 3, tokens: 5_000)]
        ]
        let (prevUsed, _) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: [disabledFree, activeFree],
            usageByAccount: prevUsage,
            period: .previous,
            scopedAccountID: nil
        )
        XCTAssertEqual(prevUsed.first?.calls, 10)
    }

    func testTransient500CooldownHugeFloatImportUnknownModelExportAndFailoverAttempts() throws {
        let suiteName = "com.gggateway.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ModelQuotaStore(userDefaults: defaults)
        let now = Date(timeIntervalSince1970: 1_796_150_000)
        var sessionFree = StoredSession()
        sessionFree.cookies = [AuthCookieRecord(name: "SAPISID", value: "v")]
        sessionFree.accountTier = .free

        // Transient 500 15s cooldown is NOT marked as daily quota exhausted; Free account has 50 on hydrogen and 0 (ineligible) on neon
        var acc500 = AccountProfile(id: UUID(), label: "临时500", session: sessionFree)
        acc500.cooldowns["gemini-4-hydrogen"] = CooldownEntry(until: now.addingTimeInterval(15), reason: "上游服务异常 (HTTP 500)")
        let stat500 = store.accountStat(for: acc500, upstreamModel: "gemini-4-hydrogen", usage: nil, period: .current, now: now)
        XCTAssertFalse(stat500.isRestricted)
        XCTAssertEqual(stat500.remainingRequests, 50)
        XCTAssertEqual(store.accountStat(for: acc500, upstreamModel: "gemini-4-neon", usage: nil, period: .current, now: now).remainingRequests, 0)

        // Huge float out of Int range does not crash; unknown imported model stays in exportJSON
        let importJSON = """
        {
          "tiers": {
            "Free": {
              "pg-gemini-future-new": { "maxRequests": 12345, "maxTokens": 999999 },
              "pg-gemini-overflow": { "maxRequests": 1e35, "maxTokens": 1e40 }
            }
          }
        }
        """
        let preview = try store.previewImport(jsonString: importJSON, knownModels: [])
        store.applyImport(preview)
        XCTAssertTrue(store.configuredUpstreamModels.contains("gemini-future-new"))
        let exported = store.exportJSON(models: ["gemini-4-neon"])
        XCTAssertTrue(exported.contains("pg-gemini-future-new"))
        XCTAssertTrue(exported.contains("12345"))

        // Failover attempt tracking credits A with daily limit hit and B with 1 call, while local 502 deducts 0
        let accA = UUID()
        let accB = UUID()
        var failoverRecord = RequestRecord(
            id: "r1", startedAt: now, quotaDay: "2026-11-30", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-neon", upstreamModel: "gemini-4-neon", thinkingLevel: nil, disableThinking: false,
            delivery: .sse, clientUserAgent: nil, accountID: accB, accountLabel: "B", status: .success, httpStatus: 200
        )
        failoverRecord.quotaAttempts = [
            QuotaAttemptRecord(accountID: accA, upstreamModel: "gemini-4-neon", countedCall: false, tokens: 0, hitRequestLimit: true, hitTokenLimit: false),
            QuotaAttemptRecord(accountID: accB, upstreamModel: "gemini-4-neon", countedCall: true, tokens: 420, hitRequestLimit: false, hitTokenLimit: false)
        ]
        var localSignFailRecord = RequestRecord(
            id: "r2", startedAt: now, quotaDay: "2026-11-30", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-neon", upstreamModel: "gemini-4-neon", thinkingLevel: nil, disableThinking: false,
            delivery: .sse, clientUserAgent: nil, accountID: accB, accountLabel: "B", status: .error, httpStatus: 502
        )
        localSignFailRecord.quotaAttempts = []

        var usageMap: [UUID: [String: ModelCycleUsage]] = [:]
        ModelCycleUsage.apply(failoverRecord, into: &usageMap)
        ModelCycleUsage.apply(localSignFailRecord, into: &usageMap)

        XCTAssertEqual(usageMap[accA]?["gemini-4-neon"]?.calls, 0)
        XCTAssertEqual(usageMap[accA]?["gemini-4-neon"]?.hitRequestLimit, true)
        XCTAssertEqual(usageMap[accB]?["gemini-4-neon"]?.calls, 1)
        XCTAssertEqual(usageMap[accB]?["gemini-4-neon"]?.tokens, 420)

        // Unknown imported model is NOT shown as having 12,345 available calls in current cycle
        let (_, unusedWithImported) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: [acc500],
            usageByAccount: [:],
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertFalse(unusedWithImported.contains { $0.upstreamModel == "gemini-future-new" })
        let unknownStat = store.accountStat(for: acc500, upstreamModel: "gemini-future-new", usage: nil, period: .current, now: now)
        XCTAssertEqual(unknownStat.remainingRequests, 0)

        // Deleted account preserves current-cycle calls (7 + 3 = 10), even when all accounts are deleted
        let deletedID = UUID()
        let curUsage: [UUID: [String: ModelCycleUsage]] = [
            deletedID: ["gemini-4-neon": ModelCycleUsage(calls: 7, tokens: 700)],
            acc500.id: ["gemini-4-neon": ModelCycleUsage(calls: 3, tokens: 300)]
        ]
        let (curUsed, _) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: [acc500],
            usageByAccount: curUsage,
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(curUsed.first?.calls, 10)
        let (allDeletedUsed, _) = store.computeModelStats(
            models: ["gemini-4-neon"],
            accounts: [],
            usageByAccount: curUsage,
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(allDeletedUsed.first?.calls, 10)

        // Dual cooldown reason marks restriction == .both in current cycle & huge Int.max cap doesn't overflow ratio
        store.setCap(ModelQuotaCap(maxRequests: 100, maxTokens: Int.max), for: "gemini-4-hydrogen", tier: .free)
        var accMaxLocked = AccountProfile(id: UUID(), label: "双限锁死", session: sessionFree)
        accMaxLocked.cooldowns["gemini-4-hydrogen"] = CooldownEntry(
            until: now.addingTimeInterval(3_600),
            reason: "gemini-4-hydrogen 日请求额度已用尽 · 日 token 额度已用尽"
        )
        let dualStat = store.accountStat(for: accMaxLocked, upstreamModel: "gemini-4-hydrogen", usage: nil, period: .current, now: now)
        XCTAssertEqual(dualStat.restriction, .both)
        let (hugeUsed, _) = store.computeModelStats(
            models: ["gemini-4-hydrogen"],
            accounts: [accMaxLocked, acc500],
            usageByAccount: [acc500.id: ["gemini-4-hydrogen": ModelCycleUsage(calls: 1, tokens: 30)]],
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(hugeUsed[0].effectiveTokenRatio, 0.5, accuracy: 0.001)

        // Deleted Ultra account preserves Ultra cap (150 + 50 = 200 on hydrogen) in previous cycle AND supports single-account scoping
        let deletedUltraID = UUID()
        let prevDeletedUsage: [UUID: [String: ModelCycleUsage]] = [
            deletedUltraID: ["gemini-4-hydrogen": ModelCycleUsage(calls: 7, tokens: 1_000, lastKnownLabel: "已删Ultra", lastKnownTier: .ultra)],
            acc500.id: ["gemini-4-hydrogen": ModelCycleUsage(calls: 3, tokens: 500, lastKnownLabel: "正常Free", lastKnownTier: .free)]
        ]
        store.restoreDefault(for: "gemini-4-hydrogen", tier: .free)
        let (prevPoolRows, _) = store.computeModelStats(
            models: ["gemini-4-hydrogen"],
            accounts: [acc500],
            usageByAccount: prevDeletedUsage,
            period: .previous,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(prevPoolRows[0].calls, 10)
        XCTAssertEqual(prevPoolRows[0].capRequests, 200)
        let (prevSingleDeleted, _) = store.computeModelStats(
            models: ["gemini-4-hydrogen"],
            accounts: [acc500],
            usageByAccount: prevDeletedUsage,
            period: .previous,
            scopedAccountID: deletedUltraID,
            now: now
        )
        XCTAssertTrue(prevSingleDeleted[0].isSingleAccount)
        XCTAssertEqual(prevSingleDeleted[0].calls, 7)
        XCTAssertEqual(prevSingleDeleted[0].capRequests, 150)

        // Cross-reset-boundary attempt attribution & totalTokens-only fallback
        var totalOnlyRecord = RequestRecord(
            id: "r3", startedAt: now, quotaDay: "2026-11-30", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-neon", upstreamModel: "gemini-4-neon", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil, accountID: accB, accountLabel: "B", status: .success, httpStatus: 200,
            totalTokens: 550
        )
        totalOnlyRecord.quotaAttempts = [
            QuotaAttemptRecord(accountID: accA, upstreamModel: "gemini-4-neon", quotaDay: "2026-11-30", countedCall: false, tokens: 0, hitRequestLimit: true),
            QuotaAttemptRecord(accountID: accB, upstreamModel: "gemini-4-neon", quotaDay: "2026-12-01", countedCall: true, tokens: totalOnlyRecord.effectiveQuotaTokens)
        ]
        var day1Map: [UUID: [String: ModelCycleUsage]] = [:]
        var day2Map: [UUID: [String: ModelCycleUsage]] = [:]
        ModelCycleUsage.apply(totalOnlyRecord, targetDay: "2026-11-30", into: &day1Map)
        ModelCycleUsage.apply(totalOnlyRecord, targetDay: "2026-12-01", into: &day2Map)
        XCTAssertEqual(day1Map[accA]?["gemini-4-neon"]?.hitRequestLimit, true)
        XCTAssertNil(day1Map[accB]?["gemini-4-neon"])
        XCTAssertEqual(day2Map[accB]?["gemini-4-neon"]?.calls, 1)
        XCTAssertEqual(day2Map[accB]?["gemini-4-neon"]?.tokens, 550)

        // Downgrading A from Ultra to Free today still uses Ultra (150 + 50 = 200 on hydrogen) in previous cycle
        let downgradedA = AccountProfile(id: deletedUltraID, label: "已降级A", isEnabled: true, session: sessionFree)
        let (prevAfterDowngrade, _) = store.computeModelStats(
            models: ["gemini-4-hydrogen"],
            accounts: [downgradedA, acc500],
            usageByAccount: prevDeletedUsage,
            period: .previous,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(prevAfterDowngrade[0].calls, 10)
        XCTAssertEqual(prevAfterDowngrade[0].capRequests, 200)

        // Missing-reset daily 429 stays restricted & retryableAfterLimit == true at t + 61s until a new call succeeds or cooldown is cleared
        let unrecUsage = ModelCycleUsage(calls: 0, tokens: 0, hitRequestLimit: true, hitTokenLimit: false, lastRequestLimitAt: now)
        let statAfter61s = store.accountStat(for: acc500, upstreamModel: "gemini-4-hydrogen", usage: unrecUsage, period: .current, now: now.addingTimeInterval(61))
        XCTAssertEqual(statAfter61s.remainingRequests, 0)
        XCTAssertEqual(statAfter61s.restriction, .requests)
        XCTAssertTrue(statAfter61s.retryableAfterLimit)

        // Cross-model historical tier in previous cycle: A used Flash as Ultra yesterday, downgraded to Free today -> Hydrogen cap stays 200
        let prevFlashOnlyA: [UUID: [String: ModelCycleUsage]] = [
            downgradedA.id: ["gemini-3.8-flash": ModelCycleUsage(calls: 2, tokens: 100, lastKnownLabel: "已降级A", lastKnownTier: .ultra)],
            acc500.id: ["gemini-4-hydrogen": ModelCycleUsage(calls: 10, tokens: 500, lastKnownLabel: "正常Free", lastKnownTier: .free)]
        ]
        let (prevCrossModelRows, _) = store.computeModelStats(
            models: ["gemini-4-hydrogen"],
            accounts: [downgradedA, acc500],
            usageByAccount: prevFlashOnlyA,
            period: .previous,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(prevCrossModelRows.first(where: { $0.upstreamModel == "gemini-4-hydrogen" })?.capRequests, 200)

        // Same-cycle mid-day upgrade: A called Flash as Free first, then upgraded to Ultra and called Carbon -> unused Hydrogen cap is 200
        var midFree = RequestRecord(
            id: "mid-free", startedAt: now.addingTimeInterval(10), quotaDay: "2026-11-30", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-3.8-flash", upstreamModel: "gemini-3.8-flash", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil, accountID: downgradedA.id, accountLabel: "已降级A", accountTier: .free, status: .success, httpStatus: 200
        )
        midFree.quotaAttempts = [
            QuotaAttemptRecord(accountID: downgradedA.id, accountLabel: "已降级A", accountTier: .free, upstreamModel: "gemini-3.8-flash", startedAt: now.addingTimeInterval(10), quotaDay: "2026-11-30", countedCall: true, tokens: 50)
        ]
        var midUltra = RequestRecord(
            id: "mid-ultra", startedAt: now.addingTimeInterval(60), quotaDay: "2026-11-30", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-carbon", upstreamModel: "gemini-4-carbon", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil, accountID: downgradedA.id, accountLabel: "已降级A", accountTier: .ultra, status: .success, httpStatus: 200
        )
        midUltra.quotaAttempts = [
            QuotaAttemptRecord(accountID: downgradedA.id, accountLabel: "已降级A", accountTier: .ultra, upstreamModel: "gemini-4-carbon", startedAt: now.addingTimeInterval(60), quotaDay: "2026-11-30", countedCall: true, tokens: 80)
        ]
        var midCycleMap: [UUID: [String: ModelCycleUsage]] = [:]
        ModelCycleUsage.apply(midFree, targetDay: "2026-11-30", into: &midCycleMap)
        ModelCycleUsage.apply(midUltra, targetDay: "2026-11-30", into: &midCycleMap)
        let (_, midCycleUnused) = store.computeModelStats(
            models: ["gemini-4-hydrogen", "gemini-3.8-flash", "gemini-4-carbon"],
            accounts: [downgradedA, acc500],
            usageByAccount: midCycleMap,
            period: .previous,
            scopedAccountID: nil,
            now: now.addingTimeInterval(120)
        )
        XCTAssertEqual(midCycleUnused.first(where: { $0.upstreamModel == "gemini-4-hydrogen" })?.capRequests, 200)

        // Out-of-order concurrent requests: earlier 429 applied after later 200 does NOT overwrite remaining back to 0
        var concSuccess = RequestRecord(
            id: "conc-ok", startedAt: now.addingTimeInterval(10), quotaDay: "2026-12-01", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-hydrogen", upstreamModel: "gemini-4-hydrogen", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil, accountID: acc500.id, accountLabel: "正常Free", status: .success, httpStatus: 200
        )
        concSuccess.quotaAttempts = [
            QuotaAttemptRecord(accountID: acc500.id, upstreamModel: "gemini-4-hydrogen", startedAt: now.addingTimeInterval(120), quotaDay: "2026-12-01", countedCall: true, tokens: 100)
        ]
        var conc429 = RequestRecord(
            id: "conc-429", startedAt: now.addingTimeInterval(20), quotaDay: "2026-12-01", protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-hydrogen", upstreamModel: "gemini-4-hydrogen", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil, accountID: acc500.id, accountLabel: "正常Free", status: .error, httpStatus: 429
        )
        conc429.quotaAttempts = [
            QuotaAttemptRecord(accountID: acc500.id, upstreamModel: "gemini-4-hydrogen", startedAt: now.addingTimeInterval(25), quotaDay: "2026-12-01", countedCall: false, hitRequestLimit: true)
        ]
        var concMap: [UUID: [String: ModelCycleUsage]] = [:]
        ModelCycleUsage.apply(concSuccess, targetDay: "2026-12-01", into: &concMap)
        ModelCycleUsage.apply(conc429, targetDay: "2026-12-01", into: &concMap)
        let concStat = store.accountStat(for: acc500, upstreamModel: "gemini-4-hydrogen", usage: concMap[acc500.id]?["gemini-4-hydrogen"], period: .current, now: now.addingTimeInterval(130))
        XCTAssertEqual(concStat.calls, 1)
        XCTAssertEqual(concStat.remainingRequests, 49)

        // Failover ending in 503 on B: A hits daily 429, switches to B which returns 503 -> filter matches BOTH A and B while counting 0 calls
        let failProfileA = AccountProfile(id: UUID(), label: "A", session: sessionFree)
        let failProfileB = AccountProfile(id: UUID(), label: "B", session: sessionFree)
        let dayKeyNow = InvocationDay.key(at: now)
        let prevKeyNow = InvocationDay.previousKey(at: now)
        let trace503 = InvocationTrace(RequestRecord(
            id: "r503", startedAt: now, quotaDay: dayKeyNow, protocolKind: .openAI, path: "/v1/chat/completions",
            model: "pg-gemini-4-neon", upstreamModel: "gemini-4-neon", thinkingLevel: nil, disableThinking: false,
            delivery: .sync, clientUserAgent: nil
        ))
        trace503.enableQuotaTracking()
        trace503.select(failProfileA, strategy: .fillFirst, at: now)
        trace503.recordDailyQuotaHit(accountID: failProfileA.id, upstreamModel: "gemini-4-neon", hitRequestLimit: true, hitTokenLimit: false, at: now)
        trace503.select(failProfileB, strategy: .fillFirst, at: now.addingTimeInterval(1))
        let rec503 = trace503.complete(status: .error, code: 503, errorStatus: nil, error: "Service Unavailable")
        XCTAssertTrue(InvocationHistoryFilter(range: .currentCycle, accountID: failProfileA.id).matches(rec503, now: now.addingTimeInterval(5), day: dayKeyNow, previousDay: prevKeyNow))
        XCTAssertTrue(InvocationHistoryFilter(range: .currentCycle, accountID: failProfileB.id).matches(rec503, now: now.addingTimeInterval(5), day: dayKeyNow, previousDay: prevKeyNow))
        var fail503Map: [UUID: [String: ModelCycleUsage]] = [:]
        ModelCycleUsage.apply(rec503, targetDay: dayKeyNow, into: &fail503Map)
        XCTAssertEqual(fail503Map[failProfileB.id]?["gemini-4-neon"]?.calls ?? 0, 0)
    }

    func testUnknownQuotaCapAggregationSortingRestrictionAndImportExport() throws {
        let suiteName = "com.gggateway.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ModelQuotaStore(userDefaults: defaults)
        let now = Date(timeIntervalSince1970: 1_796_150_000)

        for model in ["gemma-4-26b-a4b-it", "gemma-4-31b-it", "gemini-robotics-er-2-preview", "gemini-5-unmeasured"] {
            for tier in [AccountTier.free, .pro, .ultra] {
                XCTAssertEqual(store.cap(for: model, tier: tier), .unknown)
            }
        }

        var sessionUltra = StoredSession()
        sessionUltra.cookies = [AuthCookieRecord(name: "SAPISID", value: "u")]
        sessionUltra.accountTier = .ultra

        var sessionFree = StoredSession()
        sessionFree.cookies = [AuthCookieRecord(name: "SAPISID", value: "f")]
        sessionFree.accountTier = .free

        let accUltra = AccountProfile(id: UUID(), label: "主力Ultra", session: sessionUltra)
        var accFreeRestricted = AccountProfile(id: UUID(), label: "受限Free", session: sessionFree)
        accFreeRestricted.cooldowns["gemini-robotics-er-2-preview"] = CooldownEntry(
            until: now.addingTimeInterval(3_600),
            reason: "gemini-robotics-er-2-preview 日请求额度已用尽"
        )

        let roboticsModel = PlaygroundCatalogModel(upstreamModel: "gemini-robotics-er-2-preview", displayName: "Robotics")
        let flashModel = PlaygroundCatalogModel(upstreamModel: "gemini-3.8-flash", displayName: "Flash")
        let entries = [PlaygroundCatalogEntry(model: roboticsModel), PlaygroundCatalogEntry(model: flashModel)]
        let accModels: [UUID: [PlaygroundCatalogModel]] = [
            accUltra.id: [roboticsModel, flashModel],
            accFreeRestricted.id: [roboticsModel, flashModel]
        ]
        let usage: [UUID: [String: ModelCycleUsage]] = [
            accUltra.id: [
                "gemini-robotics-er-2-preview": ModelCycleUsage(calls: 3_876, tokens: 52_542_609),
                "gemini-3.8-flash": ModelCycleUsage(calls: 30, tokens: 1_000_000)
            ],
            accFreeRestricted.id: [
                "gemini-robotics-er-2-preview": ModelCycleUsage(calls: 20, tokens: 410_000)
            ]
        ]

        let (used, _) = store.computeModelStats(
            models: ["gemini-robotics-er-2-preview", "gemini-3.8-flash"],
            catalogEntries: entries,
            usesDefaults: false,
            accountModels: accModels,
            accounts: [accUltra, accFreeRestricted],
            usageByAccount: usage,
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        // Known-cap Flash (urgency > 0) sorts ahead of unrestricted unknown-cap Robotics (urgency == 0) despite 3,896 calls.
        XCTAssertEqual(used.map(\.upstreamModel), ["gemini-3.8-flash", "gemini-robotics-er-2-preview"])

        let robRow = try XCTUnwrap(used.first { $0.upstreamModel == "gemini-robotics-er-2-preview" })
        XCTAssertFalse(robRow.isRestricted)
        XCTAssertEqual(robRow.calls, 3_896)
        XCTAssertEqual(robRow.capRequests, -1)
        XCTAssertEqual(robRow.capTokens, -1)
        XCTAssertEqual(robRow.remainingRequests, -1)
        XCTAssertEqual(robRow.urgency, 0)

        let freeAccStat = try XCTUnwrap(robRow.perAccount.first { $0.accountID == accFreeRestricted.id })
        XCTAssertTrue(freeAccStat.isRestricted)
        XCTAssertEqual(freeAccStat.remainingRequests, 0)
        XCTAssertEqual(freeAccStat.capRequests, -1)

        // When ALL eligible accounts are restricted, pool row becomes restricted (remaining = 0, urgency = 2.0 -> sorts first).
        let (allRestrUsed, _) = store.computeModelStats(
            models: ["gemini-robotics-er-2-preview", "gemini-3.8-flash"],
            catalogEntries: entries,
            usesDefaults: false,
            accountModels: [accFreeRestricted.id: [roboticsModel, flashModel]],
            accounts: [accFreeRestricted],
            usageByAccount: usage,
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(allRestrUsed.first?.upstreamModel, "gemini-robotics-er-2-preview")
        XCTAssertTrue(allRestrUsed[0].isRestricted)
        XCTAssertEqual(allRestrUsed[0].remainingRequests, 0)
        XCTAssertEqual(allRestrUsed[0].capRequests, -1)

        // Override fixed -> export -> import null/-1 back to unknown
        store.setCap(ModelQuotaCap(maxRequests: 500, maxTokens: 10_000_000), for: "gemini-robotics-er-2-preview", tier: .ultra)
        XCTAssertTrue(store.isModified(upstreamModel: "gemini-robotics-er-2-preview", tier: .ultra))

        let resetJSON = """
        {
          "tiers": {
            "Ultra": {
              "pg-gemini-robotics-er-2-preview": { "maxRequests": null, "maxTokens": -1 }
            }
          }
        }
        """
        let preview = try store.previewImport(jsonString: resetJSON, knownModels: ["gemini-robotics-er-2-preview"])
        XCTAssertEqual(preview.changes.count, 2)
        store.applyImport(preview)
        XCTAssertFalse(store.isModified(upstreamModel: "gemini-robotics-er-2-preview", tier: .ultra))
        XCTAssertEqual(store.cap(for: "gemini-robotics-er-2-preview", tier: .ultra), .unknown)

        // 1. Single-account view for healthy accUltra does NOT pull in 0-call model restricted only on accFreeRestricted
        var zeroCallFreeRestricted = AccountProfile(id: UUID(), label: "零调用受限Free", session: sessionFree)
        zeroCallFreeRestricted.cooldowns["gemini-robotics-er-2-preview"] = CooldownEntry(
            until: now.addingTimeInterval(3_600),
            reason: "gemini-robotics-er-2-preview 日请求额度已用尽"
        )
        let (singleUsed, singleUnused) = store.computeModelStats(
            models: ["gemini-robotics-er-2-preview"],
            catalogEntries: [PlaygroundCatalogEntry(model: roboticsModel)],
            usesDefaults: false,
            accountModels: [accUltra.id: [roboticsModel], zeroCallFreeRestricted.id: [roboticsModel]],
            accounts: [accUltra, zeroCallFreeRestricted],
            usageByAccount: [:],
            period: .current,
            scopedAccountID: accUltra.id,
            now: now
        )
        XCTAssertTrue(singleUsed.isEmpty)
        XCTAssertTrue(singleUnused.contains { $0.upstreamModel == "gemini-robotics-er-2-preview" })

        // 2. Disabled account with unknown cap and 3 completed calls does NOT turn active known-cap pool into unknown
        store.setCap(ModelQuotaCap(maxRequests: 100, maxTokens: 5_000_000), for: "gemini-robotics-er-2-preview", tier: .free)
        let activeKnownFree = AccountProfile(id: UUID(), label: "正常已知Free", isEnabled: true, session: sessionFree)
        let disabledUnknownUltra = AccountProfile(id: UUID(), label: "停用未知Ultra", isEnabled: false, session: sessionUltra)
        let (mixedUsed, _) = store.computeModelStats(
            models: ["gemini-robotics-er-2-preview"],
            catalogEntries: [PlaygroundCatalogEntry(model: roboticsModel)],
            usesDefaults: false,
            accountModels: [activeKnownFree.id: [roboticsModel], disabledUnknownUltra.id: [roboticsModel]],
            accounts: [activeKnownFree, disabledUnknownUltra],
            usageByAccount: [
                activeKnownFree.id: ["gemini-robotics-er-2-preview": ModelCycleUsage(calls: 10, tokens: 1_000)],
                disabledUnknownUltra.id: ["gemini-robotics-er-2-preview": ModelCycleUsage(calls: 3, tokens: 500)]
            ],
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertEqual(mixedUsed[0].calls, 13)
        XCTAssertEqual(mixedUsed[0].capRequests, 103)
        XCTAssertEqual(mixedUsed[0].remainingRequests, 90)

        // 3. Half-unknown & fractional JSON import (both number and string) rounds half-away-from-zero (2.5 -> 3) and maps negatives (-0.2 -> -1)
        let fracJSON = """
        {
          "tiers": {
            "Free": {
              "pg-gemini-robotics-er-2-preview": { "maxRequests": 2.5, "maxTokens": -0.2 },
              "pg-gemma-4-26b-a4b-it": { "maxRequests": "2.5", "maxTokens": "2,500.5" }
            }
          }
        }
        """
        let fracPreview = try store.previewImport(jsonString: fracJSON, knownModels: ["gemini-robotics-er-2-preview", "gemma-4-26b-a4b-it"])
        store.applyImport(fracPreview)
        XCTAssertEqual(store.cap(for: "gemini-robotics-er-2-preview", tier: .free), ModelQuotaCap(maxRequests: 3, maxTokens: -1))
        XCTAssertEqual(store.cap(for: "gemma-4-26b-a4b-it", tier: .free), ModelQuotaCap(maxRequests: 3, maxTokens: 2_501))

        // 4. -latest aliases are ignored by import/export and never resurrected into quota rows via cooldowns or old usage
        let aliasMixJSON = """
        {
          "tiers": {
            "Pro": {
              "pg-gemini-flash-latest": { "maxRequests": 999, "maxTokens": 999999 },
              "pg-gemini-4-neon": { "maxRequests": 77, "maxTokens": 15000000 }
            }
          }
        }
        """
        let aliasPreview = try store.previewImport(jsonString: aliasMixJSON, knownModels: ["gemini-4-neon", "gemini-flash-latest"])
        XCTAssertEqual(aliasPreview.changes.map(\.upstreamModel), ["gemini-4-neon"])
        store.applyImport(aliasPreview)
        XCTAssertFalse(store.exportJSON(models: ["gemini-4-neon", "gemini-flash-latest"]).contains("latest"))

        var accStaleAliasCd = AccountProfile(id: UUID(), label: "旧别名冷却", session: sessionUltra)
        accStaleAliasCd.cooldowns["gemini-flash-latest"] = CooldownEntry(until: now.addingTimeInterval(3_600), reason: "日请求额度已用尽")
        let (aliasUsed, aliasUnused) = store.computeModelStats(
            models: ["gemini-flash-latest"],
            accounts: [accStaleAliasCd],
            usageByAccount: [accStaleAliasCd.id: ["gemini-pro-latest": ModelCycleUsage(calls: 5, tokens: 100)]],
            period: .current,
            scopedAccountID: nil,
            now: now
        )
        XCTAssertFalse((aliasUsed + aliasUnused).contains { $0.upstreamModel.hasSuffix("-latest") })
    }
}
