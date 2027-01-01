import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore

/// The words for what the core answers when it does not save a night, a nap or a workout. The core decides, and nothing was
/// written when one of these is shown.
enum GooseRecordWords {
    /// A save or a read that failed in the strap's store, or in one of two stores that nobody can tell apart from the error. It
    /// names no store, so it never says "dose journal" of a night, a workout or a meal.
    static let notTaken = "The store on this phone did not take it. Try again."
    static let notRead = "The store on this phone could not be read. Try again."

    /// Nil for an error that is not one of the core's two refusals.
    static func refusal(_ error: Error, zone: TimeZone) -> String? {
        if let refusal = error as? SleepWriteRefusal { return words(refusal, zone) }
        if let refusal = error as? WorkoutWriteRefusal { return words(refusal, zone) }
        return nil
    }

    /// Why these times cannot be saved, or what is asked about them. Nil when they can.
    static func window(_ answer: TimeWindowAnswer, zone: TimeZone) -> String? {
        switch answer {
        case .ok: nil
        case .endNotAfterStart: "The end has to be after the start."
        case .endsInFuture: "It would end in the future. Choose an earlier start or a shorter time."
        case .tooLong(let maxSeconds): "It can be at most \(maxSeconds / 3_600) hours long."
        case .overlapsSleep(let other):
            "\(other.kind == .nap ? "A nap" : "A night's sleep") is already saved from \(hours(other, zone))."
        case .askOverlap(let other): "Another workout is already saved from \(hours(other, zone))."
        }
    }

    static func hours(_ window: StoredWindow, _ zone: TimeZone) -> String {
        GooseFormatter.timeRange(start: Int64(window.start), end: Int64(window.end), zone: .timeZone(zone))
    }

    private static func words(_ refusal: SleepWriteRefusal, _ zone: TimeZone) -> String {
        switch refusal {
        case .window(let answer): window(answer, zone: zone) ?? "The times cannot be saved."
        case .sleepChanged: "This sleep has changed since the page was opened. Open the page again."
        case .outsideFragments: "The night is stored in parts, and these times would leave one of them out."
        case .originalUnreadable: "The night as it was first found cannot be read, so it was left as it is."
        case .stagesDoNotFill: "The stages do not cover the whole night."
        case .napHasNoStages: "A nap you added yourself can only be asleep or awake."
        case .nothingToUndo: "There is no edit to undo."
        case .notSaved: notTaken
        }
    }

    private static func words(_ refusal: WorkoutWriteRefusal, _ zone: TimeZone) -> String {
        switch refusal {
        case .askShort(let seconds): "It ran for only \(seconds) seconds."
        case .anotherRunning(let startTs):
            "Another workout is still running, since \(GooseFormatter.time(Int64(startTs), zone: .timeZone(zone))). Finish or discard it first."
        case .sameStart(let startTs):
            "A workout of this type already starts at \(GooseFormatter.time(Int64(startTs), zone: .timeZone(zone))). Change one of the two start times."
        case .alreadyEnded: "This workout was already finished or discarded."
        case .unreadable: "The running workout cannot be read. It can only be discarded."
        case .window(let answer): window(answer, zone: zone) ?? "The times cannot be saved."
        case .outOfRange(let field, let low, let high):
            "\(name(field)) has to be from \(GooseFormat.number(low) ?? "\(low)") to \(GooseFormat.number(high) ?? "\(high)")."
        case .workoutGone: "This workout is no longer stored."
        case .notSaved: notTaken
        }
    }

    /// `WorkoutWriteRefusal.outOfRange` names the field as the core's own.
    private static func name(_ field: String) -> String {
        switch field {
        case "strain": "Strain"
        case "rating": "The rating"
        case "avgHr": "The average heart rate"
        case "energyKcal": "The energy in kcal"
        case "distanceM": "The distance in metres"
        default: "The value"
        }
    }
}
