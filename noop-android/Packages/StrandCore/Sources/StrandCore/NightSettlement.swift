import Foundation
import StrandAnalytics
import WhoopStore

/// How far last night's recording can be trusted. Worked out in one place, for the day a screen reads (`CoreRead.day`), for
/// the reason a day has no score (`CoreRead.chargeProvenance`) and for the reason a scoring pass stores, so they agree.
package struct NightSettlement: Equatable, Sendable {
    package let verdict: SleepWindowSettledness.Verdict
    /// Worth a note beside the score: the wake sits well before this wearer's habit. It never holds the score back.
    package let wakeMayBeEarly: Bool

    /// False only while the night is provably cut short by an unfinished sync.
    package var isSettled: Bool { verdict.isSettled }

    /// Judges the night that ended last, `night`, at `nowTs`. `fallbackOwner` owns a session that carries no device id.
    /// Throws when the readings after the night could not be read: that says nothing about the night.
    static func judge(_ night: CachedSleepSession, reader: StoreReader, store: WhoopStore, nowTs: Int,
                      fallbackOwner: String? = nil) async throws -> NightSettlement {
        let offsetSec = HostTimeZone.offsetSec(forEpoch: night.endTs)
        let blocks = try await reader.sleepHistoryBlocksChecked(from: nowTs - 60 * 86_400, to: nowTs, offsetSec: offsetSec)
        let habitualWake = SleepStageTotals.habitualWakeSec(blocks, offsetSec: offsetSec)
        let wakeConfirmed = SleepNightOverrides.confirmed(night, store: store, fallbackOwner: fallbackOwner)
        let verdict = SleepWindowSettledness.verdict(
            sessionEndTs: night.endTs, lastHrSampleTs: try await reader.unionLatestHRSampleTsChecked(), nowTs: nowTs,
            habitualWakeSec: habitualWake, offsetSec: offsetSec, wakeConfirmed: wakeConfirmed)
        // A night still arriving looks early because it is cut short, so there is nothing to ask about yet.
        let mayBeEarly = verdict.isSettled && SleepWindowSettledness.wakeMayBeEarly(
            sessionEndTs: night.endTs, habitualWakeSec: habitualWake, offsetSec: offsetSec, wakeConfirmed: wakeConfirmed)
        return NightSettlement(verdict: verdict, wakeMayBeEarly: mayBeEarly)
    }
}
