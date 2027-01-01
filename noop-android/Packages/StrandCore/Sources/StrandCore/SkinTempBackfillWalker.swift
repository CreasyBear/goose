import Foundation
import StrandAnalytics
import WhoopStore
import WhoopProtocol

/// #1853: the walker that backfills `skinTempC` for nights the 21-night `analyzeRecent` rescore
/// window never reaches.
package actor SkinTempBackfillWalker {
    package struct FilledNight: Sendable {
        package let day: String
        package let skinTempC: Double
    }

    package struct DeclinedNight: Sendable {
        package let day: String
        package let reason: String
    }

    package struct PassResult: Sendable {
        package let filled: [FilledNight]
        package let declined: [DeclinedNight]
        package let noRawData: [String]
        package let moreRemaining: Bool
    }

    private let store: WhoopStore
    private let computedId: String

    package init(store: WhoopStore) {
        self.store = store
        self.computedId = StoreReader.resolveSourceIDs(
            for: .computed,
            activeDeviceId: MetricResolver.whoopSource,
            registeredWhoopIds: []
        ).first?.value ?? "my-whoop-noop"
    }

    package func runPage(page: Int, pageSize: Int = 50,
                        windowAnchorRaw: Double?,
                        tzOffsetSeconds: Int) async -> PassResult {
        let candidates = await candidateNights()
        let pageCandidates = SkinTempBackfill.page(candidates, page: page, pageSize: pageSize)
        if pageCandidates.isEmpty {
            return PassResult(filled: [], declined: [], noRawData: [], moreRemaining: false)
        }

        let registry = store.deviceRegistry
        let regDevices = (try? registry.all()) ?? []
        let wearer = StoreReader.wearer(of: (try? registry.activeDeviceId()) ?? MetricResolver.whoopSource, in: store)
        let activeId = wearer.sourceIDs(for: .raw).first?.value ?? MetricResolver.whoopSource
        let fallbackId = wearer.sourceIDs(for: .imported).last?.value ?? MetricResolver.whoopSource

        var filled: [FilledNight] = []
        var declined: [DeclinedNight] = []
        var noRawData: [String] = []

        for candidate in pageCandidates {
            let owner = await DailyAnalysis.resolveDayOwner(
                day: candidate.day, from: candidate.from, to: candidate.to,
                store: store, devices: regDevices, activeId: activeId,
                registry: registry, fallbackDeviceId: fallbackId)

            let family = DailyAnalysis.skinTempFamily(forOwner: owner, devices: regDevices)
            let tolerance = DailyAnalysis.skinTempWornToleranceSec(forOwner: owner, devices: regDevices)

            let skin = (try? await store.skinTempSamples(
                deviceId: owner, from: candidate.from, to: candidate.to,
                limit: StreamReadCap.skin)) ?? []
            if skin.isEmpty {
                noRawData.append(candidate.day)
                continue
            }
            let hr = (try? await store.hrSamples(
                deviceId: owner, from: candidate.from, to: candidate.to,
                limit: StreamReadCap.hr)) ?? []
            let persisted = (try? await store.sleepSessions(
                deviceId: owner, from: candidate.from, to: candidate.to,
                limit: 4000)) ?? []
            let sessions = persisted.compactMap { AnalyticsEngine.sleepSession(fromProvided: $0) }

            let dayStart = Self.localMidnightUnix(forDay: candidate.day, tzOffsetSeconds: tzOffsetSeconds)

            let result = SkinTempBackfill.computeNight(
                candidate: candidate,
                sessions: sessions,
                hr: hr,
                skinTemp: skin,
                family: family,
                windowAnchorRaw: windowAnchorRaw,
                dayStart: dayStart,
                wornToleranceSec: tolerance)

            if let abs = result.skinTempC {
                _ = try? await store.fillSkinTempC(deviceId: computedId, day: candidate.day, skinTempC: abs)
                filled.append(FilledNight(day: candidate.day, skinTempC: abs))
            } else {
                declined.append(DeclinedNight(day: candidate.day, reason: result.declineReason ?? "unknown"))
            }
        }

        let moreRemaining = pageCandidates.count == pageSize
        return PassResult(filled: filled, declined: declined, noRawData: noRawData,
                          moreRemaining: moreRemaining)
    }

    private func candidateNights() async -> [SkinTempBackfill.NightCandidate] {
        let rows = (try? await store.dailyMetrics(
            deviceId: computedId, from: "0000-01-01", to: "9999-12-31")) ?? []
        let fingerprints = (try? await store.dayScanFingerprints(
            deviceId: computedId, from: "0000-01-01", to: "9999-12-31")) ?? [:]
        let now = Int(Date().timeIntervalSince1970)
        return rows
            .filter { $0.skinTempDevC != nil && $0.skinTempC == nil }
            .sorted { $0.day < $1.day }
            .compactMap { row in
                let recordedTz = DailyAnalysis.recordedTzOffset(
                    fromSemanticSignature: fingerprints[row.day]?.semanticSignature)
                guard let dayBounds = DailyAnalysis.civilDayBounds(forDayKey: row.day, offsetSec: recordedTz) else {
                    return nil
                }
                let from = dayBounds.lowerBound - StreamReadCap.lookbackSeconds
                let exclusiveEnd = min(dayBounds.upperBound, now)
                let to = max(from, exclusiveEnd - 1)
                return SkinTempBackfill.NightCandidate(day: row.day, from: from, to: to,
                                                       owner: MetricResolver.whoopSource)
            }
    }

    package static func localMidnightUnix(forDay day: String, tzOffsetSeconds: Int) -> Int {
        let parts = day.split(separator: "-")
        guard parts.count == 3,
              let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]) else { return 0 }
        var comps = DateComponents()
        comps.year = y; comps.month = m; comps.day = d
        comps.hour = 0; comps.minute = 0; comps.second = 0
        comps.timeZone = TimeZone(identifier: "UTC")
        let utcMidnight = Calendar(identifier: .gregorian).date(from: comps) ?? Date()
        return Int(utcMidnight.timeIntervalSince1970) - tzOffsetSeconds
    }

    package struct BackfillResult: Sendable {
        package let filled: [FilledNight]
        package let declined: [DeclinedNight]
        package let noRawData: [String]
        package let windowAnchorRaw: Double?
        package let reachedEnd: Bool
        package var filledCount: Int { filled.count }
        package var declinedCount: Int { declined.count }
        package var noRawDataCount: Int { noRawData.count }

        package var summary: String {
            let anchorNote = windowAnchorRaw != nil ? "anchor from current window"
                                                    : "no 4.0 anchor (5/MG or too few worn samples)"
            let endNote = reachedEnd ? "reached end" : "hit page budget"
            return "skin-temp backfill (#1853): filled \(filledCount), " +
                   "declined \(declinedCount), no raw data \(noRawDataCount) " +
                   "(\(anchorNote), \(endNote))"
        }
    }

    package func runBackfill(maxDays: Int = 21, maxPages: Int = 10) async -> BackfillResult {
        let now = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: now)
        let nowLocalMidnight = Self.localMidnightUnix(
            forDay: Self.dayKey(now: now, tzOffsetSeconds: tzOffset), tzOffsetSeconds: tzOffset)
        let scanFrom = nowLocalMidnight - (maxDays - 1) * 86_400 - StreamReadCap.lookbackSeconds
        let scanTo = nowLocalMidnight + 18 * 3_600
        let registry = store.deviceRegistry
        let wearer = StoreReader.wearer(of: (try? registry.activeDeviceId()) ?? MetricResolver.whoopSource, in: store)
        let activeId = wearer.sourceIDs(for: .raw).first?.value ?? MetricResolver.whoopSource
        let regDevices = (try? registry.all()) ?? []
        let family = DailyAnalysis.skinTempFamily(forOwner: activeId, devices: regDevices)
        let windowAnchorRaw: Double?
        if family == .whoop4 {
            let windowSkin = (try? await store.skinTempSamples(
                deviceId: activeId, from: scanFrom, to: scanTo,
                limit: StreamReadCap.skin)) ?? []
            windowAnchorRaw = Whoop4SkinTemp.deviceAnchorRaw(windowSkin.map { $0.raw })
        } else {
            windowAnchorRaw = nil
        }
        var filled: [FilledNight] = []
        var declined: [DeclinedNight] = []
        var noRawData: [String] = []
        var reachedEnd = false
        for page in 0..<maxPages {
            let r = await runPage(page: page, windowAnchorRaw: windowAnchorRaw,
                                  tzOffsetSeconds: tzOffset)
            filled.append(contentsOf: r.filled)
            declined.append(contentsOf: r.declined)
            noRawData.append(contentsOf: r.noRawData)
            if !r.moreRemaining {
                reachedEnd = true
                break
            }
        }
        return BackfillResult(filled: filled, declined: declined, noRawData: noRawData,
                              windowAnchorRaw: windowAnchorRaw, reachedEnd: reachedEnd)
    }

    private static func dayKey(now: Int, tzOffsetSeconds: Int) -> String {
        let comps = Calendar(identifier: .gregorian).dateComponents(
            [.year, .month, .day], from: Date(timeIntervalSince1970: TimeInterval(now + tzOffsetSeconds)))
        let y = comps.year ?? 0, m = comps.month ?? 0, d = comps.day ?? 0
        return String(format: "%04d-%02d-%02d", y, m, d)
    }
}
