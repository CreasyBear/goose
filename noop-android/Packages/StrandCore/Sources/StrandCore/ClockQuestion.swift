import Foundation

/// What a person is asked before their strap's clock is set by more than an hour (`ClockAnswer.askFirst`, STRAP-053).
/// Both phones show these words, and the page adds the two times in its own format.
public struct ClockQuestion: Codable, Equatable, Sendable {
    public let title: String
    public let body: String
    public let setLabel: String
    public let keepLabel: String

    /// `differenceSec` as in `ClockAnswer`: above zero the strap is behind.
    public init(differenceSec: Int) {
        let minutes = abs(differenceSec) / 60
        // Whole days from two on: "49 h 3 min" is hard to picture.
        let apart = minutes < 2_880 ? String(localized: "\(minutes / 60) h \(minutes % 60) min")
                                    : String(localized: "\(minutes / 1_440) days")
        title = String(localized: "Set the strap's clock?")
        body = differenceSec > 0
            ? String(localized: "The strap's clock is \(apart) behind this phone. Goose has not changed it. Set it only if the phone shows the right time.")
            : String(localized: "The strap's clock is \(apart) ahead of this phone. Goose has not changed it. Set it only if the phone shows the right time.")
        setLabel = String(localized: "Set to phone time")
        keepLabel = String(localized: "Leave it")
    }
}
