import Foundation
import StrandAnalytics
import WhoopStore

public enum CoreBody {
    public struct Reading: Encodable, Sendable {
        public var day: String; public var value: Double; public var source: String; public var id: String?
        public var takenAt: Int? = nil
    }
    public struct Site: Encodable, Sendable { public var key: String; public var label: String; public var current: Double?; public var change: Double?; public var guidance: String? }
    public struct Change: Encodable, Sendable {
        public var key: String; public var label: String; public var fromDay: String; public var deltaCm: Double
        public var fromValue: Double = 0; public var toValue: Double = 0; public var exceedsTypicalStep = false
    }
    public struct Output: Encodable, Sendable {
        public var today: String
        public var weight: [Reading]
        public var weighIns: [Reading]
        public var bodyFat: [Reading]
        public var leanMass: [Reading]
        public var height: Reading?
        public var measured: [Site]
        public var unmeasured: [Site]
        public var changes: [Change]
        public var lostCm: Double?
        public var gainedCm: Double?
        public var siteSeries: [String: [Reading]] = [:]
        public var growingSites = 0
        public var shrinkingSites = 0
        public var comparedSites = 0
        public var navyErrorBand = NavyBodyFat.errorBandPercentagePoints
        public var weightChangeKg: Double?
        /// The weigh-ins that each side of `weightChangeKg` rests on. With fewer than `weighInsNeeded` on one there is no change.
        public var weighInsBefore = 0, weighInsNow = 0
        public var weighInsNeeded = MeanStretch.readingsByHand
        public var navyEstimate: Double?
        public var navyMissing: [String]
        /// Set when the weigh-ins could not be read. The figures are then not empty, but unknown.
        public var error: String? = nil
    }

    public static func snapshot(reader: StoreReader, days: Int, comparisonDays: Int, equation: NavyEquation?, now: Date = Date()) async -> Output {
        let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: days)
        let today = StoreReader.localDayKey(now)
        let from = StoreReader.localDayKey(now.addingTimeInterval(-Double(comparisonDays) * 86_400))
        func readings(_ key: String) -> [Reading] {
            metrics.series(key).map { Reading(day: $0.day, value: $0.value, source: $0.source, id: $0.id, takenAt: $0.takenAt) }
        }
        func site(_ key: String) -> Site {
            Site(key: key, label: BodyPreparation.label(key), current: metrics.asOf(key, day: today)?.value,
                 change: BodyPreparation.siteChange(metrics, key), guidance: BodyPreparation.guidance(key))
        }
        let changes = BodyPreparation.circumferenceChanges(metrics, from: from, to: today)
        let total = changes.isEmpty ? nil : CircumferenceProgress.total(changes)
        let weight = BodyPreparation.weightChange(metrics, from: from, to: today)
        // Every weigh-in of the days that were asked for, and at least the newest thirty.
        let since = StoreReader.localDayKey(now.addingTimeInterval(-Double(days) * 86_400))
        let taken = (try? await reader.store.bodyWeights(deviceId: WhoopStore.noopWeightSourceId))?.sorted { $0.takenAt > $1.takenAt }
        let weighIns = (taken ?? []).enumerated().filter { $0.offset < 30 || $0.element.day >= since }.map(\.element)
        return Output(
            today: today, weight: readings(WhoopStore.bodyWeightMetricKey),
            weighIns: weighIns.map { Reading(day: $0.day, value: $0.weightKg, source: $0.source, id: $0.id, takenAt: $0.takenAt) },
            bodyFat: readings("body_fat"),
            leanMass: readings("lean_mass"),
            height: metrics.asOf("height", day: today).map { Reading(day: $0.day, value: $0.value, source: $0.source, id: $0.id) },
            measured: BodyPreparation.measuredSites(metrics).map(site),
            unmeasured: (["height"] + BodyPreparation.unmeasuredSites(metrics)).filter { $0 != "height" || metrics.asOf("height", day: today) == nil }.map(site),
            changes: changes.map { Change(key: $0.key, label: BodyPreparation.label($0.key), fromDay: $0.fromDay, deltaCm: $0.deltaCm,
                                          fromValue: $0.fromValue, toValue: $0.toValue, exceedsTypicalStep: $0.exceedsTypicalStep) },
            lostCm: total?.lostCm, gainedCm: total?.gainedCm,
            siteSeries: Dictionary(uniqueKeysWithValues: BodyPreparation.measuredSites(metrics).map { ($0, readings($0)) }),
            growingSites: total?.growingSites ?? 0, shrinkingSites: total?.shrinkingSites ?? 0,
            comparedSites: total?.comparedSites ?? 0,
            weightChangeKg: weight.kg, weighInsBefore: weight.before, weighInsNow: weight.now,
            navyEstimate: equation.flatMap { BodyPreparation.navyEstimate(metrics, today: today, equation: $0) },
            navyMissing: equation.map { BodyPreparation.navyMissingSites(metrics, today: today, equation: $0).map(BodyPreparation.label) } ?? [],
            error: taken == nil ? "storeFailed" : nil)
    }

    /// The rows for one measurement session, in Room's column shape, for the host to write through its lane.
    public static func rows(values: [String: Double], deviceId: String, takenAt: Date, note: String?) -> [LabMarkerRow] {
        BodyPreparation.measurementRows(values, deviceId: deviceId, takenAt: takenAt, source: "manual", note: note)
    }

    /// A weigh-in on NOOP's own weight lane, as Apple's `logWeight` writes it; the store re-projects the day.
    public static func logWeight(store: WhoopStore, kg: Double, at: Date, note: String?) async -> Bool {
        await weighIn(store: store, kg: kg, at: at, note: note, source: "manual") != nil
    }

    /// The stored row of a weigh-in on NOOP's own weight lane, or nil when it was not written. `source` is the row's
    /// token (`WeightSource.storageToken` for the coach's).
    public static func weighIn(store: WhoopStore, kg: Double, at: Date, note: String?, source: String) async -> BodyWeightRow? {
        guard kg > 0, kg.isFinite else { return nil }
        let row = BodyWeightRow(id: UUID().uuidString, deviceId: WhoopStore.noopWeightSourceId,
                                day: StoreReader.localDayKey(at), takenAt: Int(at.timeIntervalSince1970), weightKg: kg,
                                source: source, note: note?.isEmpty == true ? nil : note)
        return (try? await store.upsertBodyWeights([row])) != nil ? row : nil
    }

    /// Deletes a weigh-in NOOP owns; false for an unknown id.
    public static func deleteWeight(store: WhoopStore, id: String) async -> Bool {
        (try? await store.deleteBodyWeight(id: id)) ?? false
    }
}
