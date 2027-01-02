@preconcurrency import CoreBluetooth
import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import GooseScreens
import enum StrandCore.GoalPreferences
import struct StrandCore.RawHistoryArchive
import enum StrandCore.StrapFrameOrigin
import SwiftUI
import Testing
import UIKit
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

/// A fresh, switchable live session. The readers and writers use the same two scratch handles and clock.
@MainActor
func withCaptureTestSession(
    now: Date, zone: TimeZone,
    _ exercise: @MainActor (GooseAppModel, WhoopStore, SqliteBiohackStore) async throws -> Void
) async throws {
    let files = try GooseBackupExportTests.Scratch()
    let suite = "goose.tests.capture.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let previousPages = GoalPreferences.standard
    let previousFiles = GooseInSample.files
    let previousSampleGates = GooseBleSafetyGates.isSampleMode
    defer {
        GooseBleSafetyGates.setSampleMode(previousSampleGates)
        if GoalPreferences.standard === defaults { GoalPreferences.standard = previousPages }
        if GooseInSample.files == .folder(files.root) { GooseInSample.files = previousFiles }
        defaults.removePersistentDomain(forName: suite)
    }
    let seconds = Int64(now.timeIntervalSince1970)
    let ledger = GooseOffloadLedger { files.root.appendingPathComponent("revision.json") }
    let store = GooseStoreCoordinator(
        whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: files.corePath, clockNowMs: { seconds * 1_000 }) },
        openBiohack: {
            try SqliteBiohackStore(path: files.journalPath, zone: .timeZone(zone), clock: { seconds },
                                   observesSuspensionNotifications: false)
        },
        offloadLedger: ledger, admission: GooseWriterAdmission(), revisions: GooseStoreRevisions(),
        sessionClock: .fixed(instant: now, zone: zone)
    )
    let analysis = GooseAnalysisRunner(store: store, ledger: ledger, body: {
        GooseBody.entered([defaults], sample: store.sessionClock.snapshot())
    })
    let model = GooseAppModel(
        arguments: ["Goose"], defaults: defaults, store: store,
        liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
        readHealth: { .notRequested }, requestHealth: { .notRequested }, analysis: analysis,
        backupStagingRoot: files.staging, ownPages: defaults, ownFiles: .folder(files.root),
        sampleRoot: files.root.appendingPathComponent("sample", isDirectory: true)
    )
    func close() async throws {
        model.exitSample()
        await model.settle()
        await model.settlePresence()
        await model.launchSweep?.value
        await analysis.settle()
        try await store.closeForGood()
    }
    do {
        await model.start()
        await model.settlePresence()
        try #require(model.arrival == .setup && !model.consentAccepted && !model.onboardingCompleted)
        #expect(model.presentBundle == nil)
        let refused = GooseCaptureWriteGate()
        #expect(refused.context(for: .present(.live), in: model) == nil)
        model.acceptConsent()
        #expect(model.arrival == .setup, "Empty stores still need completed Setup")
        model.completeOnboarding()
        await model.settle()
        try #require(model.consentAccepted && model.onboardingCompleted && model.arrival == .shell)
        let bundle = try #require(model.presentBundle)
        try #require(bundle.storesId == store.id && bundle.today.nowEpochSec == seconds && bundle.timeZone == zone)
        #expect(refused.context(for: .present(.live), in: model) == nil, "Admission cannot revive a rejected sheet")
        let (whoop, journal) = try await store.withBothStores { whoop, journal, _ in (whoop, journal) }
        try await exercise(model, whoop, journal)
    } catch {
        try await close()
        throw error
    }
    try await close()
}

/// Screen contracts: the BLE safety gates (D43-1/2), the piezo guard (D44-1), the plist literals (D43-3), and the
/// composition root building every screen's snapshot off the main actor from the sample person's stores.
@Suite(.serialized)
struct GooseScreensContractTests {
    // MARK: D43-1 / D43-2

    static let forbidden: [UInt8] = [25, 29, 32, 33, 36, 37, 38, 45, 83, 99, 142, 143, 144, 155, 156, 157, 158, 159]

    @Test func historyAckIsRefusedByDefaultAndSentOnlyWhenEnabled() {
        #expect(GooseBleSafetyGates.historyAckOffered)
        let off = GooseBleSafetyGates()
        #expect(!off.historyAckEnabled && off.historyAck == nil)
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: off) == "history acknowledgement is off")
        #expect(GooseBleSendPolicy.refusal(opcode: WhoopCommand.historicalDataResult.rawValue, gates: off) != nil)
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: GooseBleSafetyGates(historyAckEnabled: true)) == nil)

        // Injectable offer gate: while withheld (`historyAckOffered = false`), even a stored yes is refused.
        let wasOffered = GooseBleSafetyGates.historyAckOffered
        defer { GooseBleSafetyGates.historyAckOffered = wasOffered }
        GooseBleSafetyGates.historyAckOffered = false
        #expect(!GooseBleSafetyGates(historyAckEnabled: true).historyAckEnabled)
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: GooseBleSafetyGates(historyAckEnabled: true)) == "history acknowledgement is off")
        GooseBleSafetyGates.historyAckOffered = true

        // The persistent opt-in does not open the ack, and the ack opt-in opens nothing else.
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: GooseBleSafetyGates(persistentStrapWritesEnabled: true)) != nil)
        #expect(GooseBleSendPolicy.refusal(opcode: 77, gates: GooseBleSafetyGates(historyAckEnabled: true)) != nil)
    }

    @Test func forbiddenOpcodesStayRefusedWhateverTheGates() {
        let open = GooseBleSafetyGates(historyAckEnabled: true, persistentStrapWritesEnabled: true)
        for opcode in Self.forbidden {
            #expect(GooseBleSendPolicy.refusal(opcode: opcode, gates: open, isVerifiedDisableWrite: true)?.contains("forbidden") == true,
                    "\(opcode)")
        }
        #expect(GooseBleSendPolicy.forbiddenOpcodes == Set(Self.forbidden))
    }

    @Test func persistentWritesNeedTheOptInExceptTheVerifiedDisable() {
        let off = GooseBleSafetyGates()
        #expect(GooseBleSendPolicy.persistentSettingWrites == [77, 119, 120, 140])
        for opcode: UInt8 in [77, 119, 120, 140] {
            #expect(GooseBleSendPolicy.refusal(opcode: opcode, gates: off) == "persistent strap setting writes are off", "\(opcode)")
            #expect(GooseBleSendPolicy.refusal(opcode: opcode, gates: GooseBleSafetyGates(persistentStrapWritesEnabled: true)) == nil)
        }
        // Android `isVerifiedSafeStopOrRestore`: only the 120 undo a disable run is walking passes with the opt-in off.
        #expect(GooseBleSendPolicy.refusal(opcode: 120, gates: off, isVerifiedDisableWrite: true) == nil)
        for opcode: UInt8 in [77, 119, 140] {
            #expect(GooseBleSendPolicy.refusal(opcode: opcode, gates: off, isVerifiedDisableWrite: true) != nil)
        }
        // Ordinary commands are untouched.
        for command: WhoopCommand in [.toggleRealtimeHR, .getBatteryLevel, .setClock, .sendHistoricalData] {
            #expect(GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: off) == nil)
        }
        #expect(WhoopCommand.setAdvertisingNameHarvard.rawValue == 77 && WhoopCommand.setDeviceConfig.rawValue == 119)
    }

    @Test func gatesDefaultOffAndPersist() throws {
        let suite = "goose.tests.gates.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        #expect(GooseBleSafetyGates(defaults: defaults) == GooseBleSafetyGates())
        GooseBleSafetyGates(historyAckEnabled: true, persistentStrapWritesEnabled: false).save(to: defaults)
        #expect(defaults.bool(forKey: "goose.ble.history_ack_enabled"))
        #expect(GooseBleSafetyGates(defaults: defaults) == GooseBleSafetyGates(historyAckEnabled: true))
    }

    /// strap-44a: the question has three states. Nobody having answered counts as off, and only an answer is written.
    @Test func theStrapMemoryQuestionStaysOpenUntilSomebodyAnswers() throws {
        let suite = "goose.tests.strapMemory.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        var gates = GooseBleSafetyGates(defaults: defaults)
        #expect(gates.historyAck == nil && !gates.historyAckEnabled)
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: gates) != nil)

        // The other switch does not answer it.
        gates.persistentStrapWritesEnabled = true
        gates.save(to: defaults)
        #expect(GooseBleSafetyGates(defaults: defaults).historyAck == nil)

        gates.historyAckEnabled = false
        gates.save(to: defaults)
        #expect(GooseBleSafetyGates(defaults: defaults).historyAck == false)
    }

    /// strap-88: before the question existed, a tap on the other switch stored an "off" for this one. It is asked all the same,
    /// nothing is told to the strap meanwhile, and an "on" from then stands.
    @Test func anOffThatNobodyAnsweredIsAskedOnce() throws {
        let suite = "goose.tests.strapMemory.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(false, forKey: "goose.ble.history_ack_enabled")
        defaults.set(true, forKey: "goose.ble.persistent_writes_enabled")
        var gates = GooseBleSafetyGates(defaults: defaults)
        #expect(gates.historyAck == nil && !gates.historyAckEnabled && gates.persistentStrapWritesEnabled)
        gates.historyAckEnabled = false
        gates.save(to: defaults)
        #expect(GooseBleSafetyGates(defaults: defaults).historyAck == false)

        defaults.removeObject(forKey: "goose.ble.history_ack_answered")
        defaults.set(true, forKey: "goose.ble.history_ack_enabled")
        #expect(GooseBleSafetyGates(defaults: defaults).historyAck == true)
    }

    /// The two ways out ask the gate before anything else: with no strap linked, what is refused is refused by the gate and not
    /// for want of a strap. `BLEManager.send` is the one way out for every command, and history has a gate of its own before it.
    @Test @MainActor func bleManagerEnforcesTheGatesAtEverySite() {
        let state = LiveState(), ble = BLEManager(state: state, deviceId: "gates", collector: nil)
        for command: WhoopCommand in [.historicalDataResult, .setAdvertisingNameHarvard, .setDeviceConfig] {
            #expect(!ble.send(command))
            #expect(state.log.last?.contains("send(\(command.label)) refused") == true, "\(command)")
        }
        #expect(!ble.send(.getBatteryLevel))
        #expect(state.log.last?.contains("ignored") == true, "an ordinary command did not come to the link")

        var sent: [WhoopCommand] = []
        ble.offload.onSend = { command, _, _ in sent.append(command); return true }
        ble.offload.ackHistoricalChunk(trim: 1, endData: [1, 0, 0, 0, 0, 0, 0, 0])
        #expect(sent.isEmpty && state.log.last?.contains("history acknowledgement is off") == true)
    }

    // MARK: D44-1

    @Test func piezoParamsMustBeFiniteAndRenderable() async {
        #expect(GoosePiezoPlayer.isPlayable(PiezoSynthParams()))
        #expect(GoosePiezoPlayer.isPlayable(PiezoSynthParams(durationMs: 900, fStartHz: 2_000, fPeakHz: 4_000, fEndHz: 10)))
        for bad in [Float.nan, .infinity, -.infinity] {
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(fStartHz: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(fPeakHz: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(fEndHz: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(peakFrac: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(dutyCycle: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(formantMix: bad)))
            #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(peakGain: bad)))
        }
        #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(fPeakHz: 0)))
        #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(fPeakHz: 20_000))) // above Nyquist at 22,050 Hz
        #expect(!GoosePiezoPlayer.isPlayable(PiezoSynthParams(peakGain: 1.5)))

        // Positive: synthesize a bounded finite chirp into an in-memory PCM sink (no hardware audio output)
        // and verify stopAll() releases/invalidates the active playback epoch.
        let validChirp = PiezoSynthParams(durationMs: 120, fStartHz: 880, fPeakHz: 1_320, fEndHz: 660, peakGain: 0.4)
        #expect(GoosePiezoPlayer.isPlayable(validChirp))
        let pcm = GoosePiezoSynth.synthesizePcm16(.unlockChirp, custom: validChirp)
        #expect(!pcm.isEmpty)
        let peakAbs = pcm.map { abs(Int($0)) }.max() ?? 0
        #expect(peakAbs > 0 && peakAbs <= Int((0.45 * 32_767.0).rounded(.up)))

        let player = GoosePiezoPlayer()
        let activeEpoch = player.playbackEpoch
        #expect(await player.playPhaseBeat(isPrimary: true, soundEnabled: false, hapticsEnabled: false, epoch: activeEpoch))
        await player.stopAll()
        #expect(player.playbackEpoch > activeEpoch)
        #expect(await player.playPhaseBeat(isPrimary: true, soundEnabled: false, hapticsEnabled: false, epoch: activeEpoch) == false)

        // Negative control: inject a non-finite pitch while idle; it produces zero scheduled frames and leaves the player usable.
        let nonFinite = PiezoSynthParams(fPeakHz: .nan)
        await player.play(.crankClick, custom: nonFinite, soundEnabled: false, hapticsEnabled: false)
        let nextEpoch = player.playbackEpoch
        await player.play(.crankClick, custom: validChirp, soundEnabled: false, hapticsEnabled: false)
        #expect(await player.playPhaseBeat(isPrimary: false, soundEnabled: false, hapticsEnabled: false, epoch: nextEpoch))
    }

    // MARK: D43-3

    @MainActor
    @Test func backgroundTaskIdsAreFixedLowercaseLiterals() async throws {
        let info = try #require(Bundle.main.infoDictionary)
        let ids = try #require(info["BGTaskSchedulerPermittedIdentifiers"] as? [String])
        #expect(!ids.isEmpty)
        for id in ids {
            #expect(!id.contains("$("), "\(id)")
            #expect(id == id.lowercased() && id.hasPrefix("io.github.creasybear.goose."), "\(id)")
        }
        #expect(ids == [HealthWritebackBackgroundScheduler.taskIdentifier])
        #expect(HealthWritebackBackgroundScheduler.taskIdentifier == "io.github.creasybear.goose.healthwriteback")

        // Isolated registrar and pending task queue verifying single registration, scheduling, and identifier-matched delivery.
        final class IsolatedBgQueue {
            private var handlers: [String: @MainActor () async -> Bool] = [:]
            private(set) var pendingIds: [String] = []

            func register(identifier: String, perform operation: @escaping @MainActor () async -> Bool) {
                handlers[identifier] = operation
            }

            func schedule(identifier: String) {
                pendingIds.removeAll { $0 == identifier }
                pendingIds.append(identifier)
            }

            @MainActor
            func deliver(identifier: String) async -> Bool? {
                guard let idx = pendingIds.firstIndex(of: identifier),
                      let handler = handlers[identifier] else {
                    return nil
                }
                pendingIds.remove(at: idx)
                return await handler()
            }
        }

        let queue = IsolatedBgQueue()
        var invocations = 0
        queue.register(identifier: HealthWritebackBackgroundScheduler.taskIdentifier) {
            invocations += 1
            return true
        }
        queue.schedule(identifier: HealthWritebackBackgroundScheduler.taskIdentifier)
        #expect(queue.pendingIds == ["io.github.creasybear.goose.healthwriteback"])

        // Negative control: delivering a different identifier triggers zero invocations and keeps the pending task intact.
        let mismatched = await queue.deliver(identifier: "io.github.creasybear.goose.rescore")
        #expect(mismatched == nil && invocations == 0)
        #expect(queue.pendingIds == ["io.github.creasybear.goose.healthwriteback"])

        // Positive: delivering the registered identifier invokes the handler once and drains the pending entry.
        let delivered = await queue.deliver(identifier: HealthWritebackBackgroundScheduler.taskIdentifier)
        #expect(delivered == true && invocations == 1 && queue.pendingIds.isEmpty)
    }

    // MARK: Composition root

    @Test func theSamplePersonBuildsEveryScreen() async throws {
        let bundle = try await SamplePerson.bundle()
        // Read as the user's own data is: nothing below the switch knows that it is a sample.
        #expect(bundle.mode == .live && bundle.today.dayIso == SamplePerson.day.description && !bundle.isPastDay)
        #expect(!bundle.today.channels.isEmpty && !bundle.substances.rivers.isEmpty && !bundle.pkOverlay.lanes.isEmpty)
        #expect(bundle.inputs.foodDay.entries.count == 3 && bundle.food.totals.kcal == 1_170 && bundle.foodDay.energyKcal == 1_170)
        #expect(bundle.trends.series.count == GooseTrendMetric.allCases.count * TrendsSnapshot.windows.count)
        // D37 B6: the drawable tabs follow the snapshot's tab array, in order.
        #expect(bundle.doseDetail.tabs.map(\.metricKey) == bundle.doseDetail.snapshot.tabs.map(\.metricKey))
        #expect(bundle.doseDetail.tabs.map(\.metricKey) == ["hrv", "rhr", "sleep"])
        // Deterministic: a second filling and a second build give the same page. The ids of a take are made anew each time.
        let again = try await SamplePerson.stores().bundle()
        #expect(again.trends == bundle.trends && again.doseDetail.snapshot == bundle.doseDetail.snapshot)
        #expect(again.today.metrics == bundle.today.metrics && again.today.caffeine == bundle.today.caffeine)
        #expect(again.today.channels.map(\.compoundId) == bundle.today.channels.map(\.compoundId))
    }

    @Test func takeAndUndoMoveTheSlot() async throws {
        let now = SamplePerson.at(21, 35), stores = try await SamplePerson.stores(now: now), store = stores.coordinator
        let before = try await stores.bundle(now: now)
        let slot = try #require(before.today.dueCheckIns.first)
        let atMs = before.today.nowEpochSec * 1_000
        let vials = await SamplePerson.vials(for: [slot], in: before)
        let tap = try await store.takeDue([slot], vials: vials, shown: before.today.shownDoses, atMs: atMs)
        await #expect(throws: GooseTakeError.alreadyTaken) { try await store.takeDue([slot], vials: vials, shown: before.today.shownDoses, atMs: atMs) } // a double tap stores nothing
        let taken = try await stores.bundle(now: now)
        #expect(!taken.today.dueCheckIns.contains { $0.slotKey == slot.slotKey })
        #expect(try await store.undoTaken(tap, nowMs: atMs))
        let undone = try await stores.bundle(now: now)
        #expect(undone.today.dueCheckIns.contains { $0.slotKey == slot.slotKey })
    }

    @Test func foodWithCaffeineReachesTheRiver() async throws {
        let stores = try await SamplePerson.stores(), store = stores.coordinator
        let before = try await stores.bundle()
        let now = before.today.nowEpochSec
        try await store.logFood(GooseFoodEntry(id: "", loggedAtEpochSec: now, name: "Test lunch", kcal: 500, proteinG: 30, carbsG: 50,
                                               fatG: 15, alcoholG: 28))
        _ = try await store.log(GooseDoseRecord(id: "test-lunch-caffeine", compoundId: "caffeine", amount: 120, unit: .mg, takenAtEpochSec: now))
        let after = try await stores.bundle()
        #expect(after.food.macroRows.count == before.food.macroRows.count + 1)
        #expect(after.food.totals.alcoholG > before.food.totals.alcoholG)
        #expect(after.today.caffeine.atBedtimeMg > before.today.caffeine.atBedtimeMg) // a dose at "now" has not absorbed yet
        #expect(after.food.derived.contains { $0.compoundId == "ethanol" })
    }

    @MainActor
    @Test func doseDetailForAnyStackCompoundKeepsTabOrder() async throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.detail.\(UUID().uuidString)")))
        model.refresh()
        await model.settle()
        let bundle = try #require(model.presentBundle)
        let other = try #require(bundle.substances.rivers.map(\.compoundId).first { $0 != bundle.doseDetail.snapshot.compoundId })
        await model.loadDoseDetail(other)
        let detail = try #require(model.doseDetail(other))
        #expect(detail.snapshot.compoundId == other)
        #expect(detail.tabs.map(\.metricKey) == detail.snapshot.tabs.map(\.metricKey))
    }

    @MainActor
    @Test func appModelHonoursTheDemoSeedWithoutBluetooth() async throws {
        let suite = "goose.tests.model.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        let previousSampleGates = GooseBleSafetyGates.isSampleMode
        defer {
            GooseBleSafetyGates.setSampleMode(previousSampleGates)
            defaults.removePersistentDomain(forName: suite)
        }
        let model = SamplePerson.model(arguments: ["Goose"], defaults: defaults)
        #expect(model.demoForcedByLaunch && model.mode == .demo && !model.prefs.demoMode)
        #expect(model.bleGates == GooseBleSafetyGates()) // both strap opt-ins off on a fresh install
        model.refresh()
        await model.settle()
        #expect(model.bundle?.today.dayIso == SamplePerson.day.description && model.bundle?.storesId == model.store.id)
        #expect(model.strap == nil) // no BLEManager, so no Bluetooth prompt, at launch
        #expect(model.twin.plan != nil)
        let plain = GooseAppModel(arguments: ["Goose"], defaults: defaults)
        #expect(plain.mode == .live && !plain.demoForcedByLaunch)
        let persisted = (defaults.persistentDomain(forName: suite) ?? [:]) as NSDictionary
        plain.prefs.demoMode = true
        await plain.settle()
        let sample = try #require(plain.presentBundle)
        #expect(plain.mode == .demo && sample.storesId == plain.store.id)
        let dose = GooseDoseRecord(id: "sample-screen-dose", compoundId: PkCompoundCatalog.caffeine.id, amount: 25, unit: .mg,
                                   takenAtEpochSec: sample.today.nowEpochSec)
        #expect(await plain.logDose(dose, source: .demo)?.value == .saved)
        await plain.settle()
        #expect(plain.presentBundle?.inputs.today.doses.contains { $0.id == dose.id } == true)
        plain.prefs.demoMode = false
        plain.prefs.demoMode = true
        await plain.settle()
        #expect(plain.presentBundle?.inputs.today.doses.contains { $0.id == dose.id } == false)
        #expect((defaults.persistentDomain(forName: suite) ?? [:]) as NSDictionary == persisted)
        #expect(GooseAppModel(arguments: ["Goose"], defaults: defaults).mode == .live)
    }

    @MainActor
    @Test func honkStepsTheMachineBeforeTheCue() async throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.honk.\(UUID().uuidString)")))
        model.refresh()
        await model.settle()
        let before = try #require(model.twin.plan)
        model.twin.honk()
        let after = try #require(model.twin.plan)
        #expect(after.honkBurstActive || after.state != before.state || after.loop == .honkJump)
    }

    /// The live path from store rows: honest nils when the strap has nothing, real numbers when it does, and every
    /// screen still builds (no store is opened here; `GooseLiveInputs` is pure).
    @Test func liveInputsBuildFromStoreRowsAndStayHonestWhenEmpty() throws {
        let now = Date(timeIntervalSince1970: 1_795_000_000)
        let empty = GooseLiveInputs.make(.init(now: now, timeZone: .gmt, doses: [], schedules: [], food: [], metrics: []))
        #expect(empty.today.metrics.recoveryPct == nil && empty.today.metrics.hrvMs == nil)
        #expect(empty.doseDetail.doseTaken.allSatisfy { $0 == nil }) // no scored night is "not taken"
        #expect(empty.today.momentumDays.isEmpty) // no goals on iOS: no invented met/missed days
        let emptyBundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: empty)
        #expect(emptyBundle.today.channels.isEmpty && emptyBundle.food.macroRows.isEmpty && emptyBundle.food.aheiWeek == nil)

        let day: Int64 = 86_400
        let nowSec = Int64(now.timeIntervalSince1970)
        let doses = (0..<10).map {
            GooseDoseRecord(id: "c\($0)", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: nowSec - Int64($0) * day - 3_600)
        }
        let food = [GooseFoodEntry(id: "f1", loggedAtEpochSec: nowSec - 1_800, name: "Lunch", kcal: 600, proteinG: 30, carbsG: 60, fatG: 20)]
        let full = GooseLiveInputs.make(.init(now: now, timeZone: .gmt, doses: doses, schedules: [], food: food, metrics: []))
        #expect(full.doseDetail.compoundId == "caffeine" && full.foodDay.entries.count == 1)
        let bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: full)
        #expect(bundle.today.caffeine.activeNowMg > 0 && bundle.food.totals.kcal == 600)
    }

    /// Every screen's body runs in sample data without trapping, hosted in a real window and drawn with
    /// `drawHierarchy` so the UIKit-backed `NavigationStack` / `TabView` render too.
    @MainActor
    @Test func screensRenderInSampleData() async throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.render.\(UUID().uuidString)")))
        await model.start()
        await model.settle()
        let bundle = try #require(model.bundle)
        let pastTarget = GooseEntryTarget(source: .demo, pastDay: SamplePerson.day.plusDays(-1), zone: .current)
        let foodState = FoodDayState(
            generation: 1,
            sourceRevision: 1,
            dayISO: bundle.today.dayIso,
            zoneID: bundle.timeZone.identifier,
            source: "demo",
            missingReasons: [],
            mealIds: bundle.foodDay.mealIds,
            energyKcal: bundle.foodDay.energyKcal,
            proteinG: bundle.foodDay.proteinG,
            goalKcal: bundle.foodDay.goalKcal,
            mealTimesSec: bundle.foodDay.mealTimesSec,
            fedState: bundle.foodDay.fedState,
            traceEpochSec: bundle.foodDay.traceEpochSec,
            eatenKcal: bundle.foodDay.eatenKcal,
            burnedKcal: bundle.foodDay.burnedKcal,
            complete: bundle.foodDay.complete,
            undoTokens: bundle.foodDay.undoTokens
        )
        let capturePresentState = FoodCaptureState(
            generation: 1,
            sourceRevision: 1,
            dayISO: bundle.today.dayIso,
            zoneID: bundle.timeZone.identifier,
            source: "demo",
            missingReasons: [],
            draftId: "contract-capture",
            barcode: nil,
            requiresConsent: false,
            canSubmit: true,
            rankedIds: ["Chicken rice bowl"],
            portionsG: [350],
            sources: ["Recent"],
            warnings: []
        )
        let capturePastState = FoodCaptureState(
            generation: 1,
            sourceRevision: 1,
            dayISO: SamplePerson.day.plusDays(-1).description,
            zoneID: bundle.timeZone.identifier,
            source: "past_day",
            missingReasons: ["past_day"],
            draftId: "contract-capture-past",
            barcode: nil,
            requiresConsent: false,
            canSubmit: false,
            rankedIds: [],
            portionsG: [],
            sources: [],
            warnings: []
        )
        let screens: [(String, AnyView)] = [
            ("today", AnyView(TodayScreen())), ("doses", AnyView(DosesScreen())), ("food", AnyView(foodDayPage(foodState, send: { _ in }))),
            ("trends", AnyView(TrendsScreen())), ("more", AnyView(MoreScreen())),
            ("detail", AnyView(DoseDetailScreen(compoundId: bundle.doseDetail.snapshot.compoundId))),
            ("quickLog", AnyView(QuickLogSheet(target: .present(.demo)))), ("capture", AnyView(foodCapturePage(capturePresentState, send: { _ in }))),
            ("quickLogPast", AnyView(QuickLogSheet(target: pastTarget))), ("capturePast", AnyView(foodCapturePage(capturePastState, send: { _ in }))),
            ("pond", AnyView(PocketPondSheet())), ("shell", AnyView(RootTabView())),
        ]
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        defer { window.isHidden = true }
        for (name, screen) in screens {
            window.rootViewController = UIHostingController(rootView: NavigationStack { screen }
                .environment(model).environment(\.gooseTheme, model.theme))
            window.isHidden = false
            var drawn = false
            _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            }
            #expect(drawn, "\(name)")
        }
    }

    @MainActor
    @Test func problemLineAndSheetHandleZeroAndNarrowWidthsWithAndWithoutRetry() throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.problem.\(UUID().uuidString)")))
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        defer { window.isHidden = true }
        let retries: [(String, GooseAction?)] = [
            ("plain", nil),
            ("retry", GooseAction(label: "Try again") {}),
        ]
        for size in [DynamicTypeSize.large, .accessibility3] {
            for (kind, retry) in retries {
                let sheet = GooseSheet(title: "Log", dismiss: {}) {
                    GooseText("Body", role: .body)
                } footer: {
                    GooseProblemLine(text: GooseFormatter.journalNotRead, retry: retry)
                }
                .environment(model)
                .environment(\.gooseTheme, model.theme)
                .environment(\.dynamicTypeSize, size)
                let host = UIHostingController(rootView: sheet)
                window.rootViewController = host
                window.isHidden = false
                for width: CGFloat in [0, 24, 80, 390] {
                    window.frame = CGRect(x: 0, y: 0, width: width, height: 667)
                    host.view.frame = window.bounds
                    host.view.setNeedsLayout()
                    host.view.layoutIfNeeded()
                    let fitted = host.sizeThatFits(in: CGSize(width: width, height: 667))
                    #expect(fitted.width.isFinite && fitted.width >= 0 && fitted.height.isFinite && fitted.height >= 0,
                            "\(kind) at width \(width) \(size)")
                    if width > 0 {
                        var drawn = false
                        _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                            drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
                        }
                        #expect(drawn, "\(kind) draw at width \(width) \(size)")
                    }
                }
            }
        }
    }

    @Test func equalTimestampDosesTieBreakByCanonicalCompoundIdOnly() throws {
        let t1: Int64 = 1_795_000_000
        let t2: Int64 = t1 + 3_600
        func pk(_ id: String, _ compound: String, _ amount: Double, _ at: Int64) throws -> PkDoseInput {
            try PkDoseInput(id: id, compoundId: compound, quantity: DoseQuantity(amount, .mg), takenAtEpochSec: at,
                            route: .oral, formulation: .immediateRelease)
        }
        // Tied earliest timestamps with reversed row IDs and genuine catalog aliases ("rhodiola" -> "rhodiola_rosea",
        // "magnesium_bisglycinate" -> "magnesium_glycinate", "ozempic" -> "semaglutide_sc" where raw "ozempic" < "rhodiola_rosea"
        // but canonical "semaglutide_sc" > "rhodiola_rosea") resolve to the same canonical group order, while same-compound
        // dose sequences and distinct-time ordering remain untouched.
        let forward = [
            try pk("zzz-1", "rhodiola", 200, t1),
            try pk("ooo-1", "ozempic", 1, t1),
            try pk("aaa-1", "l_theanine", 200, t1),
            try pk("mmm-1", "magnesium_bisglycinate", 400, t1),
            try pk("zzz-2", "rhodiola_rosea", 100, t2),
            try pk("aaa-2", "l_theanine", 100, t2),
            try pk("bbb-1", "caffeine", 100, t2),
        ]
        let reversed = [
            try pk("001-m", "magnesium_glycinate", 400, t1),
            try pk("002-s", "semaglutide_sc", 1, t1),
            try pk("003-r", "rhodiola_rosea", 200, t1),
            try pk("004-t", "l_theanine", 200, t1),
            try pk("005-r2", "rhodiola", 100, t2),
            try pk("006-t2", "l_theanine", 100, t2),
            try pk("007-c", "caffeine", 100, t2),
        ]
        let g1 = GoosePkSampling.groupByCompound(forward)
        let g2 = GoosePkSampling.groupByCompound(reversed)
        #expect(g1.map(\.spec.id) == ["l_theanine", "magnesium_glycinate", "rhodiola_rosea", "semaglutide_sc", "caffeine"])
        #expect(g2.map(\.spec.id) == g1.map(\.spec.id))
        #expect(g1[0].doses.map { $0.quantity.amount } == [200, 100])
        #expect(g2[0].doses.map { $0.quantity.amount } == [200, 100])
        #expect(g1[2].doses.map { $0.quantity.amount } == [200, 100])
        #expect(g2[2].doses.map { $0.quantity.amount } == [200, 100])

        // Distinct timestamps in custom order are never reordered by compound ID.
        let distinctOrder = [
            try pk("d1", "rhodiola_rosea", 200, t2),
            try pk("d2", "caffeine", 100, t1),
        ]
        #expect(GoosePkSampling.groupByCompound(distinctOrder).map(\.spec.id) == ["rhodiola_rosea", "caffeine"])

        // TrendsSnapshot preserves higher dose-count priority, explicit overlay requests, and stored compoundPlaces slots,
        // while breaking equal-count equal-time ties deterministically across fresh row IDs.
        let now = Date(timeIntervalSince1970: TimeInterval(t2 + 3_600))
        let recordsA = [
            GooseDoseRecord(id: "a-rho", compoundId: "rhodiola_rosea", amount: 200, unit: .mg, takenAtEpochSec: t1),
            GooseDoseRecord(id: "z-the", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: t1),
            GooseDoseRecord(id: "c-1", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: t1 + 600),
            GooseDoseRecord(id: "c-2", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: t2),
        ]
        let recordsB = [
            GooseDoseRecord(id: "001-the", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: t1),
            GooseDoseRecord(id: "999-rho", compoundId: "rhodiola_rosea", amount: 200, unit: .mg, takenAtEpochSec: t1),
            GooseDoseRecord(id: "500-c1", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: t1 + 600),
            GooseDoseRecord(id: "501-c2", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: t2),
        ]
        var inputsA = GooseLiveInputs.make(.init(now: now, timeZone: .gmt, doses: recordsA, schedules: [], food: [], metrics: []))
        var inputsB = GooseLiveInputs.make(.init(now: now, timeZone: .gmt, doses: recordsB, schedules: [], food: [], metrics: []))
        let storedPlaces = ["rhodiola_rosea": 4, "l_theanine": 2, "caffeine": 1]
        inputsA.trends.compoundPlaces = storedPlaces
        inputsB.trends.compoundPlaces = storedPlaces
        let trendsA = try TrendsSnapshot.build(inputsA.trends)
        let trendsB = try TrendsSnapshot.build(inputsB.trends)
        #expect(trendsA == trendsB)
        let overlayIds = trendsA.overlays.filter { $0.days == TrendsSnapshot.windows[0] }.map(\.compoundId)
        #expect(overlayIds == ["caffeine", "l_theanine", "rhodiola_rosea"])
        #expect(trendsA.overlays.first { $0.compoundId == "rhodiola_rosea" }?.slot == 4)

        inputsA.trends.overlayCompoundIds = ["rhodiola_rosea", "caffeine"]
        let explicit = try TrendsSnapshot.build(inputsA.trends)
        #expect(explicit.overlays.filter { $0.days == TrendsSnapshot.windows[0] }.map(\.compoundId) == ["rhodiola_rosea", "caffeine"])
    }

    @MainActor
    @Test func captureWriteGatePinsSessionStoreAndGenerationAcrossSwitches() async throws {
        try await withCaptureTestSession(now: SamplePerson.now, zone: .current) { model, _, _ in
            try await checkCaptureWriteGate(model)
        }
    }

    @MainActor
    private func checkCaptureWriteGate(_ model: GooseAppModel) async throws {
        let liveBundle = try #require(model.presentBundle)
        #expect(model.mode == .live && liveBundle.storesId == model.store.id)

        // A sample target over a live session is rejected immediately.
        let wrongGate = GooseCaptureWriteGate()
        #expect(wrongGate.context(for: .present(.demo), in: model) == nil)
        #expect(GooseSlotContext(for: .present(.demo), in: model, gate: wrongGate) == nil)

        // A live sheet pins the live session, store ID, and generation, and invalidates irreversibly on entering sample
        // — even after switching back to live.
        let liveGate = GooseCaptureWriteGate()
        let pinnedLive = try #require(liveGate.context(for: .present(.live), in: model))
        #expect(pinnedLive.session == .live && pinnedLive.storesId == model.store.id)
        #expect(GooseSlotContext(for: .present(.live), in: model, gate: liveGate) != nil)

        model.prefs.demoMode = true
        await model.settle()
        #expect(model.mode == .demo && liveGate.context(for: .present(.live), in: model) == nil)

        // Sample capture targets (both .demo and bundle-derived .live) bind to the sample store and reject after leaving
        // or re-entering sample.
        let demoGate = GooseCaptureWriteGate()
        let demoBarGate = GooseCaptureWriteGate()
        let pinnedDemo = try #require(demoGate.context(for: .present(.demo), in: model))
        let pinnedDemoBar = try #require(demoBarGate.context(for: .present(.live), in: model))
        #expect(pinnedDemo.session == .demo && pinnedDemo == pinnedDemoBar && pinnedDemo.storesId == model.store.id)
        #expect(pinnedDemo.storesId != pinnedLive.storesId && pinnedDemo.generation != pinnedLive.generation)

        model.prefs.demoMode = false
        await model.settle()
        await model.settlePresence()
        await model.settle()
        #expect(model.mode == .live)
        let returned = try #require(GooseCaptureWriteGate().context(for: .present(.live), in: model))
        #expect(returned.storesId == pinnedLive.storesId && returned.generation != pinnedLive.generation)
        #expect(liveGate.context(for: .present(.live), in: model) == nil, "round-trip switch must not revive an older generation")
        #expect(demoGate.context(for: .present(.demo), in: model) == nil)
        #expect(demoBarGate.context(for: .present(.live), in: model) == nil)

        model.prefs.demoMode = true
        await model.settle()
        let reopened = try #require(GooseCaptureWriteGate().context(for: .present(.demo), in: model))
        #expect(reopened.storesId != pinnedDemo.storesId && reopened.generation != pinnedDemo.generation)
        #expect(demoGate.context(for: .present(.demo), in: model) == nil, "new sample session must not revive previous sample sheet")
        #expect(demoBarGate.context(for: .present(.live), in: model) == nil)
    }

    @Test func liveZoneCarriesEveryOffsetChange() throws {
        let tz = try #require(TimeZone(identifier: "Australia/Sydney"))
        let start = Date(timeIntervalSince1970: 1_775_000_000), end = start.addingTimeInterval(200 * 86_400)
        let zone = GooseLiveInputs.zone(tz, from: start, to: end)
        let transitions = try #require(zone.transitions)
        #expect(!transitions.isEmpty)
        for t in transitions {
            #expect(t.offsetSec == tz.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(t.epochSec))))
        }
        #expect(GooseLiveInputs.zone(.gmt, from: start, to: end).transitions == nil)
    }

    @Test func usualDosesRankByCircadianAffinity() {
        let tz = TimeZone.gmt
        let day: Int64 = 86_400
        let baseMidnight: Int64 = 1_760_000_000 - (1_760_000_000 % day)
        var doses: [GooseDoseRecord] = []
        for d in 1...5 {
            let start = baseMidnight - Int64(d) * day
            doses.append(GooseDoseRecord(id: "c\(d)", compoundId: "caffeine", amount: 200, unit: .mg,
                                         takenAtEpochSec: start + 8 * 3_600))
            doses.append(GooseDoseRecord(id: "m\(d)", compoundId: "magnesium_glycinate", amount: 400, unit: .mg,
                                         takenAtEpochSec: start + 21 * 3_600))
        }
        let morning = GooseUsualDoses.rank(doses: doses, nowEpochSec: baseMidnight + 8 * 3_600 + 600, timeZone: tz, limit: 2)
        let evening = GooseUsualDoses.rank(doses: doses, nowEpochSec: baseMidnight + 21 * 3_600 + 600, timeZone: tz, limit: 2)
        #expect(morning.first?.compoundId == "caffeine")
        #expect(evening.first?.compoundId == "magnesium_glycinate")
    }

    @Test func trendsRegimeShiftsDetectStructuralJumpAndIgnoreFlatNoise() {
        let noisyVals: [Float] = (0..<21).map { i in 60 + (i.isMultiple(of: 2) ? 1.5 : -1.5) }
        #expect(TrendsScreen.regimeShifts(values: noisyVals).isEmpty)

        let jumpVals: [Float] = (0..<10).map { _ in Float(48) } + (10..<21).map { _ in Float(72) }
        #expect(TrendsScreen.regimeShifts(values: jumpVals).contains(10))
    }

    @MainActor @Test func tactilePrimitivesMathBoundsAndDecay() throws {
        // OP-1 curve uses REAL GooseBiohack PkSolver superposition (existing active load + proposed dose + fed state).
        let caffeine = PkCompoundCatalog.caffeine
        let startSec: Int64 = 1_760_020_000
        let bedSec: Int64 = startSec + 8 * 3_600
        let morningExisting = try PkDoseInput(
            id: "morning", compoundId: caffeine.id, quantity: DoseQuantity(200, .mg),
            takenAtEpochSec: startSec - 4 * 3_600, route: .oral, formulation: .immediateRelease, fedState: .fasted
        )
        let draftFasted = try PkDoseInput(
            id: "draft", compoundId: caffeine.id, quantity: DoseQuantity(100, .mg),
            takenAtEpochSec: startSec, route: .oral, formulation: .immediateRelease, fedState: .fasted
        )
        let draftFed = try PkDoseInput(
            id: "draft", compoundId: caffeine.id, quantity: DoseQuantity(100, .mg),
            takenAtEpochSec: startSec, route: .oral, formulation: .immediateRelease, fedState: .fed
        )
        let clean = GooseDosePreviewEngine.evaluate(
            spec: caffeine, existingDoses: [], proposedDose: draftFasted, mealEpochsSec: [],
            startEpochSec: startSec, bedtimeEpochSec: bedSec, displayUnit: .mg
        )
        let stacked = GooseDosePreviewEngine.evaluate(
            spec: caffeine, existingDoses: [morningExisting], proposedDose: draftFasted, mealEpochsSec: [],
            startEpochSec: startSec, bedtimeEpochSec: bedSec, displayUnit: .mg
        )
        let fedEval = GooseDosePreviewEngine.evaluate(
            spec: caffeine, existingDoses: [], proposedDose: draftFed, mealEpochsSec: [],
            startEpochSec: startSec, bedtimeEpochSec: bedSec, displayUnit: .mg
        )
        // Exact numerical match against PkSolver.evaluateSuperpositionSeries at bedtime.
        let resolved = try [morningExisting, draftFasted].compactMap { try PkSolver.resolveDoseKinetics(caffeine, $0, mealEpochsSec: []) }
        let directBed = try PkSolver.evaluateSuperpositionSeries(resolved, [bedSec]).central[0]
        #expect(stacked.isKinetic)
        #expect(abs((stacked.bedtimeTotalDisplay ?? -1) - directBed) < 1e-9)
        // Stacking on existing morning caffeine raises total bedtime load above the clean draft alone.
        #expect((stacked.bedtimeTotalDisplay ?? 0) > (clean.bedtimeTotalDisplay ?? 0) + 10)
        #expect((stacked.bedtimeBaselineDisplay ?? 0) > 10)
        #expect((stacked.bedtimeDeltaDisplay ?? 0) > 10)
        // Live Options (fed vs fasted) visibly shift the real solved absorption curve.
        #expect(clean.projected != fedEval.projected)

        // Core-14 ScaleSpec formats whole and fractional amounts cleanly without trailing zeros.
        let scale = ScaleSpec(mode: .pillRuler, min: 0, max: 400_000, value: 200_000, step: 40_000,
                              action: CoreAction("dose", "Dose")) { points in
            (Double(points) / 1_000.0).formatted(.number.precision(.fractionLength(0...4)))
        }
        #expect(scale.format(200_000) == "200")
        #expect(scale.format(12_500) == "12.5")
    }

    @MainActor @Test func gooseTimePickerGMTWheelAdapterPreservesWallMinuteAcrossOffsetsAndMidnight() throws {
        func findPickerView(in root: UIView) -> UIPickerView? {
            if let picker = root as? UIPickerView { return picker }
            for subview in root.subviews {
                if let found = findPickerView(in: subview) { return found }
            }
            return nil
        }

        func flush(_ window: UIWindow) {
            window.rootViewController?.view.setNeedsLayout()
            window.rootViewController?.view.layoutIfNeeded()
            RunLoop.current.run(until: Date().addingTimeInterval(0.03))
            _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.02))
        }

        func selectComponent(_ picker: UIPickerView, row: Int, component: Int, in window: UIWindow) {
            picker.selectRow(row, inComponent: component, animated: false)
            picker.delegate?.pickerView?(picker, didSelectRow: row, inComponent: component)
            flush(window)
        }

        func turn(_ picker: UIPickerView, hour: Int, minute: Int, in window: UIWindow) {
            selectComponent(picker, row: minute, component: 1, in: window)
            selectComponent(picker, row: hour, component: 0, in: window)
        }

        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.timewheel.\(UUID().uuidString)")))
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.isHidden = false
        defer {
            window.rootViewController = nil
            window.isHidden = true
        }

        // 1. Past-day sheet under a nonzero fixed offset (+03:00): initial empty mount emits no .at(...),
        // turning either component of the live UIPickerView preserves integer wall minutes in +03:00 with
        // zero Date/TimeZone conversion, and turning into 02:15 follows the 04:00 logical day onto pastDay + 1.
        let utcPlus3 = PkZone.fixed(offsetSec: 3 * 3_600)
        let today = try #require(PkLocalDate(year: 2026, month: 12, day: 26))
        let pastDay = today.plusDays(-1)
        let pastNow = today.epochDay * 86_400 + 14 * 3_600 - 3 * 3_600
        var pastChoices: [GooseTimeChoice] = []
        let pastHost = UIHostingController(
            rootView: GooseTimePicker(
                choice: .empty,
                day: pastDay,
                today: today,
                zone: utcPlus3,
                now: pastNow,
                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: utcPlus3) },
                offersNow: false,
                savesWith: "Log"
            ) { pastChoices.append($0) }
                .environment(\.gooseTheme, model.theme)
        )
        window.rootViewController = pastHost
        flush(window)

        let pastPicker = try #require(findPickerView(in: pastHost.view))
        #expect(pastPicker.numberOfComponents == 2)
        #expect(pastPicker.numberOfRows(inComponent: 0) == 24)
        #expect(pastPicker.numberOfRows(inComponent: 1) == 60)
        #expect(pastPicker.delegate?.pickerView?(pastPicker, titleForRow: 0, forComponent: 0) == "00")
        #expect(pastPicker.delegate?.pickerView?(pastPicker, titleForRow: 23, forComponent: 0) == "23")
        #expect(pastPicker.delegate?.pickerView?(pastPicker, titleForRow: 45, forComponent: 1) == "45")
        let axDelegate = try #require(pastPicker.delegate as? UIPickerViewAccessibilityDelegate)
        #expect(axDelegate.pickerView?(pastPicker, accessibilityLabelForComponent: 0) == "Hour")
        #expect(axDelegate.pickerView?(pastPicker, accessibilityLabelForComponent: 1) == "Minute")
        #expect(pastPicker.selectedRow(inComponent: 0) == 14)
        #expect(pastPicker.selectedRow(inComponent: 1) == 0)
        #expect(pastChoices.isEmpty, "mounting an unset wheel must not emit a chosen timestamp")

        // Single-component minute edit from 14:00 -> 14:45 emits 14:45 immediately.
        selectComponent(pastPicker, row: 45, component: 1, in: window)
        let expected1445 = pastDay.epochDay * 86_400 + (14 * 60 + 45) * 60 - 3 * 3_600
        #expect(pastChoices.last == .at(expected1445))

        // Single-component hour edit from 14:45 -> 21:45 emits 21:45 without altering minute 45.
        selectComponent(pastPicker, row: 21, component: 0, in: window)
        #expect(pastPicker.selectedRow(inComponent: 0) == 21)
        #expect(pastPicker.selectedRow(inComponent: 1) == 45)
        let expected2145 = pastDay.epochDay * 86_400 + (21 * 60 + 45) * 60 - 3 * 3_600
        #expect(pastChoices.last == .at(expected2145))

        turn(pastPicker, hour: 2, minute: 15, in: window)
        let expected0215Tail = pastDay.plusDays(1).epochDay * 86_400 + (2 * 60 + 15) * 60 - 3 * 3_600
        #expect(pastChoices.last == .at(expected0215Tail))
        #expect(DoseDueSlots.logicalDay(nowSec: expected0215Tail, zone: utcPlus3) == pastDay)

        // 2. Present sheet at 00:30 civil D+1 (still logical `today` before 04:00) under +08:00:
        // turning to 00:15 stays on civil D+1, and turning across midnight to 23:45 rolls back to civil D.
        let utcPlus8 = PkZone.fixed(offsetSec: 8 * 3_600)
        let civilDPlus1 = today.plusDays(1)
        let afterMidnightNow = civilDPlus1.epochDay * 86_400 + 30 * 60 - 8 * 3_600
        var midnightChoices: [GooseTimeChoice] = []
        let midnightHost = UIHostingController(
            rootView: GooseTimePicker(
                choice: .empty,
                day: today,
                today: today,
                zone: utcPlus8,
                now: afterMidnightNow,
                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: utcPlus8) },
                offersNow: true,
                savesWith: "Log"
            ) { midnightChoices.append($0) }
                .environment(\.gooseTheme, model.theme)
        )
        window.rootViewController = midnightHost
        flush(window)

        let midnightPicker = try #require(findPickerView(in: midnightHost.view))
        #expect(midnightChoices.isEmpty)

        turn(midnightPicker, hour: 0, minute: 15, in: window)
        let expected0015 = civilDPlus1.epochDay * 86_400 + 15 * 60 - 8 * 3_600
        #expect(midnightChoices.last == .at(expected0015))

        turn(midnightPicker, hour: 23, minute: 45, in: window)
        let expected2345PrevDay = today.epochDay * 86_400 + (23 * 60 + 45) * 60 - 8 * 3_600
        #expect(midnightChoices.last == .at(expected2345PrevDay))

        // 3. Opening on an existing timestamp with sub-minute seconds preserves exact seconds until the wheel turns.
        let exactMoment = expected0015 + 37
        var exactChoices: [GooseTimeChoice] = []
        let exactHost = UIHostingController(
            rootView: GooseTimePicker(
                choice: .at(exactMoment),
                day: today,
                today: today,
                zone: utcPlus8,
                now: afterMidnightNow,
                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: utcPlus8) }
            ) { exactChoices.append($0) }
                .environment(\.gooseTheme, model.theme)
        )
        window.rootViewController = exactHost
        flush(window)

        let exactPicker = try #require(findPickerView(in: exactHost.view))
        #expect(exactPicker.selectedRow(inComponent: 0) == 0)
        #expect(exactPicker.selectedRow(inComponent: 1) == 15)
        #expect(exactChoices.isEmpty, "opening on .at(exactMoment) must preserve untouched seconds without re-emitting")
        selectComponent(exactPicker, row: 20, component: 1, in: window)
        let expected0020 = civilDPlus1.epochDay * 86_400 + 20 * 60 - 8 * 3_600
        #expect(exactChoices.last == .at(expected0020))

        // 4. America/New_York fall-back day (2026-11-01, dateIsSet == true): turning from 09:30 to repeated 01:30
        // synchronously emits `.unset(asks: "Choose which one")`, turning to unambiguous 03:30 emits `.at(...)`,
        // and turning back to 01:30 synchronously resets to `.unset(asks: "Choose which one")`.
        let nyZone = PkZone.timeZone(try #require(TimeZone(identifier: "America/New_York")))
        let fallBackDay = try #require(PkLocalDate(year: 2026, month: 11, day: 1))
        let expected0930NY = fallBackDay.epochDay * 86_400 + (9 * 60 + 30) * 60 + 5 * 3_600
        let expected0330NY = fallBackDay.epochDay * 86_400 + (3 * 60 + 30) * 60 + 5 * 3_600
        var foldChoices: [GooseTimeChoice] = []
        let foldHost = UIHostingController(
            rootView: GooseTimePicker(
                choice: .at(expected0930NY),
                day: today,
                today: today,
                zone: nyZone,
                now: pastNow,
                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: nyZone) },
                offersNow: true,
                savesWith: "Log"
            ) { foldChoices.append($0) }
                .environment(\.gooseTheme, model.theme)
        )
        window.rootViewController = foldHost
        flush(window)

        let foldPicker = try #require(findPickerView(in: foldHost.view))
        #expect(foldPicker.selectedRow(inComponent: 0) == 9)
        #expect(foldPicker.selectedRow(inComponent: 1) == 30)
        #expect(foldChoices.isEmpty)
        selectComponent(foldPicker, row: 1, component: 0, in: window)
        #expect(foldChoices == [.unset(asks: "Choose which one")])
        selectComponent(foldPicker, row: 3, component: 0, in: window)
        #expect(foldChoices.last == .at(expected0330NY))
        selectComponent(foldPicker, row: 1, component: 0, in: window)
        #expect(foldChoices.last == .unset(asks: "Choose which one"))
    }
}

/// B1 contract tests: history acknowledgement opt-in gate (default No), multi-block drain, raw block retention,
/// lost-frame holdback, mid-sync disconnect holdback, immediate opt-out, and Sample-mode fencing.
@Suite(.serialized)
@MainActor
struct StrapHistoryAckDrainContractTests {
    private static let v18Hex = "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"

    @MainActor
    private final class SyntheticOffloadHarness {
        let root: URL
        let gateSuite: String
        let gateDefaults: UserDefaults
        let runtimeSuite: String
        let runtimeDefaults: UserDefaults
        let store: WhoopStore
        let ledger: GooseOffloadLedger
        let state: LiveState
        let gatt: BleGattTransport
        let offload: WhoopOffloadCoordinator
        let baseUnix: Int
        private let wasOffered: Bool
        private let wasSampleMode: Bool
        private var cleanedUp = false

        let model: WhoopModel
        var sentAckPayloads: [[UInt8]] = []
        var sentCommands: [WhoopCommand] = []

        init(nowInstant: Date = Date(timeIntervalSince1970: 1_780_010_000), model: WhoopModel = .whoop5mg) async throws {
            self.model = model
            wasOffered = GooseBleSafetyGates.historyAckOffered
            wasSampleMode = GooseBleSafetyGates.isSampleMode
            GooseBleSafetyGates.historyAckOffered = true
            GooseBleSafetyGates.setSampleMode(false)

            root = FileManager.default.temporaryDirectory
                .appendingPathComponent("goose-ack-b1-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)

            gateSuite = "goose.tests.b1.gates.\(UUID().uuidString)"
            gateDefaults = try #require(UserDefaults(suiteName: gateSuite))
            runtimeSuite = "goose.tests.b1.runtime.\(UUID().uuidString)"
            runtimeDefaults = try #require(UserDefaults(suiteName: runtimeSuite))
            GooseBleSafetyGates.setDefaultsSuiteForTest(gateSuite)

            baseUnix = Int(nowInstant.timeIntervalSince1970) - 3_600
            store = try await WhoopStore.inMemory()
            let ledgerURL = root.appendingPathComponent("ledger.json")
            ledger = GooseOffloadLedger { ledgerURL }
            state = LiveState(sessionClock: .fixed(instant: nowInstant, zone: .gmt))
            gatt = BleGattTransport(state: state, log: { _ in })
            offload = WhoopOffloadCoordinator(state: state, gatt: gatt, deviceId: "my-whoop", log: { _ in })
            offload.runtimeDefaults = runtimeDefaults
            offload.offloadLedger = ledger
            offload.archivesRoot = root.appendingPathComponent("archives", isDirectory: true)
            offload.modelOverrideForTest = model

            state.connected = true
            state.bonded = true
            gatt.connectHandshakeDone = true
            gatt.cmdCharacteristic = CBMutableCharacteristic(
                type: model == .whoop5mg ? BleGattTransport.whoop5CmdWriteChar : BleGattTransport.cmdWriteChar,
                properties: [.write],
                value: nil,
                permissions: [.writeable]
            )
            let wallNow = Int(nowInstant.timeIntervalSince1970)
            gatt.clock.heard(ClockRef(device: wallNow, wall: wallNow, source: .strapAnswer))

            offload.onSend = { [weak self] command, payload, _ in
                guard let self else { return false }
                let refusal = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: GooseBleSafetyGates.current)
                guard refusal == nil else { return false }
                self.sentCommands.append(command)
                if command == .sendHistoricalData {
                    self.offload.historyRequestIsAccepted = true
                } else if command == .historicalDataResult {
                    self.gatt.offloadAckCoverage.queuedAcknowledgement()
                    self.gatt.offloadAckCoverage.completedAcknowledgement(success: true)
                    self.sentAckPayloads.append(payload)
                }
                return true
            }

            try await offload.bootstrapStoreForTest(store)
        }

        func setHistoryAck(_ enabled: Bool?) {
            if let enabled {
                var gates = GooseBleSafetyGates(defaults: gateDefaults)
                gates.historyAckEnabled = enabled
                gates.save(to: gateDefaults)
            } else {
                gateDefaults.removeObject(forKey: GooseBleSafetyGates.historyAckKey)
                gateDefaults.removeObject(forKey: GooseBleSafetyGates.historyAckAnsweredKey)
                GooseBleSafetyGates.bumpHistoryAckRevision()
            }
        }

        func startSync() async {
            runtimeDefaults.removeObject(forKey: WhoopOffloadCoordinator.backfillLastAtKey)
            offload.syncNow()
            await offload.flushBackfillQueueForTest()
        }

        func feedFrame(_ frame: [UInt8], origin: StrapFrameOrigin = .unknown) {
            if model == .whoop5mg {
                offload.handleWhoop5Frame(frame, isOffload: true, origin: origin)
            } else {
                offload.handleWhoop4Frame(frame, parsed: parseFrame(frame, family: .whoop4), isOffload: true, origin: origin)
            }
        }

        func feedBlock(trim: Int, recordOffset: Int, count: Int = 5, declaredSays: Int = 5,
                       dropIndex: Int? = nil, endUnix: Int? = nil, extraFrames: [[UInt8]] = []) async throws {
            let family = model.deviceFamily
            feedFrame(Self.startFrame(family: family))
            for idx in 0..<count where idx != dropIndex {
                let frame = try Self.recordFrame(unix: baseUnix + recordOffset + idx, family: family)
                feedFrame(frame)
            }
            for extra in extraFrames { feedFrame(extra) }
            feedFrame(Self.endFrame(trim: trim, says: declaredSays, unix: endUnix ?? baseUnix, family: family))
            await offload.flushBackfillQueueForTest()
        }

        func feedComplete() async {
            // Prevent post-complete auto-continue from starting an extra background pass while asserting this sync.
            state.bonded = false
            feedFrame(Self.completeFrame(unix: baseUnix, family: model.deviceFamily))
            await offload.flushBackfillQueueForTest()
            state.bonded = true
        }

        func teardown() {
            guard !cleanedUp else { return }
            cleanedUp = true
            offload.emitLinkEpitaphAndResetOnDisconnect(
                linkUpSince: nil, endedReason: "test-teardown",
                inboundFrames: 0, inboundBytes: 0, cmdChannelFrames: 0,
                rssiDbm: nil, rssiAgeMs: nil, rssiReads: 0, rssiWorstDbm: nil, rssiSumDbm: 0
            )
            GooseBleSafetyGates.setDefaultsSuiteForTest(nil)
            GooseBleSafetyGates.setSampleMode(wasSampleMode)
            GooseBleSafetyGates.historyAckOffered = wasOffered
            gateDefaults.removePersistentDomain(forName: gateSuite)
            runtimeDefaults.removePersistentDomain(forName: runtimeSuite)
            try? FileManager.default.removeItem(at: root)
        }

        static func le32(_ value: Int) -> [UInt8] {
            (0..<4).map { UInt8((value >> (8 * $0)) & 0xFF) }
        }

        static func endPayload(trim: Int) -> [UInt8] {
            [0x01] + le32(trim) + [1, 2, 3, 4]
        }

        static func framed(_ inner: [UInt8]) -> [UInt8] {
            let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
            let crc = crc16Modbus(header)
            return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
        }

        static func startFrame(family: DeviceFamily = .whoop5) -> [UInt8] {
            family == .whoop5 ? framed([49, 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }

        static func endFrame(trim: Int, says: Int, unix: Int = 1_780_000_000, family: DeviceFamily = .whoop5) -> [UInt8] {
            family == .whoop5
                ? framed([49, 0, 2] + le32(unix) + [0, 0] + le32(says) + le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(le32(unix) + [0, 0] + le32(says) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }

        static func completeFrame(unix: Int = 1_780_000_000, family: DeviceFamily = .whoop5) -> [UInt8] {
            family == .whoop5
                ? framed([49, 0, 3] + le32(unix) + [0, 0, 0, 0, 0, 0])
                : frameFromPayload([], type: 49, seq: 0, cmd: 3)
        }

        static func liveEventFrame(unix: Int, kind: UInt8 = 10, seq: UInt8 = 1, family: DeviceFamily = .whoop5) -> [UInt8] {
            family == .whoop5
                ? framed([48, seq, kind, 0] + le32(unix) + [0, 0, 0, 0])
                : frameFromPayload([0] + le32(unix), type: 48, seq: seq, cmd: kind)
        }

        static func consoleFrame(index: Int, unix: Int, family: DeviceFamily = .whoop5) -> [UInt8] {
            family == .whoop5
                ? framed([50, UInt8(index & 0xFF), 2, 0] + le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
                : frameFromPayload(le32(unix) + [UInt8(index & 0xFF), 0x6F, 0x6B], type: 50, seq: UInt8(index & 0xFF), cmd: 0)
        }

        static func recordFrame(unix: Int, family: DeviceFamily = .whoop5) throws -> [UInt8] {
            if family == .whoop5 {
                var frame = try #require(RawHistoryArchive.frame(hex: v18Hex))
                frame.replaceSubrange(15..<19, with: le32(unix))
                let bodyCrc = Int(crc32(Array(frame[8..<(frame.count - 4)])))
                frame.replaceSubrange((frame.count - 4)..., with: le32(bodyCrc))
                return frame
            }
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: le32(unix))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
    }

    /// 1. Default preference is `false` (ACK withheld even when `historyAckOffered` is `true`), and withholding the offer
    /// gate (`historyAckOffered = false`) suppresses ACK even if a prior `true` was stored.
    @Test func defaultPreferenceWithholdsAckEvenWhenOfferedAndInjectableOfferGateSuppressesStoredYes() async throws {
        let h = try await SyntheticOffloadHarness()
        defer { h.teardown() }

        let initialGates = GooseBleSafetyGates.current
        #expect(GooseBleSafetyGates.historyAckOffered)
        #expect(initialGates.historyAck == nil && !initialGates.historyAckEnabled)
        #expect(SetupScreen.shouldAskStrapMemory(gates: initialGates, inSample: false))
        #expect(!SetupScreen.shouldAskStrapMemory(gates: initialGates, inSample: true))

        await h.startSync()
        try await h.feedBlock(trim: 11, recordOffset: 0)
        try await h.feedBlock(trim: 12, recordOffset: 5)
        await h.feedComplete()

        #expect(h.sentAckPayloads.isEmpty)
        #expect(h.offload.offloadFreshness == .peekOnly)
        let storedSamples = try await h.store.hrSamples(deviceId: "my-whoop", from: 0, to: Int.max, limit: 100)
        #expect(storedSamples.count == 10)

        // Injectable offer gate withheld: even with stored yes, 0 ACKs are emitted.
        h.setHistoryAck(true)
        GooseBleSafetyGates.historyAckOffered = false
        #expect(!GooseBleSafetyGates.current.historyAckEnabled)
        await h.startSync()
        try await h.feedBlock(trim: 13, recordOffset: 10)
        await h.feedComplete()
        #expect(h.sentAckPayloads.isEmpty)
    }

    /// 2. Opting in (`historyAckEnabled = true`) drains a multi-block history sequence in exact order and retains raw
    /// blocks in `WhoopStore` before acknowledging each chunk.
    @Test func optingInDrainsMultiBlockSequenceInOrderAndRetainsRawBlocks() async throws {
        let h = try await SyntheticOffloadHarness()
        defer { h.teardown() }

        h.setHistoryAck(true)
        #expect(GooseBleSafetyGates.current.historyAckEnabled)
        #expect(!SetupScreen.shouldAskStrapMemory(gates: GooseBleSafetyGates.current, inSample: false))

        await h.startSync()
        try await h.feedBlock(trim: 101, recordOffset: 0)
        try await h.feedBlock(trim: 102, recordOffset: 5)
        try await h.feedBlock(trim: 103, recordOffset: 10)
        await h.feedComplete()

        #expect(h.sentAckPayloads == [
            SyntheticOffloadHarness.endPayload(trim: 101),
            SyntheticOffloadHarness.endPayload(trim: 102),
            SyntheticOffloadHarness.endPayload(trim: 103),
        ])
        #expect(h.offload.offloadFreshness == .drained)
        let samples = try await h.store.hrSamples(deviceId: "my-whoop", from: 0, to: Int.max, limit: 100)
        #expect(samples.count == 15)
        let rawBatches = try await h.store.pendingRawBatches(limit: 10)
        #expect(rawBatches.count == 3)
        // Backfiller buffers the 5 historical data record frames per chunk into enqueueRawBatch (excluding HISTORY_START/END delimiters).
        #expect(rawBatches.map(\.frameCount) == [5, 5, 5])
    }

    /// 3. A lost frame in a chunk withholds ACK (`0` ACKs sent for the damaged chunk and all subsequent blocks in that sync).
    @Test func lostFrameInChunkWithholdsAckForDamagedAndSubsequentBlocks() async throws {
        // Case A: stray/truncated bytes on the first chunk (`historyBytesLost`) holds block 1 and block 2 (`0` ACKs total).
        let hA = try await SyntheticOffloadHarness()
        defer { hA.teardown() }
        hA.setHistoryAck(true)

        await hA.startSync()
        hA.offload.handleWhoop5Frame(SyntheticOffloadHarness.startFrame(), isOffload: true)
        let firstRecord = try SyntheticOffloadHarness.recordFrame(unix: hA.baseUnix)
        hA.offload.handleWhoop5Frame(firstRecord, isOffload: true)
        hA.offload.historyBytesLost()
        hA.offload.handleWhoop5Frame(SyntheticOffloadHarness.endFrame(trim: 201, says: 5), isOffload: true)
        await hA.offload.flushBackfillQueueForTest()
        try await hA.feedBlock(trim: 202, recordOffset: 5)
        await hA.feedComplete()
        #expect(hA.sentAckPayloads.isEmpty)
        hA.teardown()

        // Case B: declared frame-count mismatch after block 1 fits (`says: 5`, block 2 drops 1 frame -> 0 ACKs for 302 and 303).
        let hB = try await SyntheticOffloadHarness()
        defer { hB.teardown() }
        hB.setHistoryAck(true)

        await hB.startSync()
        try await hB.feedBlock(trim: 301, recordOffset: 20, count: 5, declaredSays: 5)
        #expect(hB.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 301)])
        try await hB.feedBlock(trim: 302, recordOffset: 25, count: 5, declaredSays: 5, dropIndex: 2)
        try await hB.feedBlock(trim: 303, recordOffset: 30, count: 5, declaredSays: 5)
        await hB.feedComplete()
        #expect(hB.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 301)])
        #expect(hB.offload.offloadFreshness != .drained)
    }

    /// 4. A mid-sync disconnect withholds ACK (`0` ACKs sent for the incomplete block).
    @Test func midSyncDisconnectWithholdsAckForIncompleteBlock() async throws {
        let h = try await SyntheticOffloadHarness()
        defer { h.teardown() }

        h.setHistoryAck(true)
        await h.startSync()
        h.offload.handleWhoop5Frame(SyntheticOffloadHarness.startFrame(), isOffload: true)
        for idx in 0..<3 {
            let frame = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + 50 + idx)
            h.offload.handleWhoop5Frame(frame, isOffload: true)
        }
        await h.offload.flushBackfillQueueForTest()

        // Mid-sync supervision drop before HISTORY_END arrives; even a trailing frame after teardown cannot emit ACK.
        h.state.connected = false
        h.offload.emitLinkEpitaphAndResetOnDisconnect(
            linkUpSince: nil, endedReason: "supervision-timeout",
            inboundFrames: 4, inboundBytes: 400, cmdChannelFrames: 0,
            rssiDbm: -75, rssiAgeMs: 100, rssiReads: 1, rssiWorstDbm: -75, rssiSumDbm: -75
        )
        h.offload.handleWhoop5Frame(SyntheticOffloadHarness.endFrame(trim: 401, says: 3), isOffload: true)
        await h.offload.flushBackfillQueueForTest()

        #expect(h.sentAckPayloads.isEmpty)
        #expect(!h.offload.backfilling && h.offload.durableOffload == nil)
    }

    /// 5. Turning the setting back to `false` immediately returns to peek-only (`0` further ACKs sent, even mid-sync),
    /// and Sample mode never mutates live `bleGates`.
    @Test func turningSettingBackToFalseImmediatelyReturnsToPeekOnlyAndSampleStaysFenced() async throws {
        let now = SamplePerson.now
        let h = try await SyntheticOffloadHarness(nowInstant: now)
        defer { h.teardown() }

        h.setHistoryAck(true)
        await h.startSync()
        try await h.feedBlock(trim: 501, recordOffset: 60)
        #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 501)])

        // Flip back to false mid-sync: block 502 in the same sync and block 503 in the next sync emit 0 ACKs.
        h.setHistoryAck(false)
        #expect(!GooseBleSafetyGates.current.historyAckEnabled && GooseBleSafetyGates.current.historyAck == false)
        try await h.feedBlock(trim: 502, recordOffset: 65)
        await h.feedComplete()
        #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 501)])

        h.sentAckPayloads.removeAll()
        await h.startSync()
        try await h.feedBlock(trim: 503, recordOffset: 70)
        await h.feedComplete()
        #expect(h.sentAckPayloads.isEmpty)
        #expect(h.offload.offloadFreshness == .peekOnly)
        h.teardown()

        // Sample mode fence: entering Sample clears visible gates and never writes to live defaults.
        // Match SamplePerson.now + .current (line 642) so seeded PK horizons align with SamplePerson.day.
        try await withCaptureTestSession(now: now, zone: .current) { model, _, _ in
            model.bleGates.historyAckEnabled = true
            #expect(model.bleGates.historyAckEnabled)
            model.enterSample()
            await model.settle()
            #expect(model.inSample && !model.bleGates.historyAckEnabled)
            #expect(!model.strapControls.contains(.historyAckGate))
            model.bleGates.historyAckEnabled = false
            model.exitSample()
            await model.settle()
            #expect(!model.inSample && model.bleGates.historyAckEnabled)
        }
    }

    /// 6. B1 (Gate 2 Blocker #3): Toggling consent Off -> On across attempt startup or mid-sync MUST NOT emit ACK
    /// without raw retention, and an in-flight peek attempt is never upgraded into an ACK attempt.
    @Test func togglingConsentOffThenOnAcrossAttemptStartupCannotEmitAckWithoutRawRetention() async throws {
        let h = try await SyntheticOffloadHarness()
        defer { h.teardown() }

        // Independent raw capture preference is OFF; raw retention comes solely from the immutable ACK attempt snapshot.
        h.runtimeDefaults.set(false, forKey: "enableRawCapture")
        h.setHistoryAck(true)

        // Race A: Off -> On toggle while beginBackfill() async setup is in flight invalidates the stale startup.
        h.runtimeDefaults.removeObject(forKey: WhoopOffloadCoordinator.backfillLastAtKey)
        h.offload.syncNow()
        h.setHistoryAck(false)
        await Task.yield()
        h.setHistoryAck(true)
        await h.offload.flushBackfillQueueForTest()

        #expect(!h.offload.backfilling && h.offload.durableOffload == nil)
        try await h.feedBlock(trim: 601, recordOffset: 0)
        await h.feedComplete()
        #expect(h.sentAckPayloads.isEmpty)
        let batchesAfterAbortedStart = try await h.store.pendingRawBatches(limit: 10)
        #expect(batchesAfterAbortedStart.isEmpty)

        // Race B: Mid-sync Off -> On toggle invalidates the active attempt immediately; block 603 emits 0 ACKs.
        await h.startSync()
        let activeSnapshot = try #require(h.offload.durableOffload)
        #expect(activeSnapshot.ackEnabled && activeSnapshot.rawRetentionEnabled && !activeSnapshot.inSample)
        try await h.feedBlock(trim: 602, recordOffset: 10)
        #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 602)])

        h.setHistoryAck(false)
        h.setHistoryAck(true)
        #expect(!h.offload.backfilling && h.offload.durableOffload == nil)
        try await h.feedBlock(trim: 603, recordOffset: 15)
        await h.feedComplete()
        #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 602)])

        // Race C: In-flight peek attempt is never upgraded into an ACK attempt when consent turns On mid-sync.
        h.sentAckPayloads.removeAll()
        h.setHistoryAck(false)
        await h.startSync()
        let peekSnapshot = try #require(h.offload.durableOffload)
        #expect(!peekSnapshot.ackEnabled && !peekSnapshot.rawRetentionEnabled)
        h.setHistoryAck(true)
        try await h.feedBlock(trim: 604, recordOffset: 20)
        await h.feedComplete()
        #expect(h.sentAckPayloads.isEmpty)

        // A brand-new attempt after opt-in binds raw retention enabled and retains raw blocks before ACK.
        await h.startSync()
        try await h.feedBlock(trim: 605, recordOffset: 25)
        await h.feedComplete()
        #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 605)])
        let finalRawBatches = try await h.store.pendingRawBatches(limit: 10)
        #expect(finalRawBatches.count == 2)
        #expect(finalRawBatches.map(\.frameCount) == [5, 5])
    }

    /// 7. B1 (Gate 2 Blocker #3): `GooseBleSafetyGates.current` is strictly Sample-aware and returns `false`
    /// during Sample mode even when live defaults are `true`, without mutating or exposing live preferences.
    @Test func effectiveSafetyGateReturnsFalseInSampleModeEvenWhenLivePreferenceIsTrue() async throws {
        let now = SamplePerson.now
        let liveSuite = "goose.tests.b1.sample.gate.\(UUID().uuidString)"
        let liveDefaults = try #require(UserDefaults(suiteName: liveSuite))
        let wasOffered = GooseBleSafetyGates.historyAckOffered
        let wasSample = GooseBleSafetyGates.isSampleMode
        defer {
            GooseBleSafetyGates.setDefaultsSuiteForTest(nil)
            GooseBleSafetyGates.setSampleMode(wasSample)
            GooseBleSafetyGates.historyAckOffered = wasOffered
            liveDefaults.removePersistentDomain(forName: liveSuite)
        }

        GooseBleSafetyGates.historyAckOffered = true
        GooseBleSafetyGates.setSampleMode(false)
        GooseBleSafetyGates.setDefaultsSuiteForTest(liveSuite)
        GooseBleSafetyGates(historyAckEnabled: true, persistentStrapWritesEnabled: true).save(to: liveDefaults)
        #expect(GooseBleSafetyGates.current.historyAckEnabled)
        #expect(GooseBleSendPolicy.refusal(opcode: 23, gates: GooseBleSafetyGates.current) == nil)

        try await withCaptureTestSession(now: now, zone: .current) { model, _, _ in
            model.bleGates.historyAckEnabled = true
            #expect(model.bleGates.historyAckEnabled)

            model.enterSample()
            await model.settle()
            let sampleActive = model.inSample
            let effectiveInSample = GooseBleSafetyGates.current
            let refusalInSample = GooseBleSendPolicy.refusal(opcode: 23, gates: effectiveInSample)
            #expect(sampleActive)
            #expect(GooseBleSafetyGates.isSampleMode)
            #expect(!effectiveInSample.historyAckEnabled)
            #expect(effectiveInSample.historyAck == nil)
            #expect(!effectiveInSample.persistentStrapWritesEnabled)
            #expect(refusalInSample == "history acknowledgement is off")

            model.exitSample()
            await model.settle()
            let sampleAfterExit = model.inSample
            let effectiveAfterExit = GooseBleSafetyGates.current
            #expect(!sampleAfterExit)
            #expect(!GooseBleSafetyGates.isSampleMode)
            #expect(effectiveAfterExit.historyAckEnabled)
            #expect(effectiveAfterExit.persistentStrapWritesEnabled)
        }

        // Entering Sample mid-sync invalidates an active ACK attempt immediately and suppresses further ACKs.
        let h = try await SyntheticOffloadHarness(nowInstant: now)
        defer { h.teardown() }
        h.setHistoryAck(true)
        await h.startSync()
        #expect(h.offload.backfilling && h.offload.durableOffload != nil)
        GooseBleSafetyGates.setSampleMode(true)
        #expect(!GooseBleSafetyGates.current.historyAckEnabled)
        #expect(!h.offload.backfilling && h.offload.durableOffload == nil)
        try await h.feedBlock(trim: 701, recordOffset: 40)
        await h.feedComplete()
        #expect(h.sentAckPayloads.isEmpty)
    }

    /// 8. R1 counterexamples across BOTH WHOOP 4 and WHOOP 5/MG through `WhoopOffloadCoordinator`'s actual
    /// `onSend` callback:
    ///  - 4 intact records + 1 live type-48 event 1s newer (zero stray, zero corrupt) vs says: 5 -> 0 cursor, 0 ACK.
    ///  - Repeated incomplete 4+1 loss -> 0 ACK, bounded retry aborts sync cleanly.
    ///  - Changed END (same trim token with changed says or unix) -> 0 ACK.
    ///  - Later clean END (different trim token + 5 disjoint clean records) while prior hold active -> 0 ACK.
    ///  - Verified complete replay of all 5 records -> clears hold, retains raw copy, advances cursor, emits exact ACK.
    @Test func r1SilentWholeFrameLossAndHoldPersistenceEnforcedForBothFamilies() async throws {
        for model in [WhoopModel.whoop4, WhoopModel.whoop5mg] {
            let family = model.deviceFamily
            let h = try await SyntheticOffloadHarness(model: model)
            defer { h.teardown() }
            h.setHistoryAck(true)

            let liveEvent = SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 4, family: family)

            // 1. 4 intact historical records + 1 live type-48 event 1s newer (zero stray, zero corrupt) vs says: 5 -> 0 ACK.
            await h.startSync()
            try await h.feedBlock(trim: 801, recordOffset: 0, count: 4, declaredSays: 5, extraFrames: [liveEvent])
            await h.feedComplete()
            #expect(h.sentAckPayloads.isEmpty)
            #expect(try await h.store.cursor(WhoopStore.strapTrimCursor) == nil)
            #expect((try await h.store.cursor("strap_asked_block:my-whoop") ?? 0) != 0)

            // 2. Repeated incomplete 4+1 loss -> 0 ACK, bounded retry aborts sync cleanly.
            await h.startSync()
            try await h.feedBlock(trim: 801, recordOffset: 0, count: 4, declaredSays: 5, extraFrames: [liveEvent])
            #expect(h.sentAckPayloads.isEmpty)
            #expect(!h.offload.backfilling)
            #expect(h.sentCommands.contains(.abortHistoricalTransmits))

            // 3a. Changed END while hold is active (same trim token, weakened count=4 or changed unix) -> 0 ACK.
            await h.startSync()
            try await h.feedBlock(trim: 801, recordOffset: 0, count: 4, declaredSays: 4)
            await h.feedComplete()
            #expect(h.sentAckPayloads.isEmpty)

            await h.startSync()
            try await h.feedBlock(trim: 801, recordOffset: 0, count: 4, declaredSays: 5, endUnix: h.baseUnix + 60)
            await h.feedComplete()
            #expect(h.sentAckPayloads.isEmpty)

            // 4. Later clean END (different trim token 802 + 5 disjoint clean records) while hold on 801 active -> 0 ACK.
            await h.startSync()
            try await h.feedBlock(trim: 802, recordOffset: 20, count: 5, declaredSays: 5, endUnix: h.baseUnix + 120)
            await h.feedComplete()
            #expect(h.sentAckPayloads.isEmpty)
            #expect(try await h.store.cursor(WhoopStore.strapTrimCursor) == nil)

            // 5. Verified complete replay of all 5 records for trim 801 -> clears hold, persists raw batch + cursor, emits exact ACK.
            let rawIdsBeforeReplay = Set((try await h.store.pendingRawBatches(limit: 20)).map(\.batchId))
            await h.startSync()
            try await h.feedBlock(trim: 801, recordOffset: 0, count: 5, declaredSays: 5)
            #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 801)])
            #expect(try await h.store.cursor(WhoopStore.strapTrimCursor) == 801)
            #expect(try await h.store.cursor("strap_asked_block:my-whoop") == 0)

            // 3b. Changed END right after an accepted END in the same session (same trim token, changed says=6) -> 0 extra ACK.
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 801, says: 6, unix: h.baseUnix, family: family))
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()
            #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 801)])

            let rawBatches = try await h.store.pendingRawBatches(limit: 20)
            let replayBatches = rawBatches.filter { !rawIdsBeforeReplay.contains($0.batchId) }
            #expect(replayBatches.count == 1)
            #expect(replayBatches.first?.frameCount == 5)
            #expect(replayBatches.first?.batchId.hasPrefix("hist-my-whoop-801-") == true)
            if family == .whoop5 {
                let hrs = try await h.store.hrSamples(deviceId: "my-whoop", from: h.baseUnix, to: h.baseUnix + 10, limit: 20)
                #expect(hrs.map(\.ts) == (0..<5).map { h.baseUnix + $0 })
            } else {
                let grav = try await h.store.gravitySamples(deviceId: "my-whoop", from: h.baseUnix, to: h.baseUnix + 10, limit: 20)
                #expect(grav.map(\.ts) == (0..<5).map { h.baseUnix + $0 })
            }
            h.teardown()
        }
    }

    /// 9. Build 9 GATT channel provenance end-to-end across BOTH WHOOP 4 and WHOOP 5/MG:
    ///  - Exact UUID-to-`StrapFrameOrigin` mapping (`61080005`/`fd4b0005` -> `.dataChannel`, `61080004`/`fd4b0004` -> `.eventChannel`,
    ///    `61080003`/`fd4b0003` -> `.commandChannel`, `fd4b0007` -> `.auxChannel`, other -> `.unknown`).
    ///  - Complete `DATA_05` block with historical type-48 events (88-frame structure) clears persisted hold even with
    ///    refreshed `endUnix`, handles interleaved live `EVENT_04` DOUBLE_TAP gesture, advances `strap_trim`, retains
    ///    exact 88-frame `rawBatches`, and passes the next block.
    ///  - Silent whole-frame loss + live `EVENT_04` event (or fresh `DATA_05` event) emits 0 ACKs, leaves `strap_trim`
    ///    unchanged, and preserves the persisted hold.
    @Test func build9ChannelProvenanceDrainsHistoricalEventsWithInterleavedLive04AndPreservesR1ForBothFamilies() async throws {
        // Verify exact characteristic UUID -> StrapFrameOrigin mapping for both families.
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.dataNotifyChar) == .dataChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.whoop5DataNotifyChar) == .dataChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.eventNotifyChar) == .eventChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.whoop5EventNotifyChar) == .eventChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.cmdNotifyChar) == .commandChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.whoop5CmdNotifyChar) == .commandChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.whoop5UnnamedNotifyChar) == .auxChannel)
        #expect(BleGattTransport.frameOrigin(for: BleGattTransport.heartRateChar) == .unknown)

        for model in [WhoopModel.whoop4, WhoopModel.whoop5mg] {
            let family = model.deviceFamily
            let dataOrigin = BleGattTransport.frameOrigin(
                for: family == .whoop5 ? BleGattTransport.whoop5DataNotifyChar : BleGattTransport.dataNotifyChar)
            let eventOrigin = BleGattTransport.frameOrigin(
                for: family == .whoop5 ? BleGattTransport.whoop5EventNotifyChar : BleGattTransport.eventNotifyChar)
            #expect(dataOrigin == .dataChannel)
            #expect(eventOrigin == .eventChannel)

            // Part A: Complete DATA_05 88-frame block (30 records + 55 console + 3 historical type-48 events)
            // across persisted hold with refreshed endUnix + interleaved live EVENT_04 DOUBLE_TAP -> drains cleanly!
            let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)
            let wallNow = Int(nowInstant.timeIntervalSince1970)
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: model)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: model)
            h.setHistoryAck(true)

            var doubleTaps = 0
            h.state.onDoubleTap = { doubleTaps += 1 }

            let recs1 = try (0..<30).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: family) }
            let cons1 = (0..<55).map { SyntheticOffloadHarness.consoleFrame(index: $0, unix: h.baseUnix + $0, family: family) }
            let histEvs1 = [
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 5, kind: 123, seq: 1, family: family),
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 12, kind: 3, seq: 2, family: family),
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 29, kind: 63, seq: 3, family: family),
            ]
            let all88 = recs1 + cons1 + histEvs1
            let liveDoubleTap = SyntheticOffloadHarness.liveEventFrame(unix: wallNow, kind: 14, seq: 99, family: family)

            // Seed persisted Build-7-style hold via `.unknown` origin at endUnix = T1.
            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: .unknown)
            for f in all88 { h.feedFrame(f, origin: .unknown) }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 901, says: 88, unix: h.baseUnix + 600, family: family), origin: .unknown)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()
            let trimAfterSeed = try await h.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterSeed = try await h.store.cursor("strap_asked_block:my-whoop")
            #expect(h.sentAckPayloads.isEmpty)
            #expect(trimAfterSeed == nil)
            #expect((holdAfterSeed ?? 0) != 0)

            // Replay exact 88-frame block via DATA_05 with refreshed endUnix = T2 + interleaved live EVENT_04 DOUBLE_TAP.
            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: dataOrigin)
            for f in recs1 { h.feedFrame(f, origin: dataOrigin) }
            h.feedFrame(liveDoubleTap, origin: eventOrigin)
            for f in cons1 + histEvs1 { h.feedFrame(f, origin: dataOrigin) }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 901, says: 88, unix: h.baseUnix + 720, family: family), origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()

            let trimAfter901 = try await h.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfter901 = try await h.store.cursor("strap_asked_block:my-whoop")
            #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 901)])
            #expect(trimAfter901 == 901)
            #expect(holdAfter901 == 0)
            #expect(doubleTaps == 1)

            // Next block (trim 902) drains cleanly in the same sync.
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: dataOrigin)
            for idx in 0..<5 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + 100 + idx, family: family)
                h.feedFrame(rec, origin: dataOrigin)
            }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 902, says: 5, unix: h.baseUnix + 750, family: family), origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let trimAfter902 = try await h.store.cursor(WhoopStore.strapTrimCursor)
            #expect(h.sentAckPayloads == [
                SyntheticOffloadHarness.endPayload(trim: 901),
                SyntheticOffloadHarness.endPayload(trim: 902),
            ])
            #expect(trimAfter902 == 902)

            let batches = try await h.store.pendingRawBatches(limit: 10)
            let batch901 = batches.first { $0.batchId.hasPrefix("hist-my-whoop-901-") }
            #expect(batch901?.frameCount == 88)
            h.teardown()

            // Part B: Silent whole-frame loss + live EVENT_04 event or .unknown event -> 0 ACKs, strap_trim unchanged, hold preserved.
            // Meanwhile 4 records + fresh DATA_05 event credits 1:1 on DATA_05 (Fix 2).
            let hLoss = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: model)
            defer { hLoss.teardown() }
            hLoss.gatt.prepareForConnect(model: model)
            hLoss.setHistoryAck(true)

            let oldEvOn04 = SyntheticOffloadHarness.liveEventFrame(unix: hLoss.baseUnix + 2, kind: 14, seq: 5, family: family)
            let unknownEv = SyntheticOffloadHarness.liveEventFrame(unix: hLoss.baseUnix + 2, kind: 14, seq: 6, family: family)

            await hLoss.startSync()
            hLoss.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: dataOrigin)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: hLoss.baseUnix + idx, family: family)
                hLoss.feedFrame(rec, origin: dataOrigin)
            }
            hLoss.feedFrame(oldEvOn04, origin: eventOrigin)
            hLoss.feedFrame(SyntheticOffloadHarness.endFrame(trim: 951, says: 5, unix: hLoss.baseUnix + 5, family: family), origin: dataOrigin)
            await hLoss.offload.flushBackfillQueueForTest()
            await hLoss.feedComplete()

            let trimAfterEv04Loss = try await hLoss.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterEv04Loss = try await hLoss.store.cursor("strap_asked_block:my-whoop")
            #expect(hLoss.sentAckPayloads.isEmpty)
            #expect(trimAfterEv04Loss == nil)
            #expect((holdAfterEv04Loss ?? 0) != 0)

            await hLoss.startSync()
            hLoss.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: dataOrigin)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: hLoss.baseUnix + idx, family: family)
                hLoss.feedFrame(rec, origin: dataOrigin)
            }
            hLoss.feedFrame(unknownEv, origin: .unknown)
            hLoss.feedFrame(SyntheticOffloadHarness.endFrame(trim: 951, says: 5, unix: hLoss.baseUnix + 5, family: family), origin: dataOrigin)
            await hLoss.offload.flushBackfillQueueForTest()
            await hLoss.feedComplete()

            let trimAfterUnknownLoss = try await hLoss.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterUnknownLoss = try await hLoss.store.cursor("strap_asked_block:my-whoop")
            #expect(hLoss.sentAckPayloads.isEmpty)
            #expect(trimAfterUnknownLoss == nil)
            #expect((holdAfterUnknownLoss ?? 0) != 0)
            hLoss.teardown()
        }
    }

    /// 10. Build 9 Review Blockers 1 & 2 end-to-end through `WhoopOffloadCoordinator`:
    ///  - Complete 88-frame DATA_05 + 1 CRC-damaged DATA_05 frame holds with 0 ACKs and persisted `strap_asked_min == 88`;
    ///    next clean 88-frame DATA_05 replay clears hold, emits exact ACK, and passes Block 2.
    ///  - 4 records + DATA_05 event carrying corrupt `UInt32.max` clock holds with 0 ACKs on BOTH WHOOP 4 and WHOOP 5/MG.
    @Test func build9DamagedEvent04DoesNotWedgeReplayAndMaxEndUnixHoldsForBothFamilies() async throws {
        let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)

        // Blocker 1 end-to-end on WHOOP 5/MG: 88 intact DATA_05 + 1 CRC-damaged DATA_05 -> holds (min == 88), clean 88 recovers.
        do {
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: .whoop5mg)
            h.setHistoryAck(true)

            let recs1 = try (0..<30).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }
            let cons1 = (0..<55).map { SyntheticOffloadHarness.consoleFrame(index: $0, unix: h.baseUnix + $0, family: .whoop5) }
            let evs1 = [
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 5, kind: 123, seq: 1, family: .whoop5),
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 12, kind: 3, seq: 2, family: .whoop5),
                SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 29, kind: 63, seq: 3, family: .whoop5),
            ]
            var damagedData05 = SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 600, kind: 14, seq: 99, family: .whoop5)
            damagedData05[damagedData05.count - 1] ^= 0xFF

            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: .dataChannel)
            for f in recs1 { h.feedFrame(f, origin: .dataChannel) }
            h.feedFrame(damagedData05, origin: .dataChannel)
            for f in cons1 + evs1 { h.feedFrame(f, origin: .dataChannel) }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 961, says: 88, unix: h.baseUnix + 600, family: .whoop5), origin: .dataChannel)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let minAfterBroken = try await h.store.cursor("strap_asked_min:my-whoop")
            let trimAfterBroken = try await h.store.cursor(WhoopStore.strapTrimCursor)
            #expect(h.sentAckPayloads.isEmpty)
            #expect(trimAfterBroken == nil)
            #expect(minAfterBroken == 88)

            // Clean 88-frame DATA_05 replay clears hold and Block 2 drains cleanly.
            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: .dataChannel)
            for f in recs1 + cons1 + evs1 { h.feedFrame(f, origin: .dataChannel) }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 961, says: 88, unix: h.baseUnix + 660, family: .whoop5), origin: .dataChannel)
            await h.offload.flushBackfillQueueForTest()

            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: .dataChannel)
            for idx in 0..<5 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + 100 + idx, family: .whoop5)
                h.feedFrame(rec, origin: .dataChannel)
            }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 962, says: 5, unix: h.baseUnix + 700, family: .whoop5), origin: .dataChannel)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let trimAfterRecovery = try await h.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterRecovery = try await h.store.cursor("strap_asked_block:my-whoop")
            #expect(h.sentAckPayloads == [
                SyntheticOffloadHarness.endPayload(trim: 961),
                SyntheticOffloadHarness.endPayload(trim: 962),
            ])
            #expect(trimAfterRecovery == 962)
            #expect(holdAfterRecovery == 0)
            h.teardown()
        }

        // Blocker 2 end-to-end across BOTH WHOOP 4 and WHOOP 5/MG: UInt32.max event clock must NOT ACK 4+1 DATA_05 event.
        for model in [WhoopModel.whoop4, WhoopModel.whoop5mg] {
            let family = model.deviceFamily
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: model)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: model)
            h.setHistoryAck(true)

            let maxClockEvOn05 = SyntheticOffloadHarness.liveEventFrame(unix: Int(UInt32.max), kind: 14, seq: 6, family: family)
            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: .dataChannel)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + idx, family: family)
                h.feedFrame(rec, origin: .dataChannel)
            }
            h.feedFrame(maxClockEvOn05, origin: .dataChannel)
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 971, says: 5, unix: h.baseUnix + 600, family: family), origin: .dataChannel)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let trimAfterMaxEnd = try await h.store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterMaxEnd = try await h.store.cursor("strap_asked_block:my-whoop")
            #expect(h.sentAckPayloads.isEmpty)
            #expect(trimAfterMaxEnd == nil)
            #expect((holdAfterMaxEnd ?? 0) != 0)
            h.teardown()
        }

        // Blocker 3 end-to-end across BOTH WHOOP 4 and WHOOP 5/MG: 4 records ending at R + valid DATA_05 event
        // at R+1 + END declaring 5 with sentinel endUnix (UInt32.max or 0) MUST HOLD with 0 ACKs!
        for model in [WhoopModel.whoop4, WhoopModel.whoop5mg] {
            let family = model.deviceFamily
            for badEndUnix in [Int(UInt32.max), 0] {
                let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: model)
                defer { h.teardown() }
                h.gatt.prepareForConnect(model: model)
                h.setHistoryAck(true)

                await h.startSync()
                h.feedFrame(SyntheticOffloadHarness.startFrame(family: family), origin: .dataChannel)
                for idx in 0..<4 {
                    let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + idx, family: family)
                    h.feedFrame(rec, origin: .dataChannel)
                }
                let evOn05 = SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 4, kind: 14, seq: 7, family: family)
                h.feedFrame(evOn05, origin: .dataChannel)
                h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 972, says: 5, unix: badEndUnix, family: family), origin: .dataChannel)
                await h.offload.flushBackfillQueueForTest()
                await h.feedComplete()

                let trimAfterBadEnd = try await h.store.cursor(WhoopStore.strapTrimCursor)
                let holdAfterBadEnd = try await h.store.cursor("strap_asked_block:my-whoop")
                #expect(h.sentAckPayloads.isEmpty)
                #expect(trimAfterBadEnd == nil)
                #expect((holdAfterBadEnd ?? 0) != 0)
                h.teardown()
            }
        }
    }

    /// 11. Build 10 Block 56 end-to-end through `WhoopOffloadCoordinator` on `.whoop5mg`:
    ///  - Feeding the exact Block 56 mix (`9` type-47 + `8` historical DATA_05 type-48 + `33` type-50 +
    ///    `2` unfamiliar-routing CRC-valid type-54 wrappers) on `fd4b0005` (`DATA_05`) drains cleanly,
    ///    emits exact ACK, retains `rawBatches` with `frameCount == 52`, records `0` false offload
    ///    `invalidRouting` rejections, and passes Block 57.
    ///  - CRC-corrupt type-54 on `DATA_05` and unfamiliar-routing type-54 on non-`DATA_05` hold with `0` ACKs.
    @Test func build10Block56PuffinWrappersDrainOnWhoop5Data05AndRejectCorruptOrWrongChannel() async throws {
        func framedWithRouting(_ inner: [UInt8], routing: UInt16) -> [UInt8] {
            let declLen = inner.count + 4
            let header: [UInt8] = [
                0xAA, 0x01,
                UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF),
                UInt8(routing & 0xFF), UInt8((routing >> 8) & 0xFF),
            ]
            let crc16 = crc16Modbus(header)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)]
                + inner + SyntheticOffloadHarness.le32(Int(crc32(inner)))
        }
        func makePuffinWrapper(type: UInt8, seq: UInt8, routing: UInt16, tag: UInt8) -> [UInt8] {
            framedWithRouting([type, seq, 0x00, tag, 0x11, 0x22, 0x33, 0x44], routing: routing)
        }

        let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)
        let dataOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5DataNotifyChar)
        #expect(dataOrigin == .dataChannel)

        // Part A: Block 56 mix (9/8/33/2 unfamiliar-routing CRC-valid type-54 on fd4b0005 DATA_05) drains cleanly and Block 57 passes.
        do {
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: .whoop5mg)
            h.setHistoryAck(true)

            let recs56 = try (0..<9).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }
            let evs56 = (0..<8).map { SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + $0, kind: 63, seq: UInt8($0 + 1), family: .whoop5) }
            let cons56 = (0..<33).map { SyntheticOffloadHarness.consoleFrame(index: $0, unix: h.baseUnix + $0, family: .whoop5) }
            let type54A = makePuffinWrapper(type: 54, seq: 1, routing: 0x0102, tag: 0xA1)
            let type54B = makePuffinWrapper(type: 54, seq: 2, routing: 0x0405, tag: 0xB2)

            await h.startSync()
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recs56 + evs56 + cons56 + [type54A, type54B] {
                h.feedFrame(f, origin: dataOrigin)
            }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 981, says: 52, unix: h.baseUnix + 600, family: .whoop5), origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()

            let trimAfter56 = try await h.store.cursor(WhoopStore.strapTrimCursor)
            #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 981)])
            #expect(trimAfter56 == 981)
            #expect(h.gatt.router.rejectTally.count(.invalidRouting) == 0)

            // Block 57 passes in the same sync.
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<5 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + 100 + idx, family: .whoop5)
                h.feedFrame(rec, origin: dataOrigin)
            }
            h.feedFrame(SyntheticOffloadHarness.endFrame(trim: 982, says: 5, unix: h.baseUnix + 660, family: .whoop5), origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let trimAfter57 = try await h.store.cursor(WhoopStore.strapTrimCursor)
            #expect(h.sentAckPayloads == [
                SyntheticOffloadHarness.endPayload(trim: 981),
                SyntheticOffloadHarness.endPayload(trim: 982),
            ])
            #expect(trimAfter57 == 982)
            let batches = try await h.store.pendingRawBatches(limit: 10)
            let batch56 = batches.first { $0.batchId.hasPrefix("hist-my-whoop-981-") }
            #expect(batch56?.frameCount == 52)
            h.teardown()
        }

        // Part B: CRC-corrupt type-54 on DATA_05 and unfamiliar-routing type-54 on non-DATA_05 hold with 0 ACKs.
        do {
            var bad54 = makePuffinWrapper(type: 54, seq: 1, routing: 0x0102, tag: 0xA1)
            bad54[bad54.count - 1] ^= 0xFF
            let validUnfamiliar54 = makePuffinWrapper(type: 54, seq: 2, routing: 0x0405, tag: 0xB2)
            let eventOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5EventNotifyChar)

            let negCases: [([UInt8], StrapFrameOrigin, Int)] = [
                (bad54, dataOrigin, 983),
                (validUnfamiliar54, eventOrigin, 984),
                (validUnfamiliar54, .unknown, 985),
            ]
            for (frameToReject, origin, trimVal) in negCases {
                let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
                defer { h.teardown() }
                h.gatt.prepareForConnect(model: .whoop5mg)
                h.setHistoryAck(true)

                await h.startSync()
                h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
                for idx in 0..<4 {
                    let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + idx, family: .whoop5)
                    h.feedFrame(rec, origin: dataOrigin)
                }
                h.feedFrame(frameToReject, origin: origin)
                h.feedFrame(SyntheticOffloadHarness.endFrame(trim: trimVal, says: 5, unix: h.baseUnix + 700, family: .whoop5), origin: dataOrigin)
                await h.offload.flushBackfillQueueForTest()
                await h.feedComplete()

                let trimAfterBad = try await h.store.cursor(WhoopStore.strapTrimCursor)
                let holdAfterBad = try await h.store.cursor("strap_asked_block:my-whoop")
                #expect(h.sentAckPayloads.isEmpty)
                #expect(trimAfterBad == nil)
                #expect((holdAfterBad ?? 0) != 0)
                h.teardown()
            }
        }
    }

    /// 12. Build 10 V2 iOS channel isolation, half-frame hygiene, async pre-acceptance fix, and `held-block-stop` continuation:
    ///  - `BleGattTransport.shouldRouteFrameToOffload` scopes body + broken frames strictly to `DATA_05` plus intact `CMD_03` `METADATA`.
    ///  - Half-frame waiting on `EVENT_04` or `fd4b0007` at `HISTORY_END` (`noteHalfFrames`) and damaged `EVENT_04` NEVER poison `DATA_05`.
    ///  - `HISTORY_START` + records arriving BEFORE CoreBluetooth `didWriteValueFor` settles drain cleanly with `1` ACK (zero `frameMissed`).
    ///  - `stopSync` exits as `"held-block-stop"`, surfaces `state.syncNote == .notWhole`, and triggers continuation when `trimAdvanced && persistedSensorRows`.
    @Test func build10V2IosOffloadChannelIsolationPreAcceptanceAndHeldBlockContinue() async throws {
        let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)
        let dataOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5DataNotifyChar)
        let eventOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5EventNotifyChar)
        let cmdOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5CmdNotifyChar)
        let auxOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5UnnamedNotifyChar)

        // 1. Strict channel routing predicate (`shouldRouteFrameToOffload`).
        let validRecord = try SyntheticOffloadHarness.recordFrame(unix: Int(nowInstant.timeIntervalSince1970) - 60, family: .whoop5)
        let validEnd = SyntheticOffloadHarness.endFrame(trim: 990, says: 5, family: .whoop5)
        var corruptFrame = validRecord
        corruptFrame[corruptFrame.count - 1] ^= 0xFF
        let validEvent = SyntheticOffloadHarness.liveEventFrame(unix: Int(nowInstant.timeIntervalSince1970) - 10, family: .whoop5)

        #expect(BleGattTransport.shouldRouteFrameToOffload(validRecord, origin: dataOrigin, family: .whoop5))
        #expect(BleGattTransport.shouldRouteFrameToOffload(corruptFrame, origin: dataOrigin, family: .whoop5))
        #expect(BleGattTransport.shouldRouteFrameToOffload(validEnd, origin: cmdOrigin, family: .whoop5))
        #expect(!BleGattTransport.shouldRouteFrameToOffload(corruptFrame, origin: cmdOrigin, family: .whoop5))
        #expect(!BleGattTransport.shouldRouteFrameToOffload(validEvent, origin: eventOrigin, family: .whoop5))
        #expect(!BleGattTransport.shouldRouteFrameToOffload(corruptFrame, origin: eventOrigin, family: .whoop5))
        #expect(!BleGattTransport.shouldRouteFrameToOffload(validRecord, origin: auxOrigin, family: .whoop5))
        #expect(!BleGattTransport.shouldRouteFrameToOffload(corruptFrame, origin: auxOrigin, family: .whoop5))

        // 2. Async pre-acceptance fix + damaged EVENT_04 + non-DATA_05 half-frame hygiene:
        //    Do NOT set historyRequestIsAccepted manually in onSend; verify startBackfillOnWire sets it synchronously.
        do {
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: .whoop5mg)
            h.setHistoryAck(true)
            h.gatt.offload = h.offload
            h.offload.onSend = { [weak h] command, payload, _ in
                guard let h else { return false }
                h.sentCommands.append(command)
                if command == .historicalDataResult {
                    h.gatt.offloadAckCoverage.queuedAcknowledgement()
                    h.gatt.offloadAckCoverage.completedAcknowledgement(success: true)
                    h.sentAckPayloads.append(payload)
                }
                return true
            }

            // Seed a waiting half-frame on EVENT_04 and non-frame bytes on fd4b0007 (never brought a frame).
            let half04 = Array(validEvent.prefix(6))
            _ = BleGattTransport.reassemble(half04, characteristic: BleGattTransport.whoop5EventNotifyChar,
                                            family: .whoop5, using: &h.gatt.reassemblers)
            _ = BleGattTransport.reassemble([0x01, 0x02, 0x03], characteristic: BleGattTransport.whoop5UnnamedNotifyChar,
                                            family: .whoop5, using: &h.gatt.reassemblers)

            await h.startSync()
            #expect(h.offload.historyRequestIsAccepted)
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + idx, family: .whoop5)
                h.feedFrame(rec, origin: dataOrigin)
            }
            // Interleaved damaged EVENT_04 + intact DATA_05 event -> damaged 04 stays isolated, DATA_05 event credits 1:1.
            h.feedFrame(corruptFrame, origin: eventOrigin)
            h.feedFrame(SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 5000, kind: 7, seq: 1, family: .whoop5),
                        origin: dataOrigin)
            let end991 = SyntheticOffloadHarness.endFrame(trim: 991, says: 5, unix: h.baseUnix + 5010, family: .whoop5)
            h.gatt.noteHalfFrames(at: end991, on: BleGattTransport.whoop5DataNotifyChar, family: .whoop5)
            h.feedFrame(end991, origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let trim991 = try await h.store.cursor(WhoopStore.strapTrimCursor)
            #expect(h.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 991)])
            #expect(trim991 == 991)

            // Write failure on SEND_HISTORICAL_DATA clears acceptance and exits backfilling cleanly.
            await h.startSync()
            h.gatt.trackCommandWrite(.sendHistoricalData, writeType: .withResponse)
            #expect(h.offload.backfilling && h.offload.historyRequestIsAccepted)
            h.gatt.settleCommandWriteReceipt(success: false)
            #expect(!h.offload.historyRequestIsAccepted && !h.offload.backfilling)
            h.teardown()
        }

        // 3. `stopSync` exits as `"held-block-stop"` and surfaces `state.syncNote == .notWhole` (not hidden as `"aborted by user"`).
        do {
            let hCont = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hCont.teardown() }
            hCont.gatt.prepareForConnect(model: .whoop5mg)
            hCont.setHistoryAck(true)

            // Sync 1: Block 994 drains cleanly, then Block 995 fails with a CRC-damaged DATA_05 frame (persisting hold).
            await hCont.startSync()
            hCont.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<5 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: hCont.baseUnix + idx, family: .whoop5)
                hCont.feedFrame(rec, origin: dataOrigin)
            }
            hCont.feedFrame(SyntheticOffloadHarness.endFrame(trim: 994, says: 5, unix: hCont.baseUnix + 60, family: .whoop5), origin: dataOrigin)
            await hCont.offload.flushBackfillQueueForTest()
            #expect(hCont.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 994)])

            hCont.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: hCont.baseUnix + 10 + idx, family: .whoop5)
                hCont.feedFrame(rec, origin: dataOrigin)
            }
            hCont.feedFrame(corruptFrame, origin: dataOrigin)
            hCont.feedFrame(SyntheticOffloadHarness.endFrame(trim: 995, says: 5, unix: hCont.baseUnix + 120, family: .whoop5), origin: dataOrigin)
            await hCont.offload.flushBackfillQueueForTest()
            await hCont.feedComplete()

            // Sync 2: Repeated damaged Block 995 triggers `stopSync` -> `"held-block-stop"` -> `.notWhole` surfaced!
            await hCont.startSync()
            hCont.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<4 {
                let rec = try SyntheticOffloadHarness.recordFrame(unix: hCont.baseUnix + 10 + idx, family: .whoop5)
                hCont.feedFrame(rec, origin: dataOrigin)
            }
            hCont.feedFrame(corruptFrame, origin: dataOrigin)
            hCont.feedFrame(SyntheticOffloadHarness.endFrame(trim: 995, says: 5, unix: hCont.baseUnix + 120, family: .whoop5), origin: dataOrigin)
            await hCont.offload.flushBackfillQueueForTest()

            #expect(!hCont.offload.backfilling)
            #expect(hCont.sentCommands.contains(.abortHistoricalTransmits))
            #expect(hCont.state.syncNote == .notWhole)
            hCont.teardown()
        }

        // 4. Blocker 5: Correlated vs failed/pending/uncorrelated/rev-0 GET_DATA_RANGE replies + wrap-safe ring proof.
        do {
            func makeWhoop5DataRangeReply(seq: UInt8, respSeq: UInt8, result: UInt8,
                                          read: UInt32, write: UInt32, cap: UInt32,
                                          revision: UInt8 = 1, bodyLength: Int = 65,
                                          newestUnix: UInt32? = nil) -> [UInt8] {
                var inner = [UInt8](repeating: 0, count: 5 + bodyLength)
                inner[0] = 0x24           // COMMAND_RESPONSE
                inner[1] = seq            // strap seq
                inner[2] = WhoopCommand.getDataRange.rawValue
                inner[3] = respSeq        // host seq echo
                inner[4] = result         // 0=FAIL, 1=SUCCESS, 2=PENDING
                if bodyLength > 0 { inner[5] = revision }
                func put32(_ off: Int, _ v: UInt32) {
                    guard off + 4 <= inner.count else { return }
                    for k in 0..<4 { inner[off + k] = UInt8((v >> (8 * k)) & 0xFF) }
                }
                put32(14, write)          // body+9 = cmdOff(10)+12 = frame[22] = inner[14]
                put32(18, read)           // body+13 = cmdOff(10)+16 = frame[26] = inner[18]
                put32(26, cap)            // body+21 = cmdOff(10)+24 = frame[34] = inner[26]
                if let newestUnix, bodyLength >= 65 {
                    put32(40, newestUnix) // timestamp inside structured body for unmatched-reply regression
                }
                let declLen = inner.count + 4
                let header: [UInt8] = [0xAA, 0x01, UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF), 0x01, 0x00]
                let crc16 = crc16Modbus(header)
                let crcVal = crc32(inner)
                return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)]
                    + inner + SyntheticOffloadHarness.le32(Int(crcVal))
            }

            let hRange = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hRange.teardown() }
            hRange.gatt.prepareForConnect(model: .whoop5mg)
            hRange.setHistoryAck(true)

            // Seed persisted hold on trim=630 (4 of 5 records).
            await hRange.startSync()
            hRange.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<4 {
                hRange.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hRange.baseUnix + idx, family: .whoop5),
                                 origin: dataOrigin)
            }
            hRange.feedFrame(SyntheticOffloadHarness.endFrame(trim: 630, says: 5, unix: hRange.baseUnix + 60, family: .whoop5),
                             origin: dataOrigin)
            await hRange.offload.flushBackfillQueueForTest()
            await hRange.feedComplete()
            #expect(hRange.sentAckPayloads.isEmpty)

            // Uncorrelated (resp_seq=99 != sent 11), legacy 27-byte rev-0, failed (result=0), and pending (result=2)
            // replies MUST ALL be rejected (0 range authority)!
            hRange.gatt.recordSentGetDataRangeForTest(seq: 11)
            let wrongSeqWithTs = makeWhoop5DataRangeReply(seq: 1, respSeq: 99, result: 1, read: 635, write: 700, cap: 1024,
                                                          newestUnix: UInt32(hRange.baseUnix + 100))
            let legacyShortRev0 = makeWhoop5DataRangeReply(seq: 2, respSeq: 11, result: 1, read: 635, write: 700, cap: 1024,
                                                           revision: 0, bodyLength: 27)
            let failedReply = makeWhoop5DataRangeReply(seq: 3, respSeq: 11, result: 0, read: 635, write: 700, cap: 1024)
            let pendingReply = makeWhoop5DataRangeReply(seq: 4, respSeq: 11, result: 2, read: 635, write: 700, cap: 1024)
            hRange.offload.handleWhoop5Frame(wrongSeqWithTs, isOffload: false, origin: cmdOrigin)
            hRange.offload.handleWhoop5Frame(legacyShortRev0, isOffload: false, origin: cmdOrigin)
            hRange.offload.handleWhoop5Frame(failedReply, isOffload: false, origin: cmdOrigin)
            hRange.offload.handleWhoop5Frame(pendingReply, isOffload: false, origin: cmdOrigin)

            await hRange.startSync()
            hRange.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 20..<25 {
                hRange.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hRange.baseUnix + idx, family: .whoop5),
                                 origin: dataOrigin)
            }
            hRange.feedFrame(SyntheticOffloadHarness.endFrame(trim: 640, says: 5, unix: hRange.baseUnix + 120, family: .whoop5),
                             origin: dataOrigin)
            await hRange.offload.flushBackfillQueueForTest()
            await hRange.feedComplete()
            #expect(hRange.sentAckPayloads.isEmpty, "uncorrelated/failed/pending GET_DATA_RANGE must NOT clear persisted hold")

            // Correlated SUCCESS(1) reply with genuine external trim [read=635, write=700, cap=1024] DOES clear held 630!
            hRange.gatt.recordSentGetDataRangeForTest(seq: 12)
            let goodReply = makeWhoop5DataRangeReply(seq: 4, respSeq: 12, result: 1, read: 635, write: 700, cap: 1024)
            hRange.offload.handleWhoop5Frame(goodReply, isOffload: false, origin: cmdOrigin)

            await hRange.startSync()
            hRange.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 20..<25 {
                hRange.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hRange.baseUnix + idx, family: .whoop5),
                                 origin: dataOrigin)
            }
            hRange.feedFrame(SyntheticOffloadHarness.endFrame(trim: 640, says: 5, unix: hRange.baseUnix + 180, family: .whoop5),
                             origin: dataOrigin)
            await hRange.offload.flushBackfillQueueForTest()
            await hRange.feedComplete()
            #expect(hRange.sentAckPayloads == [SyntheticOffloadHarness.endPayload(trim: 640)])
            hRange.teardown()

            // Wrap counterexample end-to-end: cap=1024, read=1000, write=20, held=4, END=8 -> MUST HOLD (0 ACKs)!
            let hWrap = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hWrap.teardown() }
            hWrap.gatt.prepareForConnect(model: .whoop5mg)
            hWrap.setHistoryAck(true)

            await hWrap.startSync()
            hWrap.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<4 {
                hWrap.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hWrap.baseUnix + idx, family: .whoop5),
                                origin: dataOrigin)
            }
            hWrap.feedFrame(SyntheticOffloadHarness.endFrame(trim: 4, says: 5, unix: hWrap.baseUnix + 60, family: .whoop5),
                            origin: dataOrigin)
            await hWrap.offload.flushBackfillQueueForTest()
            await hWrap.feedComplete()

            hWrap.gatt.recordSentGetDataRangeForTest(seq: 13)
            let wrapReply = makeWhoop5DataRangeReply(seq: 5, respSeq: 13, result: 1, read: 1000, write: 20, cap: 1024)
            hWrap.offload.handleWhoop5Frame(wrapReply, isOffload: false, origin: cmdOrigin)

            await hWrap.startSync()
            hWrap.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 20..<25 {
                hWrap.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hWrap.baseUnix + idx, family: .whoop5),
                                origin: dataOrigin)
            }
            hWrap.feedFrame(SyntheticOffloadHarness.endFrame(trim: 8, says: 5, unix: hWrap.baseUnix + 180, family: .whoop5),
                            origin: dataOrigin)
            await hWrap.offload.flushBackfillQueueForTest()
            await hWrap.feedComplete()
            #expect(hWrap.sentAckPayloads.isEmpty, "wrap counterexample (read=1000, write=20, cap=1024, held=4, END=8) MUST HOLD")
            hWrap.teardown()
        }

        // 5. Blocker 10: Synchronously refused SEND_HISTORICAL_DATA dispatch (e.g. disconnected / missing write char)
        //    must immediately tear down (`historyRequestIsAccepted == false`, `!backfilling`) so zero stale frames enter.
        do {
            let hRefuse = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hRefuse.teardown() }
            hRefuse.gatt.prepareForConnect(model: .whoop5mg)
            hRefuse.setHistoryAck(true)
            hRefuse.offload.onSend = { command, _, _ in
                if command == .sendHistoricalData { return false }
                return true
            }

            await hRefuse.startSync()
            #expect(!hRefuse.offload.historyRequestIsAccepted)
            #expect(!hRefuse.offload.backfilling)

            // Subsequent history frames arriving on DATA_05 must NOT enter an unsubmitted attempt or emit ACKs.
            hRefuse.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for idx in 0..<5 {
                hRefuse.feedFrame(try SyntheticOffloadHarness.recordFrame(unix: hRefuse.baseUnix + idx, family: .whoop5),
                                  origin: dataOrigin)
            }
            hRefuse.feedFrame(SyntheticOffloadHarness.endFrame(trim: 999, says: 5, unix: hRefuse.baseUnix + 60, family: .whoop5),
                              origin: dataOrigin)
            await hRefuse.offload.flushBackfillQueueForTest()
            #expect(hRefuse.sentAckPayloads.isEmpty)
            #expect(!hRefuse.offload.historyRequestIsAccepted)
            hRefuse.teardown()
        }
    }

    /// 13. Build 12 iOS offload contract (V4 Blockers 5, 6, 10):
    ///  - Clock-changed empty END after an accepted, raw-durable, ACK-submitted WHOOP 5/MG block A holds
    ///    fail-closed (`held-block-stop`, `.notWhole`, NO false terminal coverage, NO extra ACK).
    ///  - Blocker 10: opcode-20 (`ABORT_HISTORICAL_TRANSMITS`) fences old trailing repeated ENDs until
    ///    opcode-20 settles; `SEND_HISTORICAL_DATA(22)` is NOT sent until opcode-20 settles AND a fresh
    ///    correlated 65-byte rev-1 `GET_DATA_RANGE(34)` reply arrives (malformed 27-byte rev-0, unmatched
    ///    timestamp-bearing reply, or timeout fails closed WITHOUT transmitting `SEND_HISTORICAL_DATA`).
    ///  - With fresh correlated 65-byte rev-1 range at `read == A.page`, verified 62/62 successor B emits
    ///    exact opcode-23 payloads `[1]+A` then `[1]+B` only, clears the persisted hold, drains block C +
    ///    `HISTORY_COMPLETE`, and clears `.notWhole`.
    ///  - Blocker 6: Switching to peek mode (`historyAck == false`) after consented A NEVER clears A's
    ///    hold or advances `strap_trim`; peek mode on Attempt 1 never confirms host submission either.
    @Test func coveredEndDoesNotPoisonNextIOSOffload() async throws {
        func makePaddedWhoop5End(trim: UInt32, secondWord: [UInt8] = [0x10, 0x00, 0x00, 0x00],
                                 says: Int, unix: UInt32, subsec: UInt16 = 0x370A, seq: UInt8 = 0x6A) -> [UInt8] {
            let ss: [UInt8] = [UInt8(subsec & 0xFF), UInt8((subsec >> 8) & 0xFF)]
            let inner: [UInt8] = [49, seq, 2]
                + SyntheticOffloadHarness.le32(Int(truncatingIfNeeded: unix))
                + ss
                + SyntheticOffloadHarness.le32(says)
                + SyntheticOffloadHarness.le32(Int(truncatingIfNeeded: trim))
                + secondWord
                + [0, 0, 0]
            return SyntheticOffloadHarness.framed(inner)
        }
        func makeWhoop5DataRangeReply(seq: UInt8, respSeq: UInt8, result: UInt8,
                                      read: UInt32, write: UInt32, cap: UInt32,
                                      revision: UInt8 = 1, bodyLength: Int = 65,
                                      newestUnix: UInt32? = nil) -> [UInt8] {
            var inner = [UInt8](repeating: 0, count: 5 + bodyLength)
            inner[0] = 0x24
            inner[1] = seq
            inner[2] = WhoopCommand.getDataRange.rawValue
            inner[3] = respSeq
            inner[4] = result
            if bodyLength > 0 { inner[5] = revision }
            func put32(_ off: Int, _ v: UInt32) {
                guard off + 4 <= inner.count else { return }
                for k in 0..<4 { inner[off + k] = UInt8((v >> (8 * k)) & 0xFF) }
            }
            put32(14, write)
            put32(18, read)
            put32(26, cap)
            if let newestUnix, bodyLength >= 65 {
                put32(40, newestUnix)
            }
            let declLen = inner.count + 4
            let header: [UInt8] = [0xAA, 0x01, UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF), 0x01, 0x00]
            let crc16 = crc16Modbus(header)
            let crcVal = crc32(inner)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)]
                + inner + SyntheticOffloadHarness.le32(Int(crcVal))
        }
        func makeWhoop5AbortReply(seq: UInt8, respSeq: UInt8, result: UInt8 = 1) -> [UInt8] {
            let inner: [UInt8] = [0x24, seq, WhoopCommand.abortHistoricalTransmits.rawValue, respSeq, result]
            let declLen = inner.count + 4
            let header: [UInt8] = [0xAA, 0x01, UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF), 0x01, 0x00]
            let crc16 = crc16Modbus(header)
            let crcVal = crc32(inner)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)]
                + inner + SyntheticOffloadHarness.le32(Int(crcVal))
        }

        let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)
        let dataOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5DataNotifyChar)
        let cmdOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5CmdNotifyChar)
        let secondWord: [UInt8] = [0x10, 0x00, 0x00, 0x00]
        let trimA: UInt32 = 1014
        let trimB: UInt32 = 1018
        let trimC: UInt32 = 1022
        let ackPayloadA = [0x01] + SyntheticOffloadHarness.le32(Int(trimA)) + secondWord
        let ackPayloadB = [0x01] + SyntheticOffloadHarness.le32(Int(trimB)) + secondWord
        let ackPayloadC = [0x01] + SyntheticOffloadHarness.le32(Int(trimC)) + secondWord

        // Part A: Covered clock-only empty END -> opcode-20 abort fence drops trailing repeated END ->
        // SEND_HISTORICAL_DATA waits for opcode-20 settlement AND fresh rev-1 GET_DATA_RANGE -> malformed/unmatched/timeout
        // fails closed -> valid rev-1 fresh range unlocks B & C drain!
        do {
            let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { h.teardown() }
            h.gatt.prepareForConnect(model: .whoop5mg)
            h.setHistoryAck(true)
            h.offload.abortSettleTimeoutForTest = .seconds(2)
            h.offload.freshRangeWaitTimeoutForTest = .milliseconds(120)

            let recsA = try (0..<60).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }
            var framesB: [[UInt8]] = []
            for idx in 0..<60 {
                if idx == 30 {
                    framesB.append(SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 100 + 30, kind: 29, seq: 30, family: .whoop5))
                    framesB.append(SyntheticOffloadHarness.liveEventFrame(unix: h.baseUnix + 100 + 31, kind: 110, seq: 31, family: .whoop5))
                }
                framesB.append(try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + 100 + idx, family: .whoop5))
            }
            let recsC = try (200..<205).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }

            let endA = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 60, unix: UInt32(h.baseUnix + 600), seq: 1)
            let endAClock = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 60, unix: UInt32(h.baseUnix + 601), seq: 2)
            let endATrailing = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 60, unix: UInt32(h.baseUnix + 602), seq: 3)
            let endB = makePaddedWhoop5End(trim: trimB, secondWord: secondWord, says: 62, unix: UInt32(h.baseUnix + 720), seq: 4)
            let endC = makePaddedWhoop5End(trim: trimC, secondWord: secondWord, says: 5, unix: UInt32(h.baseUnix + 780), seq: 5)

            // Attempt 1: initial correlated 65-byte rev-1 GET_DATA_RANGE, Block A (60/60) ACKed, then clock-changed empty END A held.
            await h.startSync()
            h.gatt.recordSentGetDataRangeForTest(seq: 21)
            h.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 1, respSeq: 21, result: 1, read: 1000, write: 1090, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsA { h.feedFrame(f, origin: dataOrigin) }
            h.feedFrame(endA, origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            #expect(h.sentAckPayloads == [ackPayloadA])

            // Gate bonded=false while flushing endAClock so we can assert Attempt 1's fail-closed stop & abort fence.
            h.state.bonded = false
            h.feedFrame(endAClock, origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            h.state.bonded = true

            #expect(h.sentAckPayloads == [ackPayloadA], "zero extra ACK for clock-changed empty END")
            #expect(!h.offload.backfilling, "attempt 1 must stop fail-closed on covered candidate hold")
            #expect(h.sentCommands.contains(.abortHistoricalTransmits))
            #expect(h.offload.abortFenceActive, "opcode-20 abort fence must remain active until abort settles")
            #expect(h.state.syncNote == .notWhole)
            #expect(!h.gatt.offloadAckCoverage.isComplete, "withheld END must never appear confirmed")
            #expect(h.offload.offloadFreshness != .drained, "no false terminal coverage on attempt 1")

            // Blocker 10: old repeated END arriving while opcode-20 abort is settling MUST be fenced and not poison Attempt 2.
            h.feedFrame(endATrailing, origin: dataOrigin)

            // Attempt 2a: kick syncNow() while abort fence is active -> MUST wait for opcode-20 settlement before
            // sending GET_DATA_RANGE or SEND_HISTORICAL_DATA!
            let sendHistBefore2a = h.sentCommands.filter { $0 == .sendHistoricalData }.count
            let rangeReqsBefore2a = h.sentCommands.filter { $0 == .getDataRange }.count
            h.runtimeDefaults.removeObject(forKey: WhoopOffloadCoordinator.backfillLastAtKey)
            h.offload.syncNow()
            try? await Task.sleep(for: .milliseconds(25))
            #expect(h.sentCommands.filter { $0 == .getDataRange }.count == rangeReqsBefore2a,
                    "must NOT transmit GET_DATA_RANGE before opcode-20 abort settles")
            #expect(h.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBefore2a,
                    "must NOT transmit SEND_HISTORICAL_DATA before opcode-20 abort settles")

            // Settle opcode-20 with correlated COMMAND_RESPONSE -> Attempt 2a requests fresh GET_DATA_RANGE and waits!
            h.gatt.recordSentAbortHistoricalTransmitsForTest(seq: 71)
            h.offload.handleWhoop5Frame(makeWhoop5AbortReply(seq: 9, respSeq: 71, result: 1), isOffload: false, origin: cmdOrigin)
            let rangeReqDeadline = ContinuousClock.now + .seconds(1)
            while h.sentCommands.filter({ $0 == .getDataRange }).count == rangeReqsBefore2a,
                  ContinuousClock.now < rangeReqDeadline {
                try? await Task.sleep(for: .milliseconds(2))
            }
            #expect(!h.offload.abortFenceActive)
            #expect(h.sentCommands.filter { $0 == .getDataRange }.count == rangeReqsBefore2a + 1,
                    "iOS must request a fresh GET_DATA_RANGE when candidate hold is active")
            #expect(h.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBefore2a,
                    "SEND_HISTORICAL_DATA must wait for owned fresh rev-1 GET_DATA_RANGE reply")

            // Blocker 5: legacy 27-byte rev-0 reply and unmatched timestamp-bearing reply MUST be rejected (zero range authority)!
            h.gatt.recordSentGetDataRangeForTest(seq: 22)
            h.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 2, respSeq: 22, result: 1, read: trimA, write: trimA + 87, cap: 131_072,
                                         revision: 0, bodyLength: 27),
                isOffload: false, origin: cmdOrigin
            )
            h.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 3, respSeq: 99, result: 1, read: trimA, write: trimA + 87, cap: 131_072,
                                         newestUnix: UInt32(h.baseUnix + 500)),
                isOffload: false, origin: cmdOrigin
            )
            // Let fresh-range timeout fire -> Attempt 2a fails closed WITHOUT transmitting SEND_HISTORICAL_DATA!
            await h.offload.flushBackfillQueueForTest()
            #expect(h.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBefore2a,
                    "timed-out/malformed fresh range MUST NOT transmit SEND_HISTORICAL_DATA")
            #expect(!h.offload.backfilling)
            #expect(h.sentAckPayloads == [ackPayloadA])

            // Attempt 2b: fresh correlated 65-byte rev-1 GET_DATA_RANGE at A unlocks SEND_HISTORICAL_DATA -> B & C drain!
            let rangeReqsBefore2b = h.sentCommands.filter { $0 == .getDataRange }.count
            h.offload.freshRangeWaitTimeoutForTest = .seconds(2)
            h.runtimeDefaults.removeObject(forKey: WhoopOffloadCoordinator.backfillLastAtKey)
            h.offload.syncNow()
            let waitRange2b = ContinuousClock.now + .seconds(1)
            while h.sentCommands.filter({ $0 == .getDataRange }).count == rangeReqsBefore2b,
                  ContinuousClock.now < waitRange2b {
                try? await Task.sleep(for: .milliseconds(2))
            }
            #expect(h.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBefore2a,
                    "SEND_HISTORICAL_DATA must still wait until fresh rev-1 GET_DATA_RANGE arrives")
            h.gatt.recordSentGetDataRangeForTest(seq: 23)
            h.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 4, respSeq: 23, result: 1, read: trimA, write: trimA + 89, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            await h.offload.flushBackfillQueueForTest()
            #expect(h.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBefore2a + 1,
                    "SEND_HISTORICAL_DATA must transmit once fresh rev-1 GET_DATA_RANGE settles")
            #expect(h.offload.backfilling)

            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in framesB { h.feedFrame(f, origin: dataOrigin) }
            h.feedFrame(endB, origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            #expect(h.sentAckPayloads == [ackPayloadA, ackPayloadB], "exact opcode 23 payloads [1]+A then [1]+B only")

            h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsC { h.feedFrame(f, origin: dataOrigin) }
            h.feedFrame(endC, origin: dataOrigin)
            await h.offload.flushBackfillQueueForTest()
            await h.feedComplete()

            let finalTrim = try await h.store.cursor(WhoopStore.strapTrimCursor)
            let finalHold = try await h.store.cursor("strap_asked_block:my-whoop")
            #expect(h.sentAckPayloads == [ackPayloadA, ackPayloadB, ackPayloadC])
            #expect(finalTrim == Int(trimC))
            #expect(finalHold == 0)
            #expect(h.state.syncNote == nil, ".notWhole must clear after successful completion")
            h.teardown()
        }

        // Part B: Disabled consent (peek mode) on attempt 1 never confirms host submission -> attempt 2 stays held!
        do {
            let hPeek = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hPeek.teardown() }
            hPeek.gatt.prepareForConnect(model: .whoop5mg)
            hPeek.setHistoryAck(false)
            hPeek.offload.abortSettleTimeoutForTest = .milliseconds(50)

            let recsA = try (0..<5).map { try SyntheticOffloadHarness.recordFrame(unix: hPeek.baseUnix + $0, family: .whoop5) }
            let recsB = try (20..<25).map { try SyntheticOffloadHarness.recordFrame(unix: hPeek.baseUnix + $0, family: .whoop5) }
            let endA = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 5, unix: UInt32(hPeek.baseUnix + 600), seq: 1)
            let endAClock = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 5, unix: UInt32(hPeek.baseUnix + 601), seq: 2)
            let endB = makePaddedWhoop5End(trim: trimB, secondWord: secondWord, says: 5, unix: UInt32(hPeek.baseUnix + 720), seq: 3)

            await hPeek.startSync()
            hPeek.gatt.recordSentGetDataRangeForTest(seq: 30)
            hPeek.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 1, respSeq: 30, result: 1, read: 1000, write: 1090, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            hPeek.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsA { hPeek.feedFrame(f, origin: dataOrigin) }
            hPeek.feedFrame(endA, origin: dataOrigin)
            await hPeek.offload.flushBackfillQueueForTest()
            #expect(hPeek.sentAckPayloads.isEmpty, "peek mode must send 0 ACKs")

            hPeek.feedFrame(endAClock, origin: dataOrigin)
            await hPeek.offload.flushBackfillQueueForTest()
            await hPeek.feedComplete()

            // Enable consent for attempt 2 + supply fresh correlated 65-byte rev-1 range at A -> B MUST STAY HELD!
            hPeek.setHistoryAck(true)
            await hPeek.startSync()
            hPeek.gatt.recordSentGetDataRangeForTest(seq: 31)
            hPeek.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 4, respSeq: 31, result: 1, read: trimA, write: trimA + 40, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            hPeek.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsB { hPeek.feedFrame(f, origin: dataOrigin) }
            hPeek.feedFrame(endB, origin: dataOrigin)
            await hPeek.offload.flushBackfillQueueForTest()
            #expect(hPeek.sentAckPayloads.isEmpty, "peek-mode unsubmitted A must never authorize clearing hold for B")
            hPeek.teardown()
        }

        // Part C (Blocker 6 iOS): Create covered candidate A with consent ON -> switch to peek mode (historyAck == false)
        // -> retry B with fresh rev-1 range -> A's hold MUST remain intact and strap_trim MUST NOT advance!
        do {
            let hSwitchPeek = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hSwitchPeek.teardown() }
            hSwitchPeek.gatt.prepareForConnect(model: .whoop5mg)
            hSwitchPeek.setHistoryAck(true)
            hSwitchPeek.offload.abortSettleTimeoutForTest = .milliseconds(50)
            hSwitchPeek.offload.freshRangeWaitTimeoutForTest = .seconds(2)

            let recsA = try (0..<5).map { try SyntheticOffloadHarness.recordFrame(unix: hSwitchPeek.baseUnix + $0, family: .whoop5) }
            let recsB = try (20..<25).map { try SyntheticOffloadHarness.recordFrame(unix: hSwitchPeek.baseUnix + $0, family: .whoop5) }
            let endA = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 5, unix: UInt32(hSwitchPeek.baseUnix + 600), seq: 1)
            let endAClock = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 5, unix: UInt32(hSwitchPeek.baseUnix + 601), seq: 2)
            let endB = makePaddedWhoop5End(trim: trimB, secondWord: secondWord, says: 5, unix: UInt32(hSwitchPeek.baseUnix + 720), seq: 3)

            await hSwitchPeek.startSync()
            hSwitchPeek.gatt.recordSentGetDataRangeForTest(seq: 50)
            hSwitchPeek.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 1, respSeq: 50, result: 1, read: 1000, write: 1090, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            hSwitchPeek.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsA { hSwitchPeek.feedFrame(f, origin: dataOrigin) }
            hSwitchPeek.feedFrame(endA, origin: dataOrigin)
            await hSwitchPeek.offload.flushBackfillQueueForTest()
            #expect(hSwitchPeek.sentAckPayloads == [ackPayloadA])

            hSwitchPeek.state.bonded = false
            hSwitchPeek.feedFrame(endAClock, origin: dataOrigin)
            await hSwitchPeek.offload.flushBackfillQueueForTest()
            hSwitchPeek.state.bonded = true

            // Switch to peek mode before retrying B!
            hSwitchPeek.setHistoryAck(false)
            let rangeBeforePeek = hSwitchPeek.sentCommands.filter { $0 == .getDataRange }.count
            hSwitchPeek.runtimeDefaults.removeObject(forKey: WhoopOffloadCoordinator.backfillLastAtKey)
            hSwitchPeek.offload.syncNow()
            let waitRangePeek = ContinuousClock.now + .seconds(1)
            while hSwitchPeek.sentCommands.filter({ $0 == .getDataRange }).count == rangeBeforePeek,
                  ContinuousClock.now < waitRangePeek {
                try? await Task.sleep(for: .milliseconds(2))
            }
            hSwitchPeek.gatt.recordSentGetDataRangeForTest(seq: 51)
            hSwitchPeek.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 2, respSeq: 51, result: 1, read: trimA, write: trimA + 40, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            await hSwitchPeek.offload.flushBackfillQueueForTest()
            hSwitchPeek.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsB { hSwitchPeek.feedFrame(f, origin: dataOrigin) }
            hSwitchPeek.feedFrame(endB, origin: dataOrigin)
            await hSwitchPeek.offload.flushBackfillQueueForTest()
            await hSwitchPeek.feedComplete()

            let holdAfterPeek = try await hSwitchPeek.store.cursor("strap_asked_block:my-whoop")
            let candAfterPeek = try await hSwitchPeek.store.historyStateString(forKey: "strap_asked_covered_candidate.v1:my-whoop")
            let trimAfterPeek = try await hSwitchPeek.store.cursor(WhoopStore.strapTrimCursor)
            #expect((holdAfterPeek ?? 0) != 0, "peek-mode retry after consented A MUST keep persisted hold intact")
            #expect(candAfterPeek != nil, "peek-mode retry MUST keep covered candidate intact")
            #expect(trimAfterPeek == Int(trimA), "peek-mode retry MUST NOT advance strap_trim")
            #expect(hSwitchPeek.sentAckPayloads == [ackPayloadA])
            hSwitchPeek.teardown()
        }

        // Part D: Live Build 10/12 held-block-stop auto-continue settles opcode-20 abort, requests & awaits fresh
        // correlated 65-byte rev-1 GET_DATA_RANGE before SEND_HISTORICAL_DATA, and recovers successor B cleanly.
        do {
            let hAuto = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
            defer { hAuto.teardown() }
            hAuto.gatt.prepareForConnect(model: .whoop5mg)
            hAuto.setHistoryAck(true)
            hAuto.offload.abortSettleTimeoutForTest = .seconds(2)
            hAuto.offload.freshRangeWaitTimeoutForTest = .seconds(2)

            let recsA = try (0..<60).map { try SyntheticOffloadHarness.recordFrame(unix: hAuto.baseUnix + $0, family: .whoop5) }
            var framesB: [[UInt8]] = []
            for idx in 0..<60 {
                if idx == 30 {
                    framesB.append(SyntheticOffloadHarness.liveEventFrame(unix: hAuto.baseUnix + 100 + 30, kind: 29, seq: 30, family: .whoop5))
                    framesB.append(SyntheticOffloadHarness.liveEventFrame(unix: hAuto.baseUnix + 100 + 31, kind: 110, seq: 31, family: .whoop5))
                }
                framesB.append(try SyntheticOffloadHarness.recordFrame(unix: hAuto.baseUnix + 100 + idx, family: .whoop5))
            }
            let endA = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 60, unix: UInt32(hAuto.baseUnix + 600), seq: 1)
            let endAClock = makePaddedWhoop5End(trim: trimA, secondWord: secondWord, says: 60, unix: UInt32(hAuto.baseUnix + 601), seq: 2)
            let endB = makePaddedWhoop5End(trim: trimB, secondWord: secondWord, says: 62, unix: UInt32(hAuto.baseUnix + 720), seq: 3)

            await hAuto.startSync()
            hAuto.gatt.recordSentGetDataRangeForTest(seq: 41)
            hAuto.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 1, respSeq: 41, result: 1, read: 1000, write: 1090, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            hAuto.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in recsA { hAuto.feedFrame(f, origin: dataOrigin) }
            hAuto.feedFrame(endA, origin: dataOrigin)
            await hAuto.offload.flushBackfillQueueForTest()
            #expect(hAuto.sentAckPayloads == [ackPayloadA])

            let rangeReqsBeforeStop = hAuto.sentCommands.filter { $0 == .getDataRange }.count
            let sendHistBeforeStop = hAuto.sentCommands.filter { $0 == .sendHistoricalData }.count
            hAuto.feedFrame(endAClock, origin: dataOrigin)

            // Wait for endAClock to trigger held-block-stop + opcode-20 abort fence (before auto-continue settles).
            let abortFenceDeadline = ContinuousClock.now + .seconds(2)
            while !hAuto.offload.abortFenceActive, ContinuousClock.now < abortFenceDeadline {
                try? await Task.sleep(for: .milliseconds(2))
            }
            #expect(hAuto.offload.abortFenceActive, "held-block-stop must enter opcode-20 abort fence")
            #expect(hAuto.sentCommands.contains(.abortHistoricalTransmits))
            #expect(hAuto.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBeforeStop,
                    "auto-continue must NOT transmit SEND_HISTORICAL_DATA before opcode-20 settles")

            // Settle opcode-20 so auto-continue proceeds to request fresh GET_DATA_RANGE, then deliver rev-1 reply!
            hAuto.gatt.recordSentAbortHistoricalTransmitsForTest(seq: 81)
            hAuto.offload.handleWhoop5Frame(makeWhoop5AbortReply(seq: 2, respSeq: 81, result: 1), isOffload: false, origin: cmdOrigin)

            let rangeWaitDeadline = ContinuousClock.now + .seconds(2)
            while hAuto.sentCommands.filter({ $0 == .getDataRange }).count == rangeReqsBeforeStop,
                  ContinuousClock.now < rangeWaitDeadline {
                try? await Task.sleep(for: .milliseconds(2))
            }
            #expect(hAuto.sentCommands.filter { $0 == .getDataRange }.count == rangeReqsBeforeStop + 1,
                    "auto-continue must request a fresh GET_DATA_RANGE for covered-candidate recovery")
            #expect(hAuto.sentCommands.filter { $0 == .sendHistoricalData }.count == sendHistBeforeStop,
                    "auto-continue must NOT transmit SEND_HISTORICAL_DATA before fresh rev-1 GET_DATA_RANGE arrives")
            #expect(hAuto.sentAckPayloads == [ackPayloadA], "zero extra ACK for clock-changed empty END")

            // Deliver fresh correlated 65-byte rev-1 GET_DATA_RANGE -> unlocks SEND_HISTORICAL_DATA on Attempt 2!
            hAuto.gatt.recordSentGetDataRangeForTest(seq: 42)
            hAuto.offload.handleWhoop5Frame(
                makeWhoop5DataRangeReply(seq: 3, respSeq: 42, result: 1, read: trimA, write: trimA + 89, cap: 131_072),
                isOffload: false, origin: cmdOrigin
            )
            let autoBackfillDeadline = ContinuousClock.now + .seconds(2)
            while !hAuto.offload.backfilling, ContinuousClock.now < autoBackfillDeadline {
                try? await Task.sleep(for: .milliseconds(2))
            }
            await hAuto.offload.flushBackfillQueueForTest()
            #expect(hAuto.offload.backfilling, "auto-continue must begin Attempt 2 after abort + fresh range settle")

            hAuto.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
            for f in framesB { hAuto.feedFrame(f, origin: dataOrigin) }
            hAuto.feedFrame(endB, origin: dataOrigin)
            await hAuto.offload.flushBackfillQueueForTest()
            await hAuto.feedComplete()

            let autoTrim = try await hAuto.store.cursor(WhoopStore.strapTrimCursor)
            let autoHold = try await hAuto.store.cursor("strap_asked_block:my-whoop")
            #expect(hAuto.sentAckPayloads == [ackPayloadA, ackPayloadB])
            #expect(autoTrim == Int(trimB))
            #expect(autoHold == 0)
            #expect(hAuto.state.syncNote == nil, ".notWhole must clear after auto-continued completion")
            hAuto.teardown()
        }
    }

    /// 14. Build 12 V6 iOS contract — opt-in, user-confirmed "Clear stuck sync hold":
    ///  - Legacy Build 11 `60/0` hold without candidate proof sets `hasPersistedSyncHold == true` and
    ///    surfaces `.notWhole` while blocking subsequent intact `B` at `+4`.
    ///  - `clearStuckSyncHold()` refuses fail-closed (`false`) while `backfilling == true` or in Sample mode.
    ///  - Outside an active sync, explicit `clearStuckSyncHold()` clears ONLY the hold, clears `.notWhole`,
    ///    sets `hasPersistedSyncHold = false`, preserves all stored HR rows and `strap_trim`, and lets the
    ///    next sync drain and ACK `B` cleanly.
    @Test func manualClearStuckSyncHoldUnsticksLegacyBuild11HoldAndPreservesRows() async throws {
        let nowInstant = Date(timeIntervalSince1970: 1_780_010_000)
        let dataOrigin = BleGattTransport.frameOrigin(for: BleGattTransport.whoop5DataNotifyChar)
        let secondWord: [UInt8] = [0x10, 0x00, 0x00, 0x00]
        let trimA: UInt32 = 7014
        let trimB: UInt32 = 7018
        let ackPayloadA = [0x01] + SyntheticOffloadHarness.le32(Int(trimA)) + secondWord
        let ackPayloadB = [0x01] + SyntheticOffloadHarness.le32(Int(trimB)) + secondWord

        func makePaddedWhoop5End(trim: UInt32, says: Int, unix: UInt32, seq: UInt8) -> [UInt8] {
            let inner: [UInt8] = [49, seq, 2]
                + SyntheticOffloadHarness.le32(Int(truncatingIfNeeded: unix))
                + [0x0A, 0x37]
                + SyntheticOffloadHarness.le32(says)
                + SyntheticOffloadHarness.le32(Int(truncatingIfNeeded: trim))
                + secondWord
                + [0, 0, 0]
            return SyntheticOffloadHarness.framed(inner)
        }

        let h = try await SyntheticOffloadHarness(nowInstant: nowInstant, model: .whoop5mg)
        defer { h.teardown() }
        h.gatt.prepareForConnect(model: .whoop5mg)
        h.setHistoryAck(true)
        h.offload.abortSettleTimeoutForTest = .milliseconds(40)

        let recsA = try (0..<5).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }
        let recsB = try (20..<25).map { try SyntheticOffloadHarness.recordFrame(unix: h.baseUnix + $0, family: .whoop5) }
        let endA = makePaddedWhoop5End(trim: trimA, says: 5, unix: UInt32(h.baseUnix + 600), seq: 1)
        let endALegacyEmpty = makePaddedWhoop5End(trim: trimA, says: 5, unix: UInt32(h.baseUnix + 601), seq: 2)
        let endB = makePaddedWhoop5End(trim: trimB, says: 5, unix: UInt32(h.baseUnix + 720), seq: 3)

        #expect(!h.offload.hasPersistedSyncHold)

        // Attempt 1 (no GET_DATA_RANGE -> zero covered candidate): Block A ACKs, then clock-changed empty END A
        // persists a legacy Build 11-equivalent hold without candidate proof and surfaces `.notWhole`.
        await h.startSync()
        h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
        for f in recsA { h.feedFrame(f, origin: dataOrigin) }
        h.feedFrame(endA, origin: dataOrigin)
        await h.offload.flushBackfillQueueForTest()
        #expect(h.sentAckPayloads == [ackPayloadA])

        h.feedFrame(endALegacyEmpty, origin: dataOrigin)
        await h.offload.flushBackfillQueueForTest()
        await h.feedComplete()
        await h.offload.refreshPersistedSyncHoldNow()

        let candAfterHold = try await h.store.historyStateString(forKey: "strap_asked_covered_candidate.v1:my-whoop")
        #expect(candAfterHold == nil, "legacy Build 11 hold has zero candidate proof")
        #expect(h.offload.hasPersistedSyncHold)
        #expect(h.state.hasPersistedSyncHold)
        #expect(h.state.syncNote == .notWhole)

        // Attempt 2: While backfilling, clearStuckSyncHold() MUST refuse fail-closed (`false`), and intact B is blocked!
        await h.startSync()
        #expect(h.offload.backfilling)
        let refusedWhileBackfilling = await h.offload.clearStuckSyncHold()
        #expect(!refusedWhileBackfilling, "clearStuckSyncHold must fail closed while backfilling")
        #expect(h.offload.hasPersistedSyncHold)

        h.state.bonded = false
        h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
        for f in recsB { h.feedFrame(f, origin: dataOrigin) }
        h.feedFrame(endB, origin: dataOrigin)
        await h.offload.flushBackfillQueueForTest()
        h.state.bonded = true
        #expect(h.sentAckPayloads == [ackPayloadA], "legacy hold must continue blocking B until user confirms clear")

        // Sample mode refuses clearStuckSyncHold() fail-closed.
        GooseBleSafetyGates.setSampleMode(true)
        let refusedInSample = await h.offload.clearStuckSyncHold()
        GooseBleSafetyGates.setSampleMode(false)
        #expect(!refusedInSample)

        // Explicit user-confirmed clear outside active sync clears ONLY the hold & `.notWhole`, preserving HR rows & strap_trim.
        let cleared = await h.offload.clearStuckSyncHold()
        #expect(cleared)
        #expect(!h.offload.hasPersistedSyncHold)
        #expect(!h.state.hasPersistedSyncHold)
        #expect(h.state.syncNote == nil)
        let secondClear = await h.offload.clearStuckSyncHold()
        #expect(!secondClear)

        let trimPreserved = try await h.store.cursor(WhoopStore.strapTrimCursor)
        let hrPreserved = try await h.store.hrSamples(deviceId: "my-whoop", from: 0, to: Int.max, limit: 100)
        #expect(trimPreserved == Int(trimA), "manual hold clear must preserve strap_trim")
        #expect(hrPreserved.count == 10, "manual hold clear must preserve all stored HR rows")

        // Attempt 3: Next sync drains intact B cleanly and emits exact [1]+B!
        await h.startSync()
        h.feedFrame(SyntheticOffloadHarness.startFrame(family: .whoop5), origin: dataOrigin)
        for f in recsB { h.feedFrame(f, origin: dataOrigin) }
        h.feedFrame(endB, origin: dataOrigin)
        await h.offload.flushBackfillQueueForTest()
        await h.feedComplete()

        let finalTrim = try await h.store.cursor(WhoopStore.strapTrimCursor)
        #expect(h.sentAckPayloads == [ackPayloadA, ackPayloadB])
        #expect(finalTrim == Int(trimB))
        #expect(!h.offload.hasPersistedSyncHold)
        #expect(h.state.syncNote == nil)
        h.teardown()
    }
}
