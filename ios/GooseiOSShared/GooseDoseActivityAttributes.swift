import Foundation
#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
import ActivityKit
#endif

/// Live Activity attributes for one dose's on-board curve, shared by the app (which starts and updates the
/// activity) and `GooseiOSWidgets` (which renders it). Same shape as upstream `NOOPActivityAttributes`
/// (`up:StrandiOSShared/LiveActivityAttributes.swift`): `Codable` `ContentState`, and every field added after
/// the first release is OPTIONAL with a nil default so an activity started by an older build still decodes.
///
/// ActivityKit is iOS-only: Mac Catalyst ships the module but marks every type unavailable, hence the Catalyst exclusion
/// on top of `os(iOS)`. Built by `GooseDoseLiveActivityBuilder`; with names hidden (the default) `compoundId` is empty,
/// `colorSlot` 0 and `doseLabel` "Scheduled dose".
public struct GooseDoseActivityAttributes: Codable, Hashable, Sendable {
    /// Encoded `ContentState` ceiling (ActivityKit allows 4 KB; Goose keeps a 4x margin). Checked by `GooseiOSTests`,
    /// fitted by `GooseDoseLiveActivityBuilder.fitted`, and checked again by the ActivityKit driver before every request
    /// and update.
    public static let maxContentStateBytes = 1024
    /// Points in `onBoardCurve`.
    public static let curvePoints = 48

    public struct ContentState: Codable, Hashable, Sendable {
        /// On-board amount, `curvePoints` samples from `curveStart` to `curveEnd`, normalised to 0...65535.
        public var onBoardCurve: [UInt16]
        /// An activity issued before generation tracking belongs to the original store.
        public var sourceGeneration: Int64?

        public var curveStart: Date
        public var curveEnd: Date
        public var nextWindowStart: Date?
        public var nextWindowEnd: Date?
        /// The takeable dose's `GooseDosePrefs.scheduleToken` (never the schedule id), for the Log button.
        public var scheduleId: String?
        public var dayIso: String?
        /// The takeable dose itself: its name and amount for the card to print beside Log, and the name that Log hands back
        /// (`WidgetProjection.takeCard`), so that it stores this dose or none. Both are nil while names are hidden, and then there is no Log.
        public var dueLabel: String?
        public var dueCard: String?
        /// Why the last tap on Log stored nothing (`GooseTakeNotice.text`).
        public var notice: String?
        /// The curve's 65535 point in `unitSymbol` units.
        public var peakCanonical: Double
        public var unitSymbol: String
        /// The curve stops while the compound is still in the body, because it is only followed for three days. Its end is then no moment
        /// at which anything is cleared.
        public var isCut: Bool?

        public init(onBoardCurve: [UInt16], curveStart: Date, curveEnd: Date,
                    nextWindowStart: Date? = nil, nextWindowEnd: Date? = nil,
                    scheduleId: String? = nil, dayIso: String? = nil, dueLabel: String? = nil, dueCard: String? = nil, notice: String? = nil,
                    peakCanonical: Double, unitSymbol: String, isCut: Bool? = nil) {
            self.onBoardCurve = onBoardCurve
            self.curveStart = curveStart
            self.curveEnd = curveEnd
            self.nextWindowStart = nextWindowStart
            self.nextWindowEnd = nextWindowEnd
            self.scheduleId = scheduleId
            self.dayIso = dayIso
            self.dueLabel = dueLabel
            self.dueCard = dueCard
            self.notice = notice
            self.peakCanonical = peakCanonical
            self.unitSymbol = unitSymbol
            self.isCut = isCut
        }

        func belongsTo(_ prefs: GooseDosePrefs?) -> Bool {
            guard let generation = prefs?.externalGeneration else { return false }
            return (sourceGeneration ?? 0) == generation
        }

        /// True when the JSON ActivityKit will carry fits `maxContentStateBytes`.
        public var isWithinPayloadBudget: Bool {
            onBoardCurve.count == GooseDoseActivityAttributes.curvePoints &&
                ((try? JSONEncoder().encode(self))?.count ?? .max) <= GooseDoseActivityAttributes.maxContentStateBytes
        }
    }

    public var compoundId: String
    /// FNV colour slot from `spec/design-tokens.json`, so the widget needs no catalog. Nil for a compound that has no place
    /// yet: it is drawn neutral, never in another compound's colour.
    public var colorSlot: Int?
    public var doseLabel: String

    public init(compoundId: String, colorSlot: Int?, doseLabel: String) {
        self.compoundId = compoundId
        self.colorSlot = colorSlot
        self.doseLabel = doseLabel
    }
}

#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
extension GooseDoseActivityAttributes: ActivityAttributes {
    static func removeNamedActivities() async {
        for activity in Activity<Self>.activities where !activity.attributes.compoundId.isEmpty {
            await activity.end(nil, dismissalPolicy: .immediate)
        }
    }

    /// A cold intent may finish before the app has installed its Darwin observer.
    /// Retire the exact button immediately. A subsequent projection supplies the new curve.
    static func retireLog(on card: String) async {
        for activity in Activity<Self>.activities where activity.content.state.dueCard == card {
            var state = activity.content.state
            state.scheduleId = nil
            state.dayIso = nil
            state.dueLabel = nil
            state.dueCard = nil
            state.notice = nil
            state.nextWindowStart = nil
            state.nextWindowEnd = nil
            guard state.isWithinPayloadBudget, state.belongsTo(.group), GooseDosePrefs.mayShowNames else { continue }
            await activity.update(ActivityContent(state: state, staleDate: state.curveEnd))
        }
    }
}
#endif
