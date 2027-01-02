/// How much has to be measured inside one night, one workout or one day before it has a figure. `MeanStretch` says the same of a
/// mean over days. Whoever makes such a figure from readings asks this and has no number of its own.
///
/// | What | Counted in | A figure needs |
/// | --- | --- | --- |
/// | A night: HRV, SDNN, resting heart rate | five-minute windows, each with 20 clean beats or 5 heart rate readings | 5 |
/// | A workout or a nap: average, peak, zones | its minutes with a reading | 70 % of them |
/// | An hour of the day | its minutes with a reading | 20 |
/// | A day: the mean of its hours | such hours | 4 |
/// | A night that was imported, or that a watch or a ring measured | nothing: nobody counted, and no count is not zero | keeps the figure it came with |
///
/// So this is asked only where readings become a figure (`SleepStager.nightFigures` and `AnalyticsEngine.analyzeDay` for a night), and
/// never of a figure that is already there. Strain has a rule of its own (`StrainScorer.minReadings`).
public enum MeasuredEnough {
    package static let nightWindows = 5
    package static let windowMinutes = 5
    /// The heart rate readings that make a five-minute window. For HRV and SDNN it is `HRVAnalyzer.minBeats` clean beats.
    static let windowReadings = 5
    static let sessionShare = 0.70
    package static let hourMinutes = 20
    package static let dayHours = 4

    /// The figures of a night's windows, or none when there are too few of them.
    static func ofNight(_ windows: [Double]) -> [Double] { windows.count >= nightWindows ? windows : [] }

    /// Whether the minutes with a reading say enough of a workout or a nap.
    package static func ofSession(covered: Int, possible: Int) -> Bool {
        covered > 0 && Double(covered) >= sessionShare * Double(possible)
    }

    /// The same share as a page says it: a whole percentage, and never rounded up to one that would be enough.
    package static func percent(covered: Int, possible: Int) -> Int { possible > 0 ? min(100, covered * 100 / possible) : 0 }
    package static let sessionPercent = Int((sessionShare * 100).rounded())

    package static func ofHour(minutes: Int) -> Bool { minutes >= hourMinutes }

    /// The figures of a day's hours, or none when there are too few of them.
    static func ofDay(_ hours: [Double]) -> [Double] { hours.count >= dayHours ? hours : [] }

    static func mean(_ values: [Double]) -> Double? { values.isEmpty ? nil : values.reduce(0, +) / Double(values.count) }

    /// Why a night has no HRV, from the windows that were counted in it. With enough of them only the double count is left.
    package static func whyNoHRV(windows: Int?) -> MissingFigure {
        guard let windows else { return .noReadings }
        return windows < nightWindows ? .tooFewCleanBeats : .beatsCountedTwice
    }

    /// Why a session has no average, from the share of its minutes with a reading. Nil when there is enough for one, so it is
    /// still to be worked out.
    package static func whyNoAverage(percent: Int) -> MissingFigure? {
        percent <= 0 ? .noReadings : percent < sessionPercent ? .tooLittleOfTheSession : nil
    }

    package static func whyNoRestingHeartRate(windows: Int?) -> MissingFigure { windows == nil ? .noReadings : .tooFewReadings }
}

/// Why a figure is missing. The page words it.
public enum MissingFigure: String, Codable, Equatable, Sendable {
    /// Nothing was read that could make one.
    case noReadings = "no_readings"
    /// HRV: under five windows of the night have enough clean heartbeats.
    case tooFewCleanBeats = "too_few_clean_beats"
    /// Resting heart rate: under five windows of the night have enough readings.
    case tooFewReadings = "too_few_readings"
    /// HRV: the strap sent the night's beats more than once, so the time between them means nothing.
    case beatsCountedTwice = "beats_counted_twice"
    /// Average, peak and zones: the heart rate covers under 70 % of the workout or the nap.
    case tooLittleOfTheSession = "too_little_of_the_session"
    /// The mean of a day: under four of its hours have readings in twenty minutes.
    case tooFewHours = "too_few_hours"
}

/// How many five-minute windows of a night had enough readings in them. Nil where nobody counted: the figure came with an import or
/// from a watch or a ring, or the strap read nothing.
public struct NightReadings: Equatable, Sendable {
    package var heartRateWindows: Int?
    package var hrvWindows: Int?

    public static let notCounted = NightReadings(heartRateWindows: nil, hrvWindows: nil)

    public init(heartRateWindows: Int?, hrvWindows: Int?) {
        self.heartRateWindows = heartRateWindows; self.hrvWindows = hrvWindows
    }

    /// Whether other nights may be compared with this one. A night that was counted and has too little of either is in none of the
    /// baselines, also not with the figures it does have. One that nobody counted is.
    package var isUsual: Bool {
        [heartRateWindows, hrvWindows].allSatisfy { $0.map { $0 >= MeasuredEnough.nightWindows } ?? true }
    }
}

/// Where the counts of a scored night are stored, beside its other daily series. No entry means that nobody counted: the night was
/// imported, or it was scored before Goose counted.
package enum NightReadingKeys {
    package static let hrvWindows = "hrv_windows"
    package static let heartRateWindows = "rhr_windows"
    package static let all = [hrvWindows, heartRateWindows]
}
