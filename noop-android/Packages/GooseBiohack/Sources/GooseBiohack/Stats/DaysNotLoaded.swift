/// The rest and sick days (`CoreRead.daysLeftOut`) could not be read, so nothing may be compared. It is not "no finding" and not
/// "not yet": a page tells it from both and says `GooseMissing.notLoaded`.
public struct DaysNotLoaded: Error, Equatable, Sendable, CustomStringConvertible {
    public init() {}
    public var description: String { GooseMissing.notLoaded.text }
}
