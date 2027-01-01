import Foundation
import StrandAnalytics
import WhoopStore

/// The one answer to how much sleep tonight needs, for every page, widget and reminder on both phones.
public enum CoreTonightNeed {
    /// The base is tonight's own: worked out by the scorer's rule from the nights before tonight, last night included. The
    /// debt comes from `CoreSleepDebt` and the naps from `CoreRead`. Throws when the store cannot be read.
    public static func read(reader: StoreReader, now: Date = Date()) async throws -> TonightNeed {
        let nowTs = Int(now.timeIntervalSince1970)
        let lookback = AnalyticsEngine.Rest.needWindowDays

        let today = LogicalDay.key(now)
        let tonight = CivilDate(iso: today)?.addingDays(1)?.iso ?? today
        let rawIds = reader.sourceIDs(for: .raw).map(\.value)
        let computedIds = reader.sourceIDs(for: .computed).map(\.value)
        let deleted = try await reader.store.withSleepUndoRead { ctx in
            try SleepAnalysisInputs.sleepDismissals(ctx: ctx, deviceIds: rawIds).map { $0.start..<$0.end }
        }
        let nights = try await DailyAnalysis.computeHabitualSleep(
            store: reader.store, deviceIds: rawIds + computedIds,
            windowStart: nowTs, windowEnd: nowTs, finishedBefore: nowTs, offsetSec: HostTimeZone.offsetSec(forEpoch: nowTs),
            nightsLookbackDays: lookback, dismissedSleep: deleted).nights
        let age = CoreAnalysis.loadLastProfile(from: reader.store).age
        let base = AnalyticsEngine.Rest.inputs(forDay: tonight, nights: nights, age: age > 0 ? age : nil).needHours * 60

        let ledger = try await CoreSleepDebt.readChecked(reader: reader, now: now)
        // From 04:00, when the day begins.
        let dayStart = GooseDay(of: now).span?.lowerBound ?? nowTs
        let naps = try await CoreRead.napsChecked(from: dayStart, to: nowTs, reader: reader)

        return TonightNeed.resolve(
            baseMinutes: base, baseIsDefault: nights.count < AnalyticsEngine.Rest.minNeedNights,
            debtMinutes: ledger.balanceMin.map { max(0, -$0) },
            napMinutes: naps.reduce(0) { $0 + $1.countedMinutes }, nights: ledger.nightCount)
    }
}
