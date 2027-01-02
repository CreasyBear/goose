#if canImport(AppIntents) && os(iOS) && !targetEnvironment(macCatalyst)
import ActivityKit
import AppIntents

/// The Live Activity's Log button is `TakeDoseIntent` itself (arch §4.4: one implementation, `GooseWidgetActionRunner`).
/// A `LiveActivityIntent` runs in the app's process, so this file and `Intents/` are in the app target too (`GooseiOS.yml`).
extension TakeDoseIntent: LiveActivityIntent {}

extension GooseDoseActivityAttributes {
    /// Says on the activity why Log stored nothing. The app makes its card anew when it runs. Until then the card that was tapped is still
    /// there, and it has no Log any more when it is out of date: a second tap could store nothing either.
    static func say(_ notice: GooseTakeNotice, on card: String) async {
        for activity in Activity<GooseDoseActivityAttributes>.activities where activity.content.state.dueCard == card {
            var state = activity.content.state
            state.notice = notice.text
            if notice != .notRead { (state.scheduleId, state.dayIso, state.dueCard) = (nil, nil, nil) }
            guard state.isWithinPayloadBudget, state.belongsTo(.group), GooseDosePrefs.mayShowNames else { continue }
            await activity.update(ActivityContent(state: state, staleDate: state.curveEnd))
        }
    }
}
#endif
