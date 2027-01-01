import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import Observation
import os
import SwiftUI
import struct StrandCore.GooseClock
import UIKit
import WhoopStore
import WidgetKit

/// `@Observable` store owning snapshot bundles, selected day / page day stepping, twin sprites/tiles,
/// dose details, widget/Live Activity publishing, and Darwin/store-commit reload observers.
@MainActor
@Observable
final class GooseSnapshotStore {
    struct EnvironmentContext {
        /// `GooseSourcesController.inSample`, asked before the widget and the Live Activity.
        let inSample: Bool
        /// The stores that show.
        let store: GooseStoreCoordinator
        /// The user's own, for the widget and the Live Activity.
        let liveStore: GooseStoreCoordinator
        let monoTint: Bool
        let isSwitchingSample: Bool
        /// The user's own settings, which the widget reads too.
        let defaults: UserDefaults
        var seededSample = false
        var widgetSession: GooseWidgetSession? = nil
        var permitsReads = true
        var permitsPublication = true
    }

    /// Today's snapshots: every action, the widget and the twin always read this one; Doses and Food while today is selected.
    private(set) var bundle: GooseSnapshotBundle?
    /// The selected past day's snapshots (Today, Trends, and the history Doses and Food show); nil while today is selected.
    private(set) var dayBundle: GooseSnapshotBundle?
    private(set) var today: PkLocalDate
    private(set) var selectedDay: PkLocalDate
    /// Bumped with every new bundle, so pages that load on demand (a dose page) reload against fresh data.
    private(set) var bundleSerial = 0
    private(set) var loadError: String?
    /// Why a past day did not load, by day; gone when that day is read again.
    private var dayErrors: [PkLocalDate: String] = [:]
    private(set) var doseDetails: [String: GooseDoseDetail] = [:]
    /// Dose pages read from the selected past day, keyed by source, day and compound (`dayDetailKey`).
    private(set) var dayDoseDetails: [String: GooseDoseDetail] = [:]

    private(set) var twin = GooseTwinHost()
    private(set) var twinAtlas: ArgbPixels?
    private(set) var pondTiles: ArgbPixels?
    @ObservationIgnored private var spriteCache: (key: GooseColorRoles, mono: Bool, cache: GooseTwinSpriteCache)?
    @ObservationIgnored private var tileCache: (key: GooseColorRoles, cache: GoosePondTileCache)?

    /// True once a golden fixture is published: the fixture is the only day this launch has, so nothing refreshes,
    /// steps to another day or reads the (inert) store afterwards.
    @ObservationIgnored private(set) var pinnedFixture = false

    private(set) var pageOverride: PkLocalDate?
    private var pageDayBundle: GooseSnapshotBundle?
    @ObservationIgnored private var pageDayTask: Task<Void, Never>?

    @ObservationIgnored let liveActivity: GooseLiveActivityController
    @ObservationIgnored private let capture: () -> GooseClock.Snapshot
    @ObservationIgnored private var presentDay: PkLocalDate?
    @ObservationIgnored private var presentZone: TimeZone?
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    @ObservationIgnored private var dayTask: Task<Void, Never>?
    @ObservationIgnored private var widgetSync: Task<Void, Never>?
    @ObservationIgnored private var publishTask: Task<Void, Never>?
    @ObservationIgnored private var liveActivityGeneration: UInt64 = 0
    @ObservationIgnored private var commitObserver: Task<Void, Never>?
    @ObservationIgnored private var commitRefresh: Task<Void, Never>?
    @ObservationIgnored private var needsReplacementRead = false
    // Legacy id-only display callers see only the accepted bundle. A background read or a
    // draft in another session cannot change their names before publication.
    private nonisolated static let publishedCompounds = OSAllocatedUnfairLock(initialState: GooseCompoundResolver())

    private struct StoreKey: Equatable {
        let id: UUID
        let generation: UInt64
    }

    @ObservationIgnored private var lastStoreKey: StoreKey?
    @ObservationIgnored private var lastObservedRevision: UInt64?
    @ObservationIgnored private var lastCommitRefresh: ContinuousClock.Instant?
    /// Holds commits back while the scene is away from the foreground (`GooseCommitRebuildGate`).
    @ObservationIgnored private var rebuildGate = GooseCommitRebuildGate()
    /// A Live Activity this process started is running: commits then rebuild as in the foreground.
    @ObservationIgnored private var liveActivityRunning = false

    /// Reads again when the day turns at 04:00 or a due time passes, with the app left open.
    @ObservationIgnored private var nextRead: Task<Void, Never>?
    @ObservationIgnored private var clockObservers: [Task<Void, Never>] = []
    /// Waits out a span; a test passes its own.
    @ObservationIgnored var sleep: @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) }

    @ObservationIgnored var readContext: () -> EnvironmentContext
    @ObservationIgnored var awaitModeTransition: () async -> Void = {}
    /// Fills the sample again when its day is over, which reads everything anew. True when that begins.
    @ObservationIgnored var refillsSample: () -> Bool = { false }
    @ObservationIgnored var onCommitRefresh: (() -> Void)?

    var isRefreshInFlight: Bool { bundle == nil && refreshTask != nil }
    var currentRefreshTask: Task<Void, Never>? { refreshTask }
    var journalToday: PkLocalDate { today }
    var pageDay: PkLocalDate { pageOverride ?? (selectedDay == today ? journalToday : selectedDay) }
    var selectedBundle: GooseSnapshotBundle? { bundle(for: selectedDay) }
    var presentBundle: GooseSnapshotBundle? { bundle.flatMap { isShowable($0) ? $0 : nil } }
    var pageBundle: GooseSnapshotBundle? { bundle(for: pageDay) }
    var showsPastDay: Bool { pageDay < journalToday }

    init(liveActivity: GooseLiveActivityController,
         capture: @escaping () -> GooseClock.Snapshot, readContext: @escaping () -> EnvironmentContext) {
        self.liveActivity = liveActivity
        self.capture = capture
        self.readContext = readContext
        let day = capture().logicalDate
        today = day
        selectedDay = day
    }

    deinit {
        widgetSync?.cancel()
        commitObserver?.cancel()
        commitRefresh?.cancel()
        refreshTask?.cancel()
        dayTask?.cancel()
        pageDayTask?.cancel()
        publishTask?.cancel()
        nextRead?.cancel()
        clockObservers.forEach { $0.cancel() }
    }

    func setLoadError(_ error: String?) {
        loadError = error
    }

    func cancelInFlightForModeSwitch() {
        refreshTask?.cancel()
        dayTask?.cancel()
        pageDayTask?.cancel()
        publishTask?.cancel()
    }

    /// Other stores show from now on. Nothing that was read from the last ones stays, nor the goose that lived on them. The chosen
    /// day does: it is read anew.
    func forgetBundles() {
        cancelInFlightForModeSwitch()
        nextRead?.cancel()
        commitRefresh?.cancel()
        (refreshTask, dayTask, pageDayTask, nextRead, commitRefresh) = (nil, nil, nil, nil, nil)
        needsReplacementRead = false
        (bundle, dayBundle, pageDayBundle) = (nil, nil, nil)
        (doseDetails, dayDoseDetails) = ([:], [:])
        loadError = nil
        dayErrors = [:]
        lastStoreKey = nil
        Self.publishedCompounds.withLock { $0 = GooseCompoundResolver() }
        twin = GooseTwinHost()
    }

    func loadAtlases() async {
        (twinAtlas, pondTiles) = await Self.readAtlases()
    }

    nonisolated static func readAtlases() async -> (ArgbPixels?, ArgbPixels?) {
        func load(_ name: String) -> ArgbPixels? {
            Bundle.main.url(forResource: name, withExtension: "png", subdirectory: "Twin")
                .flatMap { GooseRaster.loadAtlasPng(url: $0) }
        }
        return (load("goose_twin_atlas"), load("goose_pond_tiles"))
    }

    func refresh() {
        let ctx = readContext()
        guard ctx.permitsReads, !ctx.isSwitchingSample, !pinnedFixture, !refillsSample() else { return }
        needsReplacementRead = false
        let time = capture()
        followToday(time)
        observeClock()
        scheduleNextRead(due: nil, sample: time)
        refreshTask?.cancel()
        let store = ctx.store, zone = time.zone
        syncCompoundNames(for: store)
        presentZone = zone
        presentDay = time.calendarDate
        refreshTask = Task {
            do {
                let next = try await store.publication(sample: time)
                guard !Task.isCancelled, accepts(next, for: today) else { return }
                apply(next.bundle)
            } catch {
                guard !Task.isCancelled else { return }
                loadError = GooseJournalController.reason(error, otherwise: GooseRecordWords.notRead)
            }
            publishDoseWidget()
        }
        loadDay(time)
        loadPageDay(time)
    }

    func isPresent(_ bundle: GooseSnapshotBundle?) -> Bool {
        guard let bundle, selectedDay == today, let present = presentBundle else { return false }
        return bundle.mode == present.mode
    }

    private func bundle(for day: PkLocalDate) -> GooseSnapshotBundle? {
        // A fixture is one biological day. Its Trends window may end on the next civil day (fixture 05's 02:15 log:
        // biological 03-07, Trends through 03-08), so it is matched by the day it was published for, not by Trends.
        if pinnedFixture { return day == today ? bundle : nil }
        return [bundle, dayBundle, pageDayBundle].lazy.compactMap { $0 }
            .first { isShowable($0) && $0.trends.endDayIso == day.description }
    }

    /// Reading the value is pure. Admission, freshness and store identity belong to publication.
    nonisolated func read(_ context: ReadContext) -> DayState { context.day }

    private func accepts(_ next: GooseDayPublication, for day: PkLocalDate) -> Bool {
        let state = read(next.context), ctx = readContext()
        guard !ctx.isSwitchingSample, next.bundle.storesId == ctx.store.id,
              state.day.isoDate == day.description, next.range.contains(next.bundle.today.nowEpochSec),
              (next.mode == .sample) == ctx.inSample else { return false }
        guard ctx.store.revisions.revision == next.context.sessionRevision else {
            if rebuildGate.commit(at: ContinuousClock.now, liveActivityRunning: liveActivityRunning) == .rebuild {
                needsReplacementRead = true
                scheduleCommitRefresh()
            }
            return false
        }
        return isShowable(next.bundle)
    }

    /// What `day` has to show. A past day that is loading or failed says so; it is never filled with today.
    func read(_ day: PkLocalDate) -> GooseDayRead {
        if let bundle = bundle(for: day) { return .day(bundle) }
        return (day == today ? loadError : dayErrors[day]).map(GooseDayRead.failed) ?? .loading
    }

    /// Read from the stores that show, in the zone the phone is in. A read of others that lands late is dropped.
    private func isShowable(_ bundle: GooseSnapshotBundle) -> Bool {
        if pinnedFixture { return true }
        let ctx = readContext()
        return !ctx.isSwitchingSample && (bundle.storesId ?? ctx.store.id) == ctx.store.id
            && bundle.timeZone.identifier == capture().zone.identifier
    }

    private func stepped(_ day: PkLocalDate, _ delta: Int64, limit: PkLocalDate) -> PkLocalDate {
        PkLocalDate(epochDay: min(day.epochDay + delta, limit.epochDay))
    }

    func stepDay(_ delta: Int64) { selectDay(stepped(selectedDay, delta, limit: today)) }
    func resetToday() { selectDay(today) }

    func selectDay(_ requested: PkLocalDate) {
        guard !pinnedFixture else { return }
        let day = min(requested, today)
        guard day != selectedDay else { return }
        selectedDay = day
        // A day chosen on Today is the day Journal opens on, whatever its own arrows showed before (DOSES-050).
        leavePage()
        loadDay()
        if day == today, let bundle = presentBundle { twin.update(bundle: bundle) }
    }

    /// Promote the page's admitted snapshot without clearing the Journal date.
    /// A still-loading page must wake Timeline when its selected-day read arrives.
    func selectTimelineDay(_ day: PkLocalDate) {
        guard !pinnedFixture, day == pageDay, day != selectedDay else { return }
        let ready = pageBundle
        selectedDay = day
        dayTask?.cancel()
        pageDayTask?.cancel()
        pageDayTask = nil
        pageDayBundle = nil
        if let ready, day != today {
            publishDay(ready)
        } else {
            loadDay()
            if day == today, let bundle = presentBundle { twin.update(bundle: bundle) }
        }
    }

    private func loadDay(_ time: GooseClock.Snapshot? = nil) {
        dayTask?.cancel()
        dayTask = readDay(selectedDay, sample: time) { [weak self] in self?.publishDay($0) }
        if dayTask == nil { dayBundle = nil }
    }

    private func syncCompoundNames(for store: GooseStoreCoordinator) {
        let key = StoreKey(id: store.id, generation: store.admission.generation)
        guard key != lastStoreKey else { return }
        lastStoreKey = key
        Self.publishedCompounds.withLock { $0 = GooseCompoundResolver() }
    }

    private func readDay(_ day: PkLocalDate, sample: GooseClock.Snapshot?, publish: @escaping @MainActor (GooseSnapshotBundle) -> Void) -> Task<Void, Never>? {
        let store = readContext().store, time = sample ?? capture()
        guard day < time.logicalDate else { return nil }
        syncCompoundNames(for: store)
        dayErrors[day] = nil
        return Task {
            do {
                let next = try await store.publication(day: day, sample: time)
                guard !Task.isCancelled, accepts(next, for: day) else { return }
                publish(next.bundle)
            } catch {
                guard !Task.isCancelled else { return }
                dayErrors[day] = GooseJournalController.reason(error, otherwise: GooseRecordWords.notRead)
            }
        }
    }

    func publishDay(_ next: GooseSnapshotBundle) {
        guard isShowable(next), next.trends.endDayIso == selectedDay.description else { return }
        dayBundle = next
        bundleSerial += 1
        keepDayDetails(of: next)
        twin.update(bundle: next)
    }

    private func keepDayDetails(of next: GooseSnapshotBundle) {
        let shown = Set([selectedDay, pageDay].map { Self.dayDetailKey(next.mode, $0.description, "") })
        dayDoseDetails = dayDoseDetails.filter { key, _ in shown.contains { key.hasPrefix($0) } }
        dayDoseDetails[Self.dayDetailKey(next.mode, next.trends.endDayIso, next.doseDetail.snapshot.compoundId)] = next.doseDetail
    }

    func stepPage(_ delta: Int64) { selectPage(stepped(pageDay, delta, limit: journalToday)) }
    func resetPage() { selectPage(journalToday) }

    func leavePage() {
        pageOverride = nil
        pageDayTask?.cancel()
        pageDayTask = nil
        pageDayBundle = nil
    }

    private func selectPage(_ day: PkLocalDate) {
        guard !pinnedFixture, day != pageDay || pageOverride == nil else { return }
        pageOverride = day
        loadPageDay()
    }

    private func loadPageDay(_ time: GooseClock.Snapshot? = nil) {
        pageDayTask?.cancel()
        pageDayTask = nil
        guard let day = pageOverride, day != selectedDay else {
            pageDayBundle = nil
            return
        }
        pageDayTask = readDay(day, sample: time) { [weak self] in self?.publishPageDay($0) }
        if pageDayTask == nil { pageDayBundle = nil }
    }

    func publishPageDay(_ next: GooseSnapshotBundle) {
        guard isShowable(next), let day = pageOverride, next.trends.endDayIso == day.description else { return }
        pageDayBundle = next
        keepDayDetails(of: next)
    }

    @discardableResult
    func followToday(_ sample: GooseClock.Snapshot? = nil) -> Bool {
        let newToday = (sample ?? capture()).logicalDate
        guard newToday != today else { return false }
        pageOverride = pageOverride.map { Self.followToday(selected: $0, oldToday: today, newToday: newToday) }
        selectedDay = Self.followToday(selected: selectedDay, oldToday: today, newToday: newToday)
        today = newToday
        return true
    }

    nonisolated static func followToday(selected: PkLocalDate, oldToday: PkLocalDate, newToday: PkLocalDate) -> PkLocalDate {
        selected == oldToday || selected > newToday ? newToday : selected
    }

    /// The widget writes to the user's own journal, so while sample data shows there is nothing to read again: leaving it reads
    /// everything. Ends the stream and unregisters the Darwin observer when `deinit` cancels `widgetSync`.
    func observeWidgetWrites() {
        guard widgetSync == nil else { return }
        let changes = GooseDarwinSync.changes()
        widgetSync = Task { [weak self] in
            for await _ in changes {
                guard let self else { return }
                if !self.readContext().inSample { self.refresh() }
            }
        }
    }

    /// Reads again after a commit in the stores that show. Called again when others show.
    func observeStoreCommits() {
        commitObserver?.cancel()
        lastObservedRevision = nil
        let store = readContext().store
        commitObserver = Task { [weak self] in
            let changes = await store.storeCommits()
            for await revision in changes {
                guard let self, !Task.isCancelled else { return }
                self.storeCommitted(revision)
            }
        }
    }

    func checkLatestCommitOnForeground() {
        let store = readContext().store
        Task { [weak self] in
            let commits = await store.storeCommits()
            var iterator = commits.makeAsyncIterator()
            if let revision = await iterator.next() { self?.storeCommitted(revision) }
        }
    }

    func checkCivilDayRollOnForeground() -> Bool {
        let sample = capture()
        let civilRolled = presentDay != sample.calendarDate
        let zoneChanged = presentZone?.identifier != sample.zone.identifier
        return followToday(sample) || civilRolled || zoneChanged
    }

    /// True while store commits rebuild the bundle as in the foreground (`GooseCommitRebuildGate.isActive`).
    var rebuildsLikeForeground: Bool { rebuildGate.isActive }

    /// The scene became active or left the foreground. Back in the foreground, a commit held back while away rebuilds
    /// the bundle once.
    func sceneActivityChanged(isActive: Bool) {
        guard rebuildGate.sceneChanged(isActive: isActive, at: ContinuousClock.now), !pinnedFixture else { return }
        scheduleCommitRefresh()
    }

    private func storeCommitted(_ revision: UInt64) {
        defer { lastObservedRevision = revision }
        guard let lastObservedRevision, lastObservedRevision != revision, commitRefresh == nil else { return }
        guard rebuildGate.commit(at: ContinuousClock.now, liveActivityRunning: liveActivityRunning) == .rebuild else { return }
        scheduleCommitRefresh()
    }

    /// One bundle rebuild at most every 2 s, however many commits arrive meanwhile.
    private func scheduleCommitRefresh() {
        guard commitRefresh == nil else { return }
        commitRefresh = Task { [weak self] in
            let clock = ContinuousClock()
            if let last = self?.lastCommitRefresh { try? await clock.sleep(until: last.advanced(by: .seconds(2))) }
            guard let self, !Task.isCancelled else { return }
            self.commitRefresh = nil
            self.lastCommitRefresh = clock.now
            self.refresh()
            self.onCommitRefresh?()
        }
    }

    func privacyChanged() {
        let ctx = readContext()
        guard !ctx.inSample, !ctx.isSwitchingSample else { return }
        let prefs = ctx.widgetSession?.prefs ?? GooseDosePrefs(defaults: ctx.defaults)
        prefs.enforcePrivacy()
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
        if prefs.hideCompoundNames {
            liveActivityGeneration += 1
            let generation = liveActivityGeneration, now = capture().instant
            Task { await liveActivity.sync(.unavailable, now: now, generation: generation) }
        }
        publishDoseWidget()
    }

    /// The widget and the Live Activity follow the user's own doses, and only those: they are built from the user's stores, by name,
    /// and never while sample data shows. What was published stands meanwhile.
    func publishDoseWidget() {
        let ctx = readContext()
        guard !ctx.inSample, !ctx.isSwitchingSample, ctx.permitsPublication else { return }
        publishTask?.cancel()
        liveActivityGeneration += 1
        let generation = liveActivityGeneration
        publishTask = Task { await publishDoseWidgetNow(generation: generation) }
    }

    private func publishDoseWidgetNow(generation: UInt64) async {
        let ctx = readContext()
        guard !ctx.inSample, !Task.isCancelled else { return }
        let prefs = ctx.widgetSession?.prefs ?? GooseDosePrefs(defaults: ctx.defaults)
        guard let issued = prefs.externalGeneration else { return }
        let time = capture()
        let storeGeneration = ctx.liveStore.admission.generation
        func current() -> Bool {
            let latest = readContext()
            return !Task.isCancelled && generation == liveActivityGeneration && !latest.inSample &&
                !latest.isSwitchingSample && latest.permitsPublication && prefs.externalGeneration == issued &&
                ctx.liveStore.admission.isCurrent(storeGeneration)
        }
        guard current() else { return }
        if await ctx.liveStore.publishDoseWidget(prefs, sample: time) {
            WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
        }
        guard current() else { return }
        let read = await ctx.liveStore.liveActivityPayload(prefs, sample: time)
        guard current() else { return }
        let safe: GooseLiveActivityRead
        if case .payload(let payload) = read, prefs.hideCompoundNames {
            safe = .payload(payload?.presented(hidden: true, isStale: false))
        } else { safe = read }
        await liveActivity.sync(safe, now: time.instant, generation: generation)
        liveActivityRunning = await liveActivity.current != nil
    }

    func settle() async {
        await awaitModeTransition()
        while true {
            let present = refreshTask, selected = dayTask, page = pageDayTask
            await present?.value
            await selected?.value
            await page?.value
            // A rejected publication can finish before the throttled rebuild installs its
            // replacement tasks. Ordinary commit notifications needn't hold up a successful read.
            if needsReplacementRead, let replacement = commitRefresh {
                await replacement.value
                continue
            }
            if present == refreshTask, selected == dayTask, page == pageDayTask { return }
        }
    }

    private func apply(_ next: GooseSnapshotBundle) {
        Self.publishedCompounds.withLock { $0 = next.compounds }
        bundle = next
        bundleSerial += 1
        loadError = nil
        doseDetails = [next.doseDetail.snapshot.compoundId: next.doseDetail]
        // The goose belongs to the day on the page; a new read of today does not take it back from a past day.
        if selectedDay == today { twin.update(bundle: next) }
        scheduleNextRead(due: next.nextDueChangeSec)
    }

    /// One read at the next 04:00, or at the next due time if that is sooner.
    private func scheduleNextRead(due: Int64?, sample: GooseClock.Snapshot? = nil) {
        nextRead?.cancel()
        nextRead = nil
        guard !pinnedFixture else { return }
        let time = sample ?? capture(), clock = time.epochSeconds
        let turn = GooseStoreCoordinator.lastSecond(of: today, time.zone) + 1
        guard let at = [turn, due].compactMap({ $0 }).filter({ $0 > clock }).min() else { return }
        let wait = self.sleep
        nextRead = Task { [weak self] in
            guard (try? await wait(.seconds(at - clock))) != nil, !Task.isCancelled else { return }
            self?.refresh()
        }
    }

    /// A new time zone, or a clock set by hand, moves the day: read again at once.
    private func observeClock() {
        guard clockObservers.isEmpty else { return }
        clockObservers = [Notification.Name.NSSystemTimeZoneDidChange, UIApplication.significantTimeChangeNotification].map { name in
            Task { [weak self] in
                for await _ in NotificationCenter.default.notifications(named: name).map({ _ in () }) {
                    guard let self else { return }
                    // What happened before a flight stays on the day of the place where it happened.
                    await GooseWhoopStoreHandle.shared.followZone()
                    self.refresh()
                }
            }
        }
    }

    // MARK: Sprites, Fields, Micro-traces, Dose Detail, Names

    func sprites(_ theme: GooseSwiftUITheme) -> GooseTwinSpriteCache? {
        guard let twinAtlas else { return nil }
        let mono = readContext().monoTint
        if let hit = spriteCache, hit.key == theme.roles, hit.mono == mono { return hit.cache }
        let cache = GooseTwinSpriteCache(atlas: twinAtlas, roles: theme.roles, mono: mono)
        spriteCache = (theme.roles, mono, cache)
        return cache
    }

    func tiles(_ theme: GooseSwiftUITheme) -> GoosePondTileCache? {
        guard let pondTiles else { return nil }
        if let hit = tileCache, hit.key == theme.roles { return hit.cache }
        let cache = GoosePondTileCache(tiles: pondTiles, roles: theme.roles)
        tileCache = (theme.roles, cache)
        return cache
    }

    func loadMicroTraces(
        for bundle: GooseSnapshotBundle,
        windowStartSec: Int64
    ) async -> (primary: MicroNightTrace, compare: MicroNightTrace?) {
        guard !pinnedFixture else {
            let empty = MicroNightTrace(
                title: bundle.today.dayIso,
                subtitle: "",
                windowStartSec: windowStartSec,
                beats: [],
                gaps: [],
                epochs: [],
                hrPerMin: [],
                clearance: nil,
                summaryRmssdMs: nil,
                isDemo: false
            )
            return (empty, nil)
        }
        return await readContext().store.completeMicroTraces(bundle: bundle, windowStartSec: windowStartSec)
    }

    nonisolated static func dayDetailKey(_ mode: GooseDataMode, _ dayIso: String, _ compoundId: String) -> String {
        "\(mode)|\(dayIso)|\(compoundId)"
    }

    func doseDetail(_ compoundId: String) -> GooseDoseDetail? {
        guard let page = pageBundle else { return nil }
        return showsPastDay ? dayDoseDetails[Self.dayDetailKey(page.mode, page.trends.endDayIso, compoundId)] : doseDetails[compoundId]
    }

    func loadDoseDetail(_ compoundId: String) async {
        guard let page = pageBundle, doseDetail(compoundId) == nil else { return }
        if pinnedFixture {
            // A compound the fixture pins no dose page for gets an honest empty page, never the seeded scenario's.
            let start = page.inputs.doseDetail.startDayIso
            doseDetails[compoundId] = GooseDoseDetail(
                golden: DoseDetailSnapshot(compoundId: compoundId, startDayIso: start, days: 0, tabs: [], kde: nil,
                                           impact: [], byAdjustedP: []), startDayIso: start)
            return
        }
        let key = Self.dayDetailKey(page.mode, page.trends.endDayIso, compoundId)
        // Made from what the page itself was read from, so a past day holds nothing that came after it.
        guard let resolved = page.inputs.resolvedMetrics, let start = PkLocalDate(iso: page.inputs.doseDetail.startDayIso) else { return }
        let isoDays = (0..<page.inputs.doseDetail.doseTaken.count).map { start.plusDays(Int64($0)).description }
        let behaviours = GooseLiveInputs.doseDetailBehaviours(from: page.inputs.journalEntries, isoDays: isoDays)
        var input = GooseLiveInputs.doseDetailInputs(
            compoundId: compoundId, doses: page.inputs.today.doses, isoDays: isoDays,
            resolved: resolved, behaviours: behaviours, zone: page.inputs.today.zone.pkZone)
        // The page's own window, so its rest and sick days are these.
        input.daysLeftOut = page.inputs.doseDetail.daysLeftOut
        input.daysLeftOutUnread = page.inputs.doseDetail.daysLeftOutUnread
        do {
            let detail = try GooseDoseDetail.build(input)
            if showsPastDay { dayDoseDetails[key] = detail } else { doseDetails[compoundId] = detail }
        } catch {
            loadError = GooseJournalController.reason(error, otherwise: GooseRecordWords.notRead)
        }
    }

    /// The accepted snapshot resolves custom names and aliases before the catalogue.
    /// Never the id.
    nonisolated static func compoundName(_ id: String) -> String {
        publishedCompounds.withLock { $0 }.spec(id)?.name ?? CompoundName.unknown
    }

    /// Pure snapshot-scoped lookup: resolves `customs` first, then the catalogue, else "Unknown compound".
    nonisolated static func compoundName(_ id: String, customs: [PkCompoundSpec]) -> String {
        GooseCompoundResolver(customCompounds: customs).spec(id)?.name ?? CompoundName.unknown
    }

    func compoundColor(_ id: String, _ theme: GooseSwiftUITheme) -> Color? {
        guard let bundle, bundle.compoundSlots[GooseCompoundPalette.key(id)] != nil else { return nil }
        return Color(goose: bundle.compoundRGBA(id, theme.roles))
    }

    nonisolated static func unbrokenName(_ id: String) -> String {
        compoundName(id).replacingOccurrences(of: "-", with: "\u{2011}")
    }

    nonisolated static func unbrokenName(_ id: String, customs: [PkCompoundSpec]) -> String {
        compoundName(id, customs: customs).replacingOccurrences(of: "-", with: "\u{2011}")
    }

    nonisolated static func compoundShortName(_ id: String) -> String {
        shortName(id) { compoundName($0) }
    }

    nonisolated static func compoundShortName(_ id: String, customs: [PkCompoundSpec]) -> String {
        shortName(id) { compoundName($0, customs: customs) }
    }

    private nonisolated static func shortName(_ id: String, fallback: (String) -> String) -> String {
        let lower = id.trimmingCharacters(in: .whitespaces).lowercased()
        switch lower {
        case "bpc_157", "bpc157": return "BPC-157"
        case "l_theanine", "l-theanine": return "L-Theanine"
        case "vitamin_d3": return "Vitamin D3"
        case "rhodiola_rosea": return "Rhodiola"
        default: break
        }
        let spec = PkCompoundCatalog.findByIdOrAlias(id)
        switch spec?.id {
        case "ethanol": return "Alcohol"
        case "melatonin_ir": return "Melatonin IR"
        case "melatonin_er": return "Melatonin ER"
        case "semaglutide_sc": return "Sema SC"
        case "semaglutide_oral": return "Sema oral"
        case "tirzepatide_sc": return "Tirzepatide"
        case "liraglutide_sc": return "Liraglutide"
        case "magnesium_glycinate": return "Mg glycinate"
        case "magnesium_l_threonate": return "Mg threonate"
        case "creatine_monohydrate": return "Creatine"
        case "electrolytes_sodium": return "Electrolytes"
        default:
            let name = fallback(id)
            return name.components(separatedBy: " (").first.flatMap { $0.isEmpty ? nil : $0 } ?? name
        }
    }
}

extension GooseSnapshotStore {
    /// Publishes a golden fixture as the one bundle every screen renders.
    ///
    /// Nothing is read and nothing is scheduled: the bundle is the file's own snapshots, the selected day is the
    /// fixture's biological day, and the store never observes commits or asks for a refresh afterwards.
    func publishGoldenFixture(_ snapshot: GooseGoldenSnapshot) {
        let bundle = GooseSnapshotBundle(golden: snapshot)
        lastStoreKey = nil
        Self.publishedCompounds.withLock { $0 = bundle.compounds }
        if let day = PkLocalDate(iso: snapshot.biologicalDay) {
            today = day
            selectedDay = day
        }
        pinnedFixture = true
        self.bundle = bundle
        dayBundle = nil
        bundleSerial += 1
        loadError = nil
        // Every dose page the fixture pins, so a dose page reads the file rather than a seeded scenario.
        doseDetails = Dictionary(snapshot.doseDetails.map {
            ($0.compoundId, GooseDoseDetail(golden: $0, startDayIso: snapshot.biologicalDay))
        }, uniquingKeysWith: { first, _ in first })
        // The Pixel Goose reads Today's numbers from the twin host: dress it from the fixture's own snapshot.
        twin.update(bundle: bundle)
    }

    /// Publishes a strict `schemaVersion = 4` golden fixture as the one bundle every screen renders, preserving
    /// `ChannelMembershipV4`, `TrendsSnapshotV4` (`measuredMask`), `ProgramRollupSnapshotV4`, and `DoseDetailSnapshotV4`.
    func publishGoldenFixtureV4(_ snapshot: GooseGoldenSnapshotV4) {
        let bundle = GooseSnapshotBundle(goldenV4: snapshot)
        lastStoreKey = nil
        Self.publishedCompounds.withLock { $0 = bundle.compounds }
        if let day = PkLocalDate(iso: snapshot.biologicalDay) {
            today = day
            selectedDay = day
        }
        pinnedFixture = true
        self.bundle = bundle
        dayBundle = nil
        bundleSerial += 1
        loadError = nil
        // Populate `doseDetails` from the fixture's decoded bundle metadata without reading any store.
        if !bundle.doseDetail.snapshot.compoundId.isEmpty {
            doseDetails = [bundle.doseDetail.snapshot.compoundId: bundle.doseDetail]
        } else {
            doseDetails = [:]
        }
        twin.update(bundle: bundle)
    }
}
