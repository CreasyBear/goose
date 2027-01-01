// `twin/TwinStateReadout.kt`: the twin's one-line readout. Every `SM-25` state (`P0..P8`) and the four states the
// machine does not model (no data, calibrating, stale baseline, past day) has one calm sentence of at most 56
// characters and a spoken form for VoiceOver and TalkBack. Pure and deterministic: the same state and signals give
// the same two strings on both platforms, and neither string ever carries an enum name.

public struct TwinStateReadout: Sendable, Hashable {
    public static let maxLength = 56

    /// The compact line under the twin, for example `Calm baseline · HR 58 · Sleep 7h 42m`.
    public let text: String
    /// The same facts in full words, for example `Calm baseline. Heart rate 58 beats per minute. Sleep 7 hours 42 minutes.`
    public let accessibilityLabel: String

    /// The readings a readout may quote. A missing or implausible reading is left out, never guessed.
    public struct Signals: Sendable, Hashable {
        public var heartRateBpm: Int?
        public var restingHrBpm: Int?
        public var sleepMinutes: Double?
        public var workoutZone: Int?
        public var caffeineActiveMg: Double?
        public var caffeineAtBedtimeMg: Double?
        public var lastMealKcal: Int?
        public var sailingTacks: Int?
        public var inSleepWindow: Bool
        public var restModeActive: Bool

        public init(heartRateBpm: Int? = nil, restingHrBpm: Int? = nil, sleepMinutes: Double? = nil, workoutZone: Int? = nil,
                    caffeineActiveMg: Double? = nil, caffeineAtBedtimeMg: Double? = nil, lastMealKcal: Int? = nil,
                    sailingTacks: Int? = nil, inSleepWindow: Bool = false, restModeActive: Bool = false) {
            self.heartRateBpm = heartRateBpm
            self.restingHrBpm = restingHrBpm
            self.sleepMinutes = sleepMinutes
            self.workoutZone = workoutZone
            self.caffeineActiveMg = caffeineActiveMg
            self.caffeineAtBedtimeMg = caffeineAtBedtimeMg
            self.lastMealKcal = lastMealKcal
            self.sailingTacks = sailingTacks
            self.inSleepWindow = inSleepWindow
            self.restModeActive = restModeActive
        }

        public init(_ snap: GooseTwinSignalSnapshot) {
            self.init(heartRateBpm: snap.liveBpm, restingHrBpm: snap.restingHrBpm, sleepMinutes: snap.sleepMinutes,
                      workoutZone: snap.activeWorkoutZone, caffeineActiveMg: snap.caffeineActiveNowMg,
                      caffeineAtBedtimeMg: snap.caffeineAtBedtimeMg, lastMealKcal: snap.lastMealKcal,
                      sailingTacks: snap.sailingTackCountToday, inSleepWindow: snap.inSleepWindow,
                      restModeActive: snap.restModeActive)
        }
    }

    /// The line for a live `SM-25` state.
    public static func live(_ state: TwinStateId, _ signals: Signals = Signals()) -> TwinStateReadout {
        switch state {
        case .offWrist:
            compose(Phrase("Strap off wrist", "The strap is off the wrist"), [Phrase("No live reading")])
        case .z4Z5Sprint:
            compose(Phrase("Hard effort"), [heartRate(signals.heartRateBpm), zone(signals.workoutZone)])
        case .breathworkFloat:
            compose(Phrase("Breathwork"), [heartRate(signals.heartRateBpm)])
        case .sailingRegatta:
            compose(Phrase("Sailing"), [heartRate(signals.heartRateBpm), tacks(signals.sailingTacks)])
        case .batemanWiredEye:
            compose(Phrase("Caffeine near bedtime"),
                    [caffeine(signals.caffeineAtBedtimeMg, "at bed", "of caffeine at bedtime")
                        ?? caffeine(signals.caffeineActiveMg, "active", "of caffeine active")])
        case .sleepLoaf:
            compose(signals.inSleepWindow ? Phrase("Sleep window", "In the sleep window")
                        : signals.restModeActive ? Phrase("Rest mode") : Phrase("Low recovery"),
                    [heartRate(signals.heartRateBpm)])
        case .postMealPeckGulp:
            compose(Phrase("After a meal"), [kcal(signals.lastMealKcal), heartRate(signals.heartRateBpm)])
        case .caffeinePeak:
            compose(Phrase("Caffeine peak"),
                    [caffeine(signals.caffeineActiveMg, "active", "of caffeine active"), heartRate(signals.heartRateBpm)])
        case .idlePerch:
            compose(Phrase("Calm baseline"), [heartRate(signals.heartRateBpm), sleep(signals.sleepMinutes)])
        }
    }

    /// No night and no source yet.
    public static let day0Empty = compose(Phrase("No data yet"), [Phrase("Connect a source", "Connect a source to begin")])

    /// Recovery is withheld while the baseline seeds: `night` valid nights of the `target` it needs.
    public static func calibrating(night: Int, of target: Int) -> TwinStateReadout {
        let of = min(max(target, 1), maxCount)
        return compose(Phrase("Calibrating"), [Phrase("Night \(min(max(night, 0), of)) of \(of)")])
    }

    /// The baseline has had no valid night for `nightsSinceUpdate` nights.
    public static func stale(nightsSinceUpdate: Int) -> TwinStateReadout {
        let n = min(max(nightsSinceUpdate, 0), maxCount)
        return compose(Phrase("Baseline stale", "The baseline is stale"),
                       [Phrase("No valid night in \(n) nights", "No valid night in the last \(n) nights")])
    }

    /// A day that is over: its resting heart rate and sleep, never a live reading.
    public static func pastDay(_ signals: Signals = Signals()) -> TwinStateReadout {
        compose(Phrase("Past day"), [restingHr(signals.restingHrBpm), sleep(signals.sleepMinutes)])
    }

    /// The head, then each fact that still fits in `maxLength`; the first fact that does not fit ends the line, and the
    /// spoken form says exactly what the line shows.
    static func compose(_ head: Phrase, _ facts: [Phrase?]) -> TwinStateReadout {
        var text = head.text
        var spoken = head.spoken + "."
        for fact in facts {
            guard let fact else { continue }
            let next = text + separator + fact.text
            if next.utf16.count > maxLength { break }
            text = next
            spoken += " " + fact.spoken + "."
        }
        return TwinStateReadout(text: text, accessibilityLabel: spoken)
    }

    // MARK: Validation

    public enum Violation: String, Sendable, Hashable, CaseIterable {
        case empty = "EMPTY", tooLong = "TOO_LONG", illegalCharacter = "ILLEGAL_CHARACTER", snakeCase = "SNAKE_CASE",
             enumToken = "ENUM_TOKEN", bannedTerm = "BANNED_TERM", cheerleading = "CHEERLEADING"
    }

    /// Every rule a readout string breaks, in `Violation` order. `maxLength: nil` checks a spoken label, which has no
    /// length limit.
    package static func violations(in text: String, maxLength: Int? = TwinStateReadout.maxLength) -> [Violation] {
        let units = Array(text.utf16)
        let lower = units.map(asciiLower)
        var found: Set<Violation> = []
        if !units.contains(where: { $0 != space }) { found.insert(.empty) }
        if let maxLength, units.count > maxLength { found.insert(.tooLong) }
        if units.contains(where: { !isAllowed($0) && $0 != underscore && $0 != bang }) { found.insert(.illegalCharacter) }
        if units.contains(underscore) { found.insert(.snakeCase) }
        if enumNames.contains(where: { contains(lower, $0, wholeWord: false) })
            || spriteWords.contains(where: { contains(lower, $0, wholeWord: true) }) {
            found.insert(.enumToken)
        }
        if contains(units, strapCodename, wholeWord: true) || bannedTerms.contains(where: { contains(lower, $0, wholeWord: true) }) {
            found.insert(.bannedTerm)
        }
        if units.contains(bang) || cheerWords.contains(where: { contains(lower, $0, wholeWord: true) }) {
            found.insert(.cheerleading)
        }
        return Violation.allCases.filter(found.contains)
    }

    /// Both strings pass every rule.
    public var isValid: Bool {
        Self.violations(in: text).isEmpty && Self.violations(in: accessibilityLabel, maxLength: nil).isEmpty
    }

    // MARK: Phrases

    struct Phrase {
        let text: String
        let spoken: String
        init(_ text: String, _ spoken: String? = nil) {
            self.text = text
            self.spoken = spoken ?? text
        }
    }

    private static let separator = " · "
    private static let maxCount = 999

    private static func heartRate(_ bpm: Int?) -> Phrase? {
        guard let bpm, (20...300).contains(bpm) else { return nil }
        return Phrase("HR \(bpm)", "Heart rate \(bpm) beats per minute")
    }

    private static func restingHr(_ bpm: Int?) -> Phrase? {
        guard let bpm, (20...300).contains(bpm) else { return nil }
        return Phrase("Resting HR \(bpm)", "Resting heart rate \(bpm) beats per minute")
    }

    private static func sleep(_ minutes: Double?) -> Phrase? {
        guard let minutes, minutes.isFinite, minutes >= 0.5, minutes <= 2880 else { return nil }
        let total = Int(minutes.rounded())
        let h = total / 60, m = total % 60
        return Phrase("Sleep \(h)h \(m)m", "Sleep \(h) \(h == 1 ? "hour" : "hours") \(m) \(m == 1 ? "minute" : "minutes")")
    }

    private static func zone(_ zone: Int?) -> Phrase? {
        guard let zone, (1...5).contains(zone) else { return nil }
        return Phrase("Zone \(zone)")
    }

    private static func tacks(_ count: Int?) -> Phrase? {
        guard let count, (1...9999).contains(count) else { return nil }
        return Phrase("\(count) \(count == 1 ? "tack" : "tacks")")
    }

    private static func kcal(_ kcal: Int?) -> Phrase? {
        guard let kcal, (1...99_999).contains(kcal) else { return nil }
        return Phrase("\(kcal) kcal", "\(kcal) kilocalories")
    }

    private static func caffeine(_ mg: Double?, _ suffix: String, _ spokenSuffix: String) -> Phrase? {
        guard let mg, mg.isFinite, mg >= 0.5, mg <= 9999 else { return nil }
        let rounded = Int(mg.rounded())
        return Phrase("\(rounded) mg \(suffix)", "\(rounded) \(rounded == 1 ? "milligram" : "milligrams") \(spokenSuffix)")
    }

    // MARK: Scanning (UTF-16 units and ASCII-only case folding, so Kotlin's `String` scans identically)

    private static let space: UInt16 = 0x20, bang: UInt16 = 0x21, underscore: UInt16 = 0x5F, middleDot: UInt16 = 0xB7
    private static let punctuation = Array("&%.,:'/+-".utf16)

    /// The strap's codename, banned as an upper-case word; lower-case `mg` is milligrams and is allowed.
    private static let strapCodename = Array("MG".utf16)
    private static let bannedTerms = ["chrono", "last caf", "due right now", "spacetime seam", "micro oscilloscope"].map { Array($0.utf16) }
    private static let enumNames = TwinStateId.allCases.map { state in
        Array(state.rawValue.utf16).filter { $0 != underscore }.map(asciiLower)
    }
    private static let spriteWords = ["bateman", "wired eye", "loaf", "peck", "gulp", "perch", "regatta", "float", "honk",
                                      "waddle", "signpost", "z4", "z5"].map { Array($0.utf16) }
    private static let cheerWords = ["great", "awesome", "amazing", "nice", "well done", "good job", "keep it up", "keep going",
                                     "you got this", "crushing", "crushed", "nailed", "congrats", "congratulations", "proud",
                                     "yay", "woohoo", "tip"].map { Array($0.utf16) }

    private static func asciiLower(_ unit: UInt16) -> UInt16 { (65...90).contains(unit) ? unit + 32 : unit }

    private static func isAlphanumeric(_ unit: UInt16) -> Bool {
        (48...57).contains(unit) || (65...90).contains(unit) || (97...122).contains(unit)
    }

    private static func isAllowed(_ unit: UInt16) -> Bool {
        isAlphanumeric(unit) || unit == space || unit == middleDot || punctuation.contains(unit)
    }

    private static func contains(_ haystack: [UInt16], _ needle: [UInt16], wholeWord: Bool) -> Bool {
        guard !needle.isEmpty, haystack.count >= needle.count else { return false }
        for start in 0...(haystack.count - needle.count) {
            guard haystack[start..<(start + needle.count)].elementsEqual(needle) else { continue }
            if !wholeWord { return true }
            let end = start + needle.count
            let openBefore = start == 0 || !isAlphanumeric(haystack[start - 1])
            let openAfter = end == haystack.count || !isAlphanumeric(haystack[end])
            if openBefore && openAfter { return true }
        }
        return false
    }
}
