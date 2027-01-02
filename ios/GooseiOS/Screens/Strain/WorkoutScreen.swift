import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The way to one session. It carries that session and no other, so two of one day can never be mixed up.
struct WorkoutRoute: Hashable {
    let start: Int
    let sport: String
    let source: String
    /// How many pages the path has when Strain is the last of them. So the way back to it is the same however often it is asked.
    let strainLevel: Int
    /// It was opened from "All sessions", which is the page under it.
    let isFromList: Bool

    init(_ session: GooseSession, strainLevel: Int, isFromList: Bool = false) {
        (start, sport, source) = (session.row.startTs, session.row.sport, session.row.source)
        self.strainLevel = strainLevel
        self.isFromList = isFromList
    }

    init(start: Int, sport: String, source: String, strainLevel: Int, isFromList: Bool) {
        (self.start, self.sport, self.source) = (start, sport, source)
        self.strainLevel = strainLevel
        self.isFromList = isFromList
    }

    func names(_ row: WorkoutRow) -> Bool { row.startTs == start && row.sport == sport && row.source == source }
}

/// The way to every session there is.
struct SessionsRoute: Hashable {
    /// As in `WorkoutRoute`.
    let strainLevel: Int
}

extension GooseNavigator {
    /// Back to the page Strain. Asked twice, the second time changes nothing.
    func popToStrain(level: Int) { path.removeLast(max(0, path.count - level)) }
}

/// What the page of one session asks of the core.
struct WorkoutRead: Sendable {
    let session: GooseSession
    let heartRate: CoreRead.WorkoutHeartRate
    /// Heart rate in stretches of 15 seconds or more, from every strap.
    let beats: [GooseDayLineReading]
    let zones: HRZoneSet?
    /// Imported durations carry their own labels. They never borrow the wearer's reserve limits.
    let zoneRows: [GooseZoneRow]
    /// Set when the session was scored with the resting heart rate of other nights.
    let restingHeartRate: RestingHeartRate?
    /// The fall in the minute after the end. Only for a session that was ended here with the strap on.
    let recoveryBpm: Double?
    let rating: Double?
    /// Its key in the store. Nil for one that cannot be changed here, and for one whose strap is not known: the list does not say it.
    let key: WorkoutKey?
    /// The strain of its day, 0 to 21.
    let dayStrain: Double?
    /// How many sessions there are, and when the first one was.
    let count: Int
    let first: Int64

    /// Nil when it is not stored any more.
    static func read(_ route: WorkoutRoute, day: PkLocalDate, body: BodyDetails, reader: StoreReader, now: Date, zone: PkZone) async throws -> WorkoutRead? {
        let revision = CoreAnalysis.loadLastProfile(from: reader.store).bodyRevision
        let rows = try await GooseSession.rows(since: 0, reader: reader, now: now, zone: zone)
        guard let row = rows.first(where: route.names) else { return nil }
        let scored = try await CoreRead.workoutEffortChecked(start: row.startTs, end: row.endTs, source: row.source, sport: row.sport,
                                                             hrMaxOverride: body.maxHeartRate ?? 0, age: body.ageYears ?? 0, reader: reader)
        let limits = try await CoreRead.heartRateZones(forWorkoutFrom: row.startTs, reader: reader)
        let iso = day.description
        let session = GooseSession(row: row, energy: try await CoreRead.workoutEnergy(of: row, reader: reader))
        let zoneRows: [GooseZoneRow]
        if let seconds = scored?.effort.measuredSeconds(in: limits) {
            zoneRows = GooseZoneRow.all(seconds: seconds, zones: limits)
        } else if !WorkoutSource.classify(row.source).isStrapNative,
                  let imported = WorkoutZones.importedMinutes(row.zonesJSON, durationSeconds: session.seconds) {
            zoneRows = GooseZoneRow.all(imported: imported)
        } else {
            zoneRows = []
        }
        let ids = WorkoutPhysiology.deviceIds(source: row.source, activeStrapId: reader.activeDeviceId,
                                              importedIds: reader.importedReadIds)
        let buckets = try await reader.hrBucketsChecked(deviceIds: ids, from: row.startTs, to: row.endTs - 1,
                                                        bucketSeconds: WorkoutPhysiology.bucketSeconds(from: row.startTs, to: row.endTs))
        var key: WorkoutKey?
        if session.canBeChanged { key = try await reader.store.workoutHoldingEnergy(like: row)?.key }
        let result = WorkoutRead(
            session: session, heartRate: try await CoreRead.workoutHeartRate(of: row, reader: reader),
            beats: buckets.map { GooseDayLineReading(at: Int64($0.ts), value: $0.bpm) },
            zones: limits, zoneRows: zoneRows,
            restingHeartRate: scored?.restingHeartRate.flatMap { $0.source == .nightsAround ? $0 : nil }, recoveryBpm: scored?.hrr60,
            rating: try await CoreWrite.workoutRating(startTs: row.startTs, sport: row.sport, store: reader.store)?.rpe,
            // The store finds it by the energy. One without energy waits for `workoutKey(of:)`.
            key: key,
            dayStrain: GooseLiveInputs.whoopStrain(fromEffort: try await CoreRead.scores(from: iso, to: iso, reader: reader, now: now).first?.effort?.value),
            count: rows.count, first: Int64(rows.last?.startTs ?? row.startTs)
        )
        try Task.checkCancellation()
        guard revision == CoreAnalysis.loadLastProfile(from: reader.store).bodyRevision else { throw StrainReadError.profileChanged }
        return result
    }

    var hasReadings: Bool { heartRate.percent > 0 }

    // Coverage rounds down. A long session can still have a few plotted readings.
    var noReadingsNote: String? {
        guard !hasReadings, !beats.contains(where: { ($0.value ?? 0) > 0 }) else { return nil }
        return "No heart rate readings on this phone for this session."
    }

    /// The reason is for the average. A saved peak or imported zones can stand on their own.
    var heartRateNote: String? {
        switch heartRate.missing {
        case .noReadings:
            guard let noReadingsNote else { return "Not enough readings to calculate an average heart rate." }
            return heartRate.peakBpm == nil ? noReadingsNote : "No readings on this phone to calculate an average heart rate."
        case .tooLittleOfTheSession:
            return "Heart rate covers \(heartRate.percent)% of the minutes. An average needs \(heartRate.percentNeeded)%."
        default:
            return restingHeartRate.map { GooseFormatter.restingHeartRate(bpm: $0.bpm, fromNights: $0.nights) }
        }
    }

    func heartRateCaption(zone: PkZone) -> String? {
        let average = heartRate.averageBpm.map(Double.init)
        guard let peak = heartRate.peakBpm else {
            return GooseFormatter.peakAndAverage(peak: nil, average: average)
        }
        guard let peakAt = heartRate.peakAt else {
            return GooseFormatter.peakAndAverage(peak: Double(peak), average: average)
        }
        let peakWords = "Peak \(GooseFormatter.heartRate(bpm: Double(peak)).text) at \(GooseFormatter.time(Int64(peakAt), zone: zone))"
        guard let average else { return peakWords }
        return "\(peakWords), average \(GooseFormatter.heartRate(bpm: average).text)"
    }
}

/// One session: its strain, its heart rate, the zones, what the user said about it. The twin of `WorkoutDetailScreen.kt`.
///
/// It works nothing out. Every value is of the session its route names, whatever day the other pages show. The arrows of the date
/// line leave the session for the strain of that day.
struct WorkoutScreen: View {
    /// Two readings further apart than this are not joined.
    private static let longestSilence: Int64 = 300

    let route: WorkoutRoute

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    // The view's own store, so the sample can have one of its own.
    @AppStorage(UnitPrefs.systemKey) private var storedSystem = ""

    /// Done with nothing: the session is not stored any more.
    @State private var loaded: (key: ReadKey, read: RecoveryRead<WorkoutRead?>)?
    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let route: WorkoutRoute
        let zone: PkZone
        let body: BodyDetails
        let attempt: Int
    }

    private var readKey: ReadKey {
        ReadKey(mode: model.mode, serial: model.bundleSerial, route: named, zone: zone, body: model.analysis.entered, attempt: tries)
    }
    private var read: RecoveryRead<WorkoutRead?> { loaded.flatMap { $0.key == readKey ? $0.read : nil } ?? .loading }

    @State private var tries = 0
    /// What names the session since it was changed here.
    @State private var changed: WorkoutRoute?
    /// The session as it was when Edit was tapped.
    @State private var edits: Editing?
    @State private var showsSource = false
    @State private var isDeleting = false
    @State private var problem: String?

    private struct Editing: Identifiable {
        let edit: ActivityEdit
        var id: Int { edit.key.startTs }
    }

    var body: some View {
        let key = readKey
        GooseDetailPage(header: header, card: { card }, figure: { figure }, stateLine: { stateLine }, history: { heartRate },
                        parts: [zones, about], related: [related], last: { delete })
            .task(id: key) { await load(key) }
            // A day chosen with the arrows or in the calendar leads to its strain.
            .onChange(of: model.selectedDay) { leave() }
            .sheet(isPresented: $showsSource) {
                sourceSheet
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
            .sheet(item: $edits) {
                // Its start or its sport may be another one now, and it is still the session of this page.
                ActivityQuickCaptureSheet(target: .present(model.mode), editing: $0.edit) { start, sport in
                    changed = WorkoutRoute(start: start, sport: sport, source: "manual", strainLevel: route.strainLevel, isFromList: route.isFromList)
                }
            }
            .accessibilityIdentifier("screen.workout")
    }

    // MARK: - The session

    private var named: WorkoutRoute { changed ?? route }
    private var zone: PkZone { .timeZone(model.selectedRead.bundle?.timeZone ?? model.sessionSnapshot().zone) }
    private var day: PkLocalDate { DoseDueSlots.logicalDay(nowSec: Int64(named.start), zone: zone) }
    private var found: WorkoutRead? { read.answer ?? nil }
    private var isGone: Bool { read.isRead && !read.hasFailed && found == nil }
    /// What stands in place of a value while the session is read, or when it could not be.
    private var waiting: GooseShown { read.isRead ? .missing(.notLoaded) : .loading }

    private func load(_ key: ReadKey) async {
        guard !model.isFixtureLaunch else { return loaded = (key, .done(nil)) }
        let route = key.route, zone = key.zone, body = key.body, sample = model.sessionSnapshot()
        let day = DoseDueSlots.logicalDay(nowSec: Int64(route.start), zone: zone)
        let next: RecoveryRead<WorkoutRead?>
        do {
            next = .done(try await model.readStrapStore { whoop in
                try await WorkoutRead.read(route, day: day, body: body, reader: try GooseLiveInputs.reader(whoop), now: sample.instant, zone: zone)
            })
        } catch { next = .notLoaded }
        if !Task.isCancelled, key == readKey { loaded = (key, next) }
    }

    /// Strain for `other`: the page under this one.
    private func openStrain(_ other: PkLocalDate) {
        if other == model.selectedDay { leave() } else { model.selectDay(other) }
    }

    private func leave() {
        if let navigator { navigator.popToStrain(level: route.strainLevel) } else { dismiss() }
    }

    private var name: String { found?.session.name ?? WorkoutSource.editableSport(named.sport) }

    // MARK: - Header and card

    private var header: GooseHeader {
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(
            title: name, back: GooseAction(label: "Back") { dismiss() },
            trailing: .strap(strap?.state ?? .nonePaired, open: openStrap),
            day: GooseHeaderDay.of(day, today: model.today, syncedAt: strap?.syncedAt,
                                   now: model.sessionSnapshot().epochSeconds, zone: zone,
                                   select: { openStrain($0) }, openCalendar: { navigator?.modal = .calendar(.shared) })
        )
    }

    @ViewBuilder private var card: some View {
        if read.hasFailed {
            GooseCard(title: "This session did not load", lines: ["Goose could not read it from the phone."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                          tries += 1
                      }, kind: .main)])
        } else if isGone, !isDeleting {
            GooseCard(title: "This session is not here any more", lines: ["It was deleted, or changed on another page."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Back") { dismiss() }, kind: .main)])
        }
    }

    // MARK: - The figure

    private var figure: some View {
        let session = found?.session
        let strain = session.flatMap { StrainAndWorkoutsScreen.validStrain($0.row) }
        let shown: GooseShown = strain.map { GooseShown.value(GooseFormatter.strainOf21($0)) } ?? (found == nil ? waiting : .missing(.notEnoughHeartRate))
        return GooseFigure(
            shown: shown, label: "Strain",
            status: session.map { (text: GooseFormatter.sessionHours(start: $0.start, end: $0.end, minutes: $0.minutes, zone: zone), tone: GooseTone.none) },
            size: .medium,
            supporting: session.map { session in
                GooseSupporting.reading(label: "Energy", shown: session.energy.map { GooseShown.value($0.readout) } ?? .missing(.notMeasured),
                                        line: energySource(session))
            }
        )
    }

    /// Whose figure the energy is, when it came with the session. Kept whole so `GooseFigure` drops it cleanly onto its own line rather than splitting `Imported from / WHOOP`.
    private func energySource(_ session: GooseSession) -> String? {
        guard session.hasImportedEnergy else { return nil }
        return GooseFormatter.source(.whoopImport).replacingOccurrences(of: " ", with: "\u{00A0}")
    }

    @ViewBuilder private var stateLine: some View {
        if let note = found?.heartRateNote { GooseText(note, role: .body) }
    }

    // MARK: - Heart rate

    private var heartRate: some View {
        let session = found?.session, beats = found?.beats ?? [], zones = found?.zones
        // Without the session only its start is known. The frame then has the hour from there.
        let start = Int64(named.start), end = max(session?.end ?? start + 3_600, start + 60)
        return VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            edgeToEdge {
                GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: beats, colour: .strain)],
                             unit: GooseFormatter.heartRate(bpm: 0).parts.first?.unit ?? "", longestSilence: Self.longestSilence,
                             start: start, end: end, zone: zone, height: .large,
                             guide: { GooseFormatter.heartRate(bpm: $0).parts.first?.number ?? GooseFormatter.noValue },
                             read: { GooseDayLineReading.nearest(to: $0, in: beats, zones: zones, within: Self.longestSilence) },
                             emptyReason: found == nil ? .notLoaded : .notEnoughHeartRate, loading: !read.isRead)
            }
            if let words = found?.heartRateCaption(zone: zone) {
                GooseText(words, role: .detail)
            }
        }
    }

    // MARK: - Zones

    private var zones: GooseSection {
        let title = "Time in zones"
        guard let found else {
            return GooseSection(title, rows: {}, above: {
                if read.isRead { GooseText(GooseMissing.notLoaded.text, role: .body) } else { GoosePlaceholder(width: 104) }
            })
        }
        let rows = found.zoneRows
        guard !rows.isEmpty else { return GooseSection(title, rows: {}, above: { GooseText(GooseMissing.notEnoughHeartRate.text, role: .body) }) }
        return GooseSection(title) { ForEach(rows) { GooseZoneTime(row: $0) } }
    }

    // MARK: - About it

    private var about: GooseSection {
        let row = found?.session.row
        let note = row?.notes?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let edit = found.flatMap { found in found.key.map { ActivityEdit(key: $0, row: found.session.row, rating: found.rating) } }
        return GooseSection("About this session") {
            if let metres = row?.distanceM, metres > 0 {
                GooseListRow(title: "Distance", kind: .reading(.value(GooseFormatter.distance(metres: metres, miles: UnitSystem(rawValue: storedSystem) == .imperial))))
            }
            if let fall = found?.recoveryBpm {
                GooseListRow(title: "Fall in the minute after", detail: "Heart rate, from the end of the session",
                             kind: .reading(.value(GooseFormatter.heartRate(bpm: fall))))
            }
            if found == nil {
                GooseListRow(title: "How hard it felt", kind: .reading(waiting))
                GooseListRow(title: "Note", kind: .reading(waiting))
            } else {
                let felt = found?.rating.map { GooseFormatter.outOf10($0) } ?? GooseMissing.notRecorded.text
                if let edit {
                    GooseListRow(title: "How hard it felt", kind: .link(felt)) { edits = Editing(edit: edit) }
                } else {
                    GooseListRow(title: "How hard it felt", kind: .fact(felt))
                }
                GooseListRow(title: "Note", detail: note.isEmpty ? nil : note, kind: .fact(note.isEmpty ? GooseMissing.notRecorded.text : ""))
            }
        } below: {
            if let edit {
                GooseButton(label: "Edit session", kind: .secondary, enabled: !isDeleting) { edits = Editing(edit: edit) }
                    .frame(maxWidth: .infinity)
                    .accessibilityIdentifier("workout.edit")
            }
        }
    }

    // MARK: - Delete

    /// At once: the notice of the shell has the Undo, and "Can be undone" has it for 15 minutes.
    @ViewBuilder private var delete: some View {
        if let found, let key = found.key {
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                GooseButton(label: GooseFormatter.deleteSession(found.session.name, start: found.session.start, zone: zone, today: model.today),
                            kind: .destructive, enabled: !isDeleting) { delete(key) }
                    .frame(maxWidth: .infinity)
                    .accessibilityIdentifier("workout.delete")
                if let problem { GooseProblemLine(text: problem) }
            }
        }
    }

    private func delete(_ key: WorkoutKey) {
        guard !isDeleting else { return }
        problem = nil
        guard let write = model.deleteWorkout(key, source: model.mode) else { return problem = "Not deleted. Another save is still running." }
        isDeleting = true
        Task {
            defer { isDeleting = false }
            switch await write.value {
            case .saved: dismiss()
            case .failed(let words), .partial(let words): problem = words
            }
        }
    }


    // MARK: - Related

    private var related: GooseSection {
        GooseSection("Related") {
            GooseListRow(title: "Strain", detail: GooseFormatter.shortDate(day, today: model.today),
                         kind: .link(readout: found?.dayStrain.map { GooseFormatter.strain($0) })) { openStrain(day) }
            GooseListRow(title: "All sessions",
                         detail: found.map { GooseFormatter.since(DoseDueSlots.logicalDay(nowSec: $0.first, zone: zone), today: model.today) },
                         kind: .link(found.map { String($0.count) })) {
                if route.isFromList { dismiss() } else { navigator?.path.append(SessionsRoute(strainLevel: route.strainLevel)) }
            }
            GooseListRow(title: "Heart rate zones", detail: found?.zones.map { GooseFormatter.highestHeartRate(bpm: $0.maxHR) } ?? "Set your age in Profile",
                         kind: .link()) { navigator?.open(.profile) }
            if let found, let origin = found.session.origin(hasHeartRate: found.hasReadings) {
                GooseListRow(title: "Where this came from", detail: origin, kind: .link()) { showsSource = true }
            }
        }
    }

    private var sourceSheet: some View {
        GooseSheet(title: "Where this came from", dismiss: { showsSource = false }) {
            GooseApart(gap: GooseSpacing.s40) {
                if let found, let origin = found.session.origin(hasHeartRate: found.hasReadings) {
                    GooseRows(inSheet: true) {
                        GooseListRow(title: found.session.name,
                                     detail: GooseFormatter.session(start: found.session.start, minutes: found.session.minutes,
                                                                    energy: nil, zone: zone, today: model.today),
                                     kind: .fact(), inSheet: true)
                        GooseListRow(title: GooseFormatter.shortDate(day, today: model.today), detail: origin, kind: .fact(), inSheet: true)
                        if found.hasReadings {
                            GooseListRow(title: "Heart rate on this phone",
                                         kind: .reading(.value(GooseFormatter.percent(Double(found.heartRate.percent)))),
                                         inSheet: true)
                        }
                    }
                    if let note = found.noReadingsNote { GooseText(note, role: .body) }
                }
            }
        } footer: {
            EmptyView()
        }
    }
}

extension GooseSession {
    /// Only a session that was typed, recorded or found here can be changed here.
    var canBeChanged: Bool {
        switch WorkoutSource.classify(row.source) {
        case .manual, .detected, .confirmed: true
        default: false
        }
    }

    /// Whose session it is. One that the user typed and no strap measured is theirs.
    func origin(hasHeartRate: Bool) -> String? {
        switch WorkoutSource.classify(row.source) {
        case .whoop: GooseFormatter.source(.whoopImport)
        case .apple: GooseFormatter.source(row.source.lowercased() == WorkoutSource.healthConnectSource ? .healthConnect : .appleHealth)
        case .detected, .confirmed: GooseFormatter.source(.strap)
        case .manual: GooseFormatter.source(hasHeartRate ? .strap : .edited)
        case .oura: GooseFormat.scoreWords(.otherDevice, alsoFrom: nil, device: "Oura")
        case .hevy: GooseFormat.scoreWords(.otherDevice, alsoFrom: nil, device: "Hevy")
        case .lifting, .activityFile: GooseFormat.scoreWords(.otherDevice, alsoFrom: nil, device: "a file")
        }
    }
}
