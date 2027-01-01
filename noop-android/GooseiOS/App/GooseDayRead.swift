import Foundation
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore

/// What the chosen day has to show: its own data, a read still running, or why the read failed. Never another day's data,
/// so no page can print today's numbers under a past date (SHARED-033).
enum GooseDayRead {
    case day(GooseSnapshotBundle)
    case loading
    case failed(String)

    var bundle: GooseSnapshotBundle? {
        if case .day(let bundle) = self { return bundle }
        return nil
    }

    var error: String? {
        if case .failed(let message) = self { return message }
        return nil
    }
}

/// What is known about the night behind a day's scores, so a page can say it is still open, or why there is no score.
struct GooseNightStatus: Sendable, Equatable {
    var settled = true
    /// `ChargeProvenance.reason`, the scorer's own code for a missing score.
    var reason: String? = nil
    /// The day's stored scores are still to be worked out again, so a missing one is not "none".
    var rebuilding = false
    /// The day or its reason could not be read.
    var readFailed = false
    /// Why the day has no strain (`CoreRead.Day.effortRefusal`).
    var effortRefusal: StrainScorer.Refusal? = nil
    /// Set when the day's strain stands on the resting heart rate of the nights around it.
    var effortRestingHeartRate: RestingHeartRate? = nil

    /// What to say beside the day's strain: why there is none, or that its resting rate is borrowed. Nil when neither.
    var strainWords: String? {
        if readFailed { return "Not loaded" }
        if rebuilding { return GooseFormat.beingWorkedOutAgain }
        if let rate = effortRestingHeartRate {
            return "Resting heart rate \(Int(rate.bpm.rounded())), from \(rate.nights) night\(rate.nights == 1 ? "" : "s") around"
        }
        switch effortRefusal {
        case .noMaximumHeartRate: return "No maximum heart rate. Set your age in Profile"
        case .noRestingHeartRate: return "No resting heart rate"
        case .noHeartRate, .tooFewReadings, .noCreditedTime: return "Not enough heart rate"
        case .invalidReserve: return "Not scored"
        case nil: return nil
        }
    }

    /// Why the night itself has nothing to read; nil when there was a night.
    var missingNight: String? {
        guard settled else { return "Night still open" }
        switch reason {
        case "sleep_unsettled": return "Night still open"
        case "off_wrist": return "Strap off overnight"
        case "no_sleep": return "No sleep found"
        default: return nil
        }
    }

    /// Why there is no score, in a few words; nil when nothing is known to be wrong.
    var words: String? {
        if readFailed { return "Not loaded" }
        if rebuilding, settled { return GooseFormat.beingWorkedOutAgain }
        if let missingNight { return missingNight }
        switch reason {
        case "hrv_refused_overcount", "low_confidence", "hrv_missing": return "No clean HRV"
        case "hrv_too_few_beats": return "Too few clean beats"
        case "watch_only": return GooseMissing.watchOnly.text
        case "rhr_too_few_readings": return "Not enough heart rate"
        case "rhr_missing": return "No resting heart rate"
        case "hrv_baseline_calibrating", "hrv_baseline_recalibrating": return "Building baseline"
        case "invalid_input", "refused_other": return "Not scored"
        default: return nil
        }
    }

    /// `day` read at the real `now`: a night that is over is settled however long ago it was.
    static func read(_ reader: StoreReader, day: String, now: Date) async -> GooseNightStatus {
        do {
            async let provenance = CoreRead.chargeProvenanceChecked(day, reader: reader, now: now)
            async let stored = CoreRead.dayChecked(day, reader: reader, now: now)
            let (reason, row) = try await (provenance.reason, stored)
            return GooseNightStatus(settled: row?.sleepSettled ?? (reason != "sleep_unsettled"), reason: reason,
                                    effortRefusal: row?.effortRefusal, effortRestingHeartRate: row?.effortRestingHeartRate)
        } catch {
            return GooseNightStatus(readFailed: true)
        }
    }
}

enum GooseRestModeError: LocalizedError {
    case insideLongerPeriod

    var errorDescription: String? { "That day is part of a longer rest period." }
}

extension GooseAppModel {
    /// The day chosen on Today and Trends, and every page opened from them.
    var selectedRead: GooseDayRead { snapshots.read(selectedDay) }
    /// The day Journal's pages show.
    var pageRead: GooseDayRead { snapshots.read(pageDay) }

    /// Marks the chosen day sick, or clears it. Nil, and nothing is written, while that day has no data.
    func setSick(_ sick: Bool) -> GooseWrite? {
        guard let bundle = selectedRead.bundle else { return nil }
        return applyJournalBehaviour(.bool(question: "Did you feel sick or ill?", answeredYes: sick ? true : nil),
                                     dayIso: selectedDay.description, source: bundle.mode)
    }

    /// Turns Rest Mode on or off for the chosen day: from today on, or for that one day when it is past. Nil, and nothing
    /// is written, while that day has no data.
    func setRestMode(_ on: Bool) -> GooseWrite? {
        guard let bundle = selectedRead.bundle else { return nil }
        let day = selectedDay, past = selectedDay < today
        return write(source: bundle.mode, failure: "Rest Mode was not changed") { store, mode in
            try await store.setRestMode(enabled: on, dayIso: day.description, pastDay: past, mode: mode)
            return nil
        }
    }
}
