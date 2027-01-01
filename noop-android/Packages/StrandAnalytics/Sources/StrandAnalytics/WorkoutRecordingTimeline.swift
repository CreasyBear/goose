import Foundation
import WhoopProtocol
import WhoopStore

/// Prospective recording evidence, independent of scoring and platform location services.
/// All times are active workout seconds supplied by the caller; pauses never lengthen a section.
public struct WorkoutRecordingTimeline: Codable, Equatable, Sendable {
    public struct Pause: Codable, Equatable, Sendable {
        public let startUnixSeconds: Double
        package var endUnixSeconds: Double?
    }
    public struct Reading: Codable, Equatable, Sendable {
        public let seconds: Double
        public let bpm: Int
        /// 1 to 5, or 0 below the first. Nil when no zones were known: then a beat is in none.
        public let zone: Int?
    }

    struct Position: Codable, Equatable, Sendable {
        let seconds: Double
        let distanceM: Double
        let segment: Int
    }

    public struct Section: Codable, Equatable, Sendable, Identifiable {
        public let index: Int
        package let startSeconds: Double
        let endSeconds: Double
        public let distanceM: Double?
        public let interrupted: Bool
        public let partial: Bool
        /// Barometric height climbed and descended inside the section; nil when nothing measured height.
        package var ascentM: Double? = nil
        package var descentM: Double? = nil
        public var id: Int { index }
        public var duration: Double { max(0, endSeconds - startSeconds) }
        package var speedMps: Double? {
            guard !interrupted, let distanceM, distanceM > 0, duration > 0 else { return nil }
            return distanceM / duration
        }
    }

    let splitLengthM: Double?
    package let zoneUpperBPM: [Double]
    package let zoneLowerBPM: [Double]?
    public private(set) var readings: [Reading] = []
    private(set) var splits: [Section] = []
    private(set) var laps: [Section] = []
    public private(set) var distanceM = 0.0
    private(set) var recentPositions: [Position] = []
    public private(set) var pauses: [Pause]? = nil
    package var guidance: WorkoutGuidance? = nil
    var pacer: WorkoutPacer? = nil
    public var startUnixSeconds: Double? = nil
    package var endUnixSeconds: Double? = nil
    /// What a restart needs besides the times. Optional, so an older payload still reads.
    public var sport: String? = nil
    public var deviceId: String? = nil
    package var routePolyline: String? = nil
    private(set) var hasRouteGap: Bool? = nil
    /// Barometric elevation gain and loss over the active workout (`BarometricElevationCounter`); nil when
    /// no barometer reported, so a missing measurement never reads as a flat route.
    package private(set) var ascentM: Double? = nil
    package private(set) var descentM: Double? = nil
    // Optional so a payload written before elevation existed still decodes.
    private var splitElevationStart: ElevationMark? = nil
    private var lapElevationStart: ElevationMark? = nil
    private var splitStart = 0.0
    private var splitInterrupted = false
    private var lapStart = 0.0
    private var lapDistance = 0.0
    private var lapInterrupted = false

    /// Reject malformed restored evidence before a UI turns durations into integer readouts.
    package var isValid: Bool {
        func time(_ value: Double) -> Bool { value.isFinite && value >= 0 && value < Double(Int.max) / 1000 }
        func section(_ value: Section) -> Bool {
            value.index > 0 && time(value.startSeconds) && time(value.endSeconds)
                && value.endSeconds >= value.startSeconds
                && (value.distanceM.map { $0.isFinite && $0 >= 0 } ?? true)
        }
        return distanceM.isFinite && distanceM >= 0
            && (startUnixSeconds.map { $0.isFinite && $0 > 0 } ?? true)
            && (endUnixSeconds.map { $0.isFinite && $0 >= (startUnixSeconds ?? 0) } ?? true)
            && (guidance?.isValid ?? true)
            && (pacer?.isValid ?? true)
            && (splitLengthM.map { $0.isFinite && $0 >= 1 } ?? true)
            && (zoneUpperBPM.isEmpty || (zoneUpperBPM.count == 5 && zoneUpperBPM.allSatisfy(\.isFinite)))
            && (zoneLowerBPM.map { $0.count == 5 && $0.allSatisfy(\.isFinite) } ?? true)
            && readings.allSatisfy { time($0.seconds) && (1...300).contains($0.bpm) && $0.zone.map((0...5).contains) != false }
            && recentPositions.allSatisfy { time($0.seconds) && $0.distanceM.isFinite && $0.distanceM >= 0 && $0.segment >= 0 }
            && splits.allSatisfy(section) && laps.allSatisfy(section)
            && time(splitStart) && time(lapStart) && lapDistance.isFinite && lapDistance >= 0
            && [ascentM, descentM].allSatisfy { $0.map { $0.isFinite && $0 >= 0 } ?? true }
            && (splits + laps).allSatisfy { [$0.ascentM, $0.descentM].allSatisfy { $0.map { $0.isFinite && $0 >= 0 } ?? true } }
            && (pauses?.enumerated().allSatisfy { index, pause in
                pause.startUnixSeconds.isFinite && pause.startUnixSeconds > 0
                    && (pause.endUnixSeconds.map { $0.isFinite && $0 >= pause.startUnixSeconds } ?? (index == (pauses?.count ?? 0) - 1))
                    && (index == 0 || pause.startUnixSeconds >= (pauses?[index - 1].endUnixSeconds ?? .infinity))
            } ?? true)
    }

    public init(splitLengthM: Double? = nil, zoneUpperBPM: [Double] = [], zoneLowerBPM: [Double]? = nil) {
        self.splitLengthM = splitLengthM.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
        self.zoneUpperBPM = zoneUpperBPM.count == 5 && zoneUpperBPM.allSatisfy(\.isFinite)
            && zip(zoneUpperBPM, zoneUpperBPM.dropFirst()).allSatisfy({ $0 < $1 }) ? zoneUpperBPM : []
        self.zoneLowerBPM = zoneLowerBPM.flatMap {
            $0.count == 5 && $0.allSatisfy(\.isFinite) ? $0 : nil
        }
    }

    public mutating func recordHeartRate(_ bpm: Int, at seconds: Double) {
        guard seconds.isFinite, seconds >= 0, (1...300).contains(bpm),
              readings.last.map({ seconds > $0.seconds }) ?? true else { return }
        readings.append(Reading(seconds: seconds, bpm: bpm, zone: zone(of: bpm)))
    }

    private func zone(of bpm: Int) -> Int? {
        guard zoneUpperBPM.count == 5 else { return nil }
        if let lowest = zoneLowerBPM?.first, Double(bpm) < lowest - 1e-9 { return 0 }
        return (zoneUpperBPM.firstIndex { Double(bpm) < $0 - 1e-9 } ?? 4) + 1
    }

    /// A segment boundary means unknown movement, never a straight-line replacement for missing GPS.
    package mutating func interrupt() {
        hasRouteGap = true
        splitInterrupted = true
        lapInterrupted = true
        recentPositions.removeAll(keepingCapacity: true)
    }

    /// A deliberate pause resets current pace, without turning the measured section into a GPS gap.
    public mutating func pause() {
        recentPositions.removeAll(keepingCapacity: true)
    }

    public mutating func beginPause(atUnixSeconds seconds: Double) {
        guard seconds.isFinite, seconds > 0, pauses?.last?.endUnixSeconds != nil || pauses?.isEmpty != false else { return }
        if pauses == nil { pauses = [] }
        pauses?.append(Pause(startUnixSeconds: seconds, endUnixSeconds: nil))
        pause()
    }

    public mutating func endPause(atUnixSeconds seconds: Double) {
        guard seconds.isFinite, let last = pauses?.last, last.endUnixSeconds == nil,
              seconds >= last.startUnixSeconds, let index = pauses?.indices.last else { return }
        pauses?[index].endUnixSeconds = seconds
    }

    package mutating func recordDistance(_ meters: Double, at seconds: Double, segment: Int) {
        guard meters.isFinite, meters >= distanceM, seconds.isFinite, seconds >= 0,
              recentPositions.last.map({ seconds >= $0.seconds }) ?? true else { return }
        let previous = recentPositions.last
        if let previous, previous.segment != segment {
            interrupt()
        }
        let continuous = previous?.segment == segment
        if let length = splitLengthM, let previous, continuous, meters > previous.distanceM {
            var boundary = Double(splits.count + 1) * length
            // Crossing times are interpolated only inside one valid measured leg, never across a gap.
            while boundary <= meters {
                let fraction = (boundary - previous.distanceM) / (meters - previous.distanceM)
                let time = previous.seconds + fraction * (seconds - previous.seconds)
                let climb = elevation(since: splitElevationStart)
                splits.append(Section(index: splits.count + 1, startSeconds: splitStart,
                                      endSeconds: time, distanceM: length,
                                      interrupted: splitInterrupted, partial: false,
                                      ascentM: climb?.ascentM, descentM: climb?.descentM))
                splitElevationStart = currentElevationMark
                splitStart = time
                splitInterrupted = false
                boundary += length
            }
        }
        distanceM = meters
        // Of two figures for one moment the later one counts.
        if recentPositions.last?.seconds == seconds { recentPositions.removeLast() }
        recentPositions.append(Position(seconds: seconds, distanceM: meters, segment: segment))
        // One point before the window remains available for boundary interpolation.
        while recentPositions.count > 2, recentPositions[1].seconds < seconds - 30 {
            recentPositions.removeFirst()
        }
    }

    /// One supplied clock for every pace/speed readout. Five seconds of fresh movement are required.
    func currentSpeedMps(at seconds: Double, lastFixAge: Double) -> Double? {
        guard seconds.isFinite, lastFixAge >= 0, lastFixAge <= LiveReading.maxAge,
              let first = recentPositions.first, let last = recentPositions.last,
              first.segment == last.segment, last.seconds <= seconds,
              seconds - last.seconds <= LiveReading.maxAge, last.seconds - first.seconds >= 5 else { return nil }
        let windowStart = max(first.seconds, last.seconds - 30)
        var startDistance = first.distanceM
        for (a, b) in zip(recentPositions, recentPositions.dropFirst()) where a.seconds <= windowStart && b.seconds >= windowStart {
            let fraction = (windowStart - a.seconds) / (b.seconds - a.seconds)
            startDistance = a.distanceM + fraction * (b.distanceM - a.distanceM)
        }
        let elapsed = last.seconds - windowStart
        let meters = last.distanceM - startDistance
        guard elapsed > 0, meters > 0 else { return nil }
        return meters / elapsed
    }

    @discardableResult
    mutating func markLap(at seconds: Double) -> Bool {
        guard seconds.isFinite, seconds > lapStart else { return false }
        let climb = elevation(since: lapElevationStart)
        laps.append(Section(index: laps.count + 1, startSeconds: lapStart, endSeconds: seconds,
                            distanceM: splitLengthM == nil ? nil : max(0, distanceM - lapDistance),
                            interrupted: lapInterrupted, partial: false,
                            ascentM: climb?.ascentM, descentM: climb?.descentM))
        lapElevationStart = currentElevationMark
        lapStart = seconds
        lapDistance = distanceM
        lapInterrupted = false
        return true
    }

    public func sections(at seconds: Double) -> [Section] {
        guard let length = splitLengthM else { return [] }
        let remainder = max(0, distanceM - Double(splits.count) * length)
        guard remainder > 0, seconds > splitStart else { return splits }
        let climb = elevation(since: splitElevationStart)
        return splits + [Section(index: splits.count + 1, startSeconds: splitStart, endSeconds: seconds,
                                 distanceM: remainder, interrupted: splitInterrupted, partial: true,
                                 ascentM: climb?.ascentM, descentM: climb?.descentM)]
    }

    func manualSections(at seconds: Double) -> [Section] {
        guard !laps.isEmpty, seconds > lapStart else { return laps }
        let climb = elevation(since: lapElevationStart)
        return laps + [Section(index: laps.count + 1, startSeconds: lapStart, endSeconds: seconds,
                               distanceM: splitLengthM == nil ? nil : max(0, distanceM - lapDistance),
                               interrupted: lapInterrupted, partial: true,
                               ascentM: climb?.ascentM, descentM: climb?.descentM)]
    }

    /// Adds the height one barometer reading counted. A zero reading still marks elevation as measured,
    /// so a flat workout shows 0 m rather than no measurement.
    mutating func recordElevation(gainM: Double, lossM: Double) {
        guard gainM.isFinite, gainM >= 0, lossM.isFinite, lossM >= 0 else { return }
        ascentM = (ascentM ?? 0) + gainM
        descentM = (descentM ?? 0) + lossM
    }

    /// Cumulative gain and loss at a section boundary.
    private struct ElevationMark: Codable, Equatable, Sendable {
        let ascentM: Double
        let descentM: Double
    }

    private var currentElevationMark: ElevationMark? {
        guard let ascentM, let descentM else { return nil }
        return ElevationMark(ascentM: ascentM, descentM: descentM)
    }

    /// Height counted since a boundary. A boundary set before the first reading counts from zero.
    private func elevation(since mark: ElevationMark?) -> ElevationMark? {
        guard let ascentM, let descentM else { return nil }
        return ElevationMark(ascentM: max(0, ascentM - (mark?.ascentM ?? 0)),
                             descentM: max(0, descentM - (mark?.descentM ?? 0)))
    }

    /// Continuous current-zone streak, bounded by freshness rather than silently counting a dropout.
    func currentZoneSeconds(at seconds: Double) -> Double {
        guard let last = readings.last, let zone = last.zone, zone > 0, seconds >= last.seconds,
              seconds - last.seconds <= LiveReading.maxAge else { return 0 }
        var first = last
        for reading in readings.dropLast().reversed() {
            guard reading.zone == last.zone, first.seconds - reading.seconds <= 10 else { break }
            first = reading
        }
        return seconds - first.seconds
    }

    /// Credit at most ten seconds after a received reading; a dropout is not time in an invented zone.
    public func zoneSeconds(at seconds: Double) -> [Double] {
        guard zoneUpperBPM.count == 5 else { return [] }
        var totals = Array(repeating: 0.0, count: 5)
        for index in readings.indices {
            let sample = readings[index]
            let end = index + 1 < readings.count ? readings[index + 1].seconds : seconds
            let duration = max(0, min(10, min(seconds, end) - sample.seconds))
            if let zone = sample.zone, zone > 0 { totals[zone - 1] += duration }
        }
        return totals
    }
}

// MARK: - The clock of a workout, and what it comes to

extension WorkoutRecordingTimeline {
    /// A reading as the phone got it: beats per minute at a moment on the wall clock.
    public struct TimedReading: Codable, Equatable, Sendable {
        public let at: Double
        public let bpm: Int
        public init(at: Double, bpm: Int) { self.at = at; self.bpm = bpm }
    }

    /// The person a workout is scored for. What is missing gives no figure, never an assumed one.
    public struct Body: Sendable {
        public let profile: UserProfile?
        public let maxHR, restingHR: Double?
        /// The aerobic ceiling of the day (`EnergyCorrections.peakMETByDay`), which energy from heart rate is taken
        /// against. `CoreWrite.finishWorkout` looks it up when it is not given.
        package var peakMET: Double?
        public init(profile: UserProfile?, maxHR: Double?, restingHR: Double?, peakMET: Double? = nil) {
            self.profile = profile; self.maxHR = maxHR; self.restingHR = restingHR; self.peakMET = peakMET
        }
    }

    /// Seconds of workout at `now`: from the start, without the pauses. It rests on the wall clock alone, so it is right
    /// after a locked phone and after a restart. An open pause holds it still. Nil without a start.
    public func activeSeconds(atUnixSeconds now: Double) -> Double? {
        guard let start = startUnixSeconds, now.isFinite else { return nil }
        let paused = (pauses ?? []).reduce(0.0) { $0 + max(0, min($1.endUnixSeconds ?? now, now) - min($1.startUnixSeconds, now)) }
        return max(0, now - start - paused)
    }

    /// The seconds of pause between two moments. One that was open at the end lasts until the workout ended.
    package func pausedSeconds(fromUnixSeconds from: Double, to: Double) -> Double {
        (pauses ?? []).reduce(0) { $0 + max(0, min($1.endUnixSeconds ?? endUnixSeconds ?? to, to) - max($1.startUnixSeconds, from)) }
    }

    public func isPaused(atUnixSeconds now: Double) -> Bool {
        (pauses ?? []).contains { now >= $0.startUnixSeconds && now < $0.endUnixSeconds ?? .infinity }
    }

    /// A reading that comes in a pause, or before the start, belongs to no workout.
    public mutating func recordHeartRate(_ bpm: Int, atUnixSeconds now: Double) {
        guard let start = startUnixSeconds, now >= start, !isPaused(atUnixSeconds: now),
              let active = activeSeconds(atUnixSeconds: now) else { return }
        recordHeartRate(bpm, at: active)
    }

    /// The whole distance so far, as the phone measured it by `now`. It needs no heart rate: a run without the strap has a
    /// distance too. In a pause the clock stands still, and the figure still counts.
    package mutating func recordDistance(_ meters: Double, atUnixSeconds now: Double) {
        guard let active = activeSeconds(atUnixSeconds: now) else { return }
        recordDistance(meters, at: max(active, recentPositions.last?.seconds ?? 0), segment: 0)
    }

    /// What a phone hands over at a save: every pause so far, and all readings or those since the last save. The same
    /// again changes nothing. Pauses go first, because a reading is placed by them.
    public mutating func take(pauses given: [Pause], readings new: [TimedReading]) {
        for (index, pause) in given.enumerated() {
            if index >= pauses?.count ?? 0 { beginPause(atUnixSeconds: pause.startUnixSeconds) }
            if let end = pause.endUnixSeconds, index + 1 == pauses?.count { endPause(atUnixSeconds: end) }
        }
        for reading in new.sorted(by: { $0.at < $1.at }) { recordHeartRate(reading.bpm, atUnixSeconds: reading.at) }
    }

    /// The strap's own readings for this workout, as the store holds them, without those of a pause. Later ones move up,
    /// so that a pause is no time between two beats. For whatever scores or draws a session from the store.
    package func leavingOutPauses(_ samples: [HRSample]) -> [HRSample] {
        guard let start = startUnixSeconds, pauses?.isEmpty == false else { return samples }
        return samples.compactMap { sample in
            let at = Double(sample.ts)
            guard at >= start, !isPaused(atUnixSeconds: at), let active = activeSeconds(atUnixSeconds: at) else { return nil }
            return HRSample(ts: Int(start + active), bpm: sample.bpm, recvMs: sample.recvMs, clockAdjusted: sample.clockAdjusted)
        }
    }

    /// What the workout has cost by `now`, and what that rests on: THE live figure on both phones. With heart rate it is
    /// the figure that `workout(endingAt:)` stores. Without, it is an estimate, from the distance or else from what the
    /// sport usually costs, and `withoutHeartRate` says so. Nil without a start, a sport, or the wearer's weight, height
    /// and age: nothing stands in for those.
    public func energy(atUnixSeconds now: Double, body: Body) -> WorkoutEnergyEstimate.Resolved? {
        guard let profile = body.profile, let start = startUnixSeconds, let sport, !sport.isEmpty,
              let active = activeSeconds(atUnixSeconds: now) else { return nil }
        let samples = readings.filter { $0.seconds <= active }.map { HRSample(ts: Int(start + $0.seconds), bpm: $0.bpm) }
        let distance = distanceM > 0 ? distanceM : nil
        // The same rule as the stored figure: a heart rate that covers too little of the workout prices nothing.
        if WorkoutHeartRateFill.hasUsableCoverage(samples, start: Int(start), end: Int(start + active)),
           let bout = WorkoutEnergyEstimate.bout(samples, sport: sport, profile: profile, hrMax: body.maxHR,
                                                 restingHR: body.restingHR, peakMET: body.peakMET, distanceM: distance),
           bout.provenance != .metTable { return bout }
        return WorkoutEnergyEstimate.resolve(recordedKcal: nil, sport: sport, durationSeconds: active, averageHR: nil,
                                             profile: profile, hrMax: body.maxHR, restingHR: body.restingHR,
                                             peakMET: body.peakMET, distanceM: distance)
    }

    /// The finished workout: from its start to `end`, with the time, heart rate, zones, strain and energy of what lies
    /// outside the pauses. Nil when there is no start or sport, or `end` is not after the start. Without heart rate it
    /// has no strain and no energy: a page that shows it asks `CoreRead.workoutEnergy` for the estimate. When the heart rate
    /// covers too little of it (`MeasuredEnough`), it has no average, no peak, no zones and no energy either.
    public func workout(endingAt end: Double, body: Body) -> WorkoutRow? {
        guard isValid, end.isFinite, let start = startUnixSeconds, let sport, !sport.isEmpty, Int(end) > Int(start),
              let active = activeSeconds(atUnixSeconds: end) else { return nil }
        let beats = readings.filter { $0.seconds <= active }
        let samples = beats.map { HRSample(ts: Int(start + $0.seconds), bpm: $0.bpm) }
        let distance = distanceM > 0 ? distanceM : nil
        let scored = body.profile.flatMap {
            ManualWorkoutRescore.scored(windowSamples: samples, start: Int(start), end: Int(start + active), profile: $0,
                                        hrMax: body.maxHR, restingHR: body.restingHR, sport: sport, distanceM: distance, peakMET: body.peakMET)
        }
        let covers = WorkoutHeartRateFill.hasUsableCoverage(samples, start: Int(start), end: Int(start + active))
        let average = !covers ? nil : Int((Double(beats.reduce(0) { $0 + $1.bpm }) / Double(beats.count)).rounded())
        return WorkoutRow(startTs: Int(start), endTs: Int(end), sport: sport, source: "manual", durationS: active,
                          energyKcal: scored?.kcal, avgHr: average, maxHr: covers ? beats.map(\.bpm).max() : nil,
                          strain: scored?.strain, distanceM: distance, zonesJSON: covers ? zoneShares(at: active) : nil,
                          notes: nil, steps: nil)
    }

    /// Each zone's share of the active time, in percent, as `WorkoutZones` reads it. Nil when no zone was measured.
    private func zoneShares(at active: Double) -> String? {
        let zones = zoneSeconds(at: active)
        guard active > 0, zones.contains(where: { $0 > 0 }) else { return nil }
        let shares = zones.enumerated().map { "\"z\($0.offset + 1)\":\($0.element / active * 100)" }
        return "{" + shares.joined(separator: ",") + "}"
    }
}
