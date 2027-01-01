import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandCore
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

/// Loop 2 strict honesty, write-safety, living-Pond, and zero-fabrication unit test suite.
@Suite(.serialized)
struct Loop2HonestyTests {
    @Test func widgetActionRunnerPassesExplicitNotRecordedDecisions() async throws {
        // The widget can log an oral dose. An injection must be confirmed in the app.
        // Absent site and lot remain notRecorded and never debit an unchosen active vial.
        func makeArm(compoundId: String, quantity: DoseQuantity, route: Route = .oral, withActiveVial: Bool) async throws -> (
            root: URL, suite: String, path: String, runner: GooseWidgetActionRunner
        ) {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            let suite = "goose.tests.loop2.\(UUID().uuidString)"
            let defaults = try #require(UserDefaults(suiteName: suite))
            defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            try GooseDosePrefs(defaults: defaults, directory: root).setNativeAvailable(true)
            let prefs = GooseDosePrefs(defaults: defaults, directory: root)
            prefs.hideCompoundNames = false
            let now = GooseWidgetContractTests.nowSec
            let zone = GooseWidgetContractTests.zone
            let path = root.appendingPathComponent(WidgetSnapshot.biohackFileName).path
            let seed = try SqliteBiohackStore(path: path, zone: .timeZone(zone), clock: { now })
            try await seed.upsertSchedule(try DoseSchedule(
                id: "first-take-\(compoundId)", compoundId: compoundId, startEpochSec: now - 2 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: quantity, intervalHours: 24, durationDays: 365)],
                route: route))
            if withActiveVial {
                let lot = try InventoryLot(
                    id: "lot-widget-active", compoundId: compoundId, presetId: nil, label: "Active Vial",
                    mode: .vialReconstitution, initialAmount: 10.0, remainingAmount: 10.0, unitLabel: "mg",
                    vialMg: 10.0, diluentMl: 2.0, reconstitutedAtEpochSec: now - 86_400,
                    expiresAtEpochSec: now + 28 * 86_400, isActiveDraw: true
                )
                try await seed.saveInventoryLot(lot)
            } else {
                try await seed.upsertInventory(try PkInventoryItem(compoundId: compoundId,
                                                                   unitLabel: quantity.unit.symbol, remainingAmount: 1_000))
            }
            try await seed.close()
            let runner = GooseWidgetActionRunner(storeDirectory: root, prefs: prefs, timeZone: zone,
                                                 nowMs: { now * 1_000 }, notify: {})
            return (root, suite, path, runner)
        }

        let now = GooseWidgetContractTests.nowSec
        let zone = GooseWidgetContractTests.zone
        let day = DoseDueSlots.logicalDay(nowSec: now, zone: .timeZone(zone)).description

        // Branch 1: Explicit defer/snooze records the decision and creates zero taken doses.
        let snoozeArm = try await makeArm(compoundId: PkCompoundCatalog.caffeine.id, quantity: DoseQuantity(200, .mg), withActiveVial: false)
        defer {
            UserDefaults.standard.removePersistentDomain(forName: snoozeArm.suite)
            try? FileManager.default.removeItem(at: snoozeArm.root)
        }
        let snoozeShown = try #require(await snoozeArm.runner.snapshot()?.snoozable)
        let slot = try #require(snoozeShown.slot)
        #expect(await !snoozeArm.runner.snooze(slot: snoozeShown.scheduleId))
        let snoozed = await snoozeArm.runner.snooze(slot: slot)
        #expect(snoozed)
        // Snooze pauses the reminder for this dose. Take stays available.
        let deferred = try #require(await snoozeArm.runner.snapshot())
        #expect(deferred.snoozable == nil)
        #expect(deferred.takeable?.scheduleId == snoozeShown.scheduleId)
        #expect(deferred.takeable?.snoozedUntilSec == now + DoseSnoozes.lastsSec)
        let snoozeReopened = try SqliteBiohackStore(path: snoozeArm.path, zone: .timeZone(zone), clock: { now })
        #expect(try await snoozeReopened.listAllDoses().isEmpty)
        try await snoozeReopened.close()

        // Branch 2: Oral Take commits exactly one row with site/lot/preset explicitly nil (notRecorded).
        let oralArm = try await makeArm(compoundId: PkCompoundCatalog.caffeine.id, quantity: DoseQuantity(200, .mg), withActiveVial: false)
        defer {
            UserDefaults.standard.removePersistentDomain(forName: oralArm.suite)
            try? FileManager.default.removeItem(at: oralArm.root)
        }
        let oralShown = try #require(await oralArm.runner.snapshot()?.takeable)
        let oralResult = await oralArm.runner.take(scheduleId: oralShown.scheduleId, dayIso: day, card: oralShown.card)
        guard case .committed(let oralReceipt)? = oralResult else { Issue.record("Missing oral widget dose"); return }
        let oralReopened = try SqliteBiohackStore(path: oralArm.path, zone: .timeZone(zone), clock: { now })
        let oralDoses = try await oralReopened.listAllDoses()
        try await oralReopened.close()
        #expect(oralDoses.count == 1)
        let oralDose = try #require(oralDoses.first)
        #expect(oralDose.id == oralReceipt.doseId)
        #expect(oralDose.injectionSite == nil)
        #expect(oralDose.injectionSiteSource == nil)
        #expect(oralDose.lotId == nil)
        #expect(oralDose.presetId == nil)

        // Branch 3: The widget shows the injection but cannot select a vial or record it.
        let injArm = try await makeArm(compoundId: PkCompoundCatalog.semaglutideSC.id, quantity: DoseQuantity(250, .mcg),
                                       route: .subcutaneous, withActiveVial: true)
        defer {
            UserDefaults.standard.removePersistentDomain(forName: injArm.suite)
            try? FileManager.default.removeItem(at: injArm.root)
        }
        let injSnapshot = try #require(await injArm.runner.snapshot())
        let injShown = try #require(injSnapshot.due.first)
        #expect(injSnapshot.takeable == nil)
        #expect(injShown.compoundId == PkCompoundCatalog.semaglutideSC.id)
        #expect(await injArm.runner.take(scheduleId: injShown.scheduleId, dayIso: day, card: injShown.card) == .notTakeable)
        let injReopened = try SqliteBiohackStore(path: injArm.path, zone: .timeZone(zone), clock: { now })
        #expect(try await injReopened.listAllDoses().isEmpty)

        // The app can confirm the same dose without recording a site or drawing from the available vial.
        let state = try await DoseDueSlots.resolve(store: injReopened, nowSec: now, zone: .timeZone(zone))
        let due = try #require(state.due.first)
        #expect(due.route == .subcutaneous)
        #expect(due.drawLot?.lotId == "lot-widget-active")
        let result = try await IntakeCommit.takeDue(
            slotKeys: [due.slotKey], shown: [due.slotKey: ShownDose(due)],
            siteDecisions: [due.scheduleId: .notRecorded], lotDecisions: [due.scheduleId: .notRecorded],
            store: injReopened, nowMs: now * 1_000, zone: .timeZone(zone)
        )
        guard case .committed(let group) = result else { Issue.record("Missing confirmed injection"); return }
        let injReceipt = try #require(group.itemReceipts.first)
        let injDoses = try await injReopened.listAllDoses()
        let activeLotAfter = try await injReopened.getInventoryLot("lot-widget-active")
        try await injReopened.close()
        #expect(injDoses.count == 1)
        let injDose = try #require(injDoses.first)
        #expect(injDose.id == injReceipt.doseId)
        #expect(injDose.externalRefId == due.slotKey)
        #expect(injDose.recordedRoute == .subcutaneous)
        #expect(injDose.injectionSite == nil)
        #expect(injDose.injectionSiteSource == nil)
        #expect(injDose.lotId == nil)
        #expect(injDose.presetId == nil)
        #expect(activeLotAfter?.remainingAmount == 10.0)
    }

    @Test func setupRequiresTheDisplayedVersionAndACommittedChoice() {
        func read(_ checked: Bool, _ accepted: Bool, recovery: RecoverySnapshot? = nil) -> SetupRead {
            GooseCore.setup(SetupQuery(generation: 7, termsVersion: "2", consentAccepted: accepted,
                                       completed: false, checked: checked, recovery: recovery))
        }
        let initial = read(false, false)
        #expect(initial.requiresSetup)
        #expect(initial.decision(.sample, generation: 7, termsVersion: "2") == .proceed)
        #expect(initial.decision(.skip, generation: 7, termsVersion: "2") == .needsConsent)
        #expect(initial.decision(.acceptTerms, generation: 7, termsVersion: "1") == .refused)
        #expect(initial.decision(.acceptTerms, generation: 7, termsVersion: "2") == .recordConsent)
        #expect(read(true, false).decision(.liveSource, generation: 7, termsVersion: "2") == .recordConsent)
        #expect(read(true, false).decision(.complete, generation: 7, termsVersion: "2") == .refused)
        #expect(read(true, true).decision(.complete, generation: 7, termsVersion: "2") == .proceed)
        #expect(read(true, true).decision(.liveSource, generation: 8, termsVersion: "2") == .refused)
        for kind in [RecoveryKind.journalHold, .restoreHold, .update, .locked, .restart, .crash, .safeMode] {
            let blocked = read(true, true, recovery: .init(generation: 7, kind: kind))
            #expect(blocked.decision(.skip, generation: 7, termsVersion: "2") == .refused)
        }
    }

    @Test func retryAndRestartDoNotFollowASwapOrReplaceANativeHold() {
        for kind in [RecoveryKind.locked, .restart, .crash, .safeMode] {
            let snapshot = RecoverySnapshot(generation: 9, kind: kind)
            let shown = GooseCore.recoveryState(snapshot)
            let current = RecoverySnapshot(generation: 9, kind: kind)
            let busy = RecoverySnapshot(generation: 9, kind: kind, busy: true)
            let refused: [RecoverySnapshot?] = [
                nil, RecoverySnapshot(generation: 10, kind: kind), busy,
                RecoverySnapshot(generation: 9, kind: kind == .locked ? .restart : .locked),
                RecoverySnapshot(generation: 9, kind: .journalHold),
                RecoverySnapshot(generation: 9, kind: .restoreHold)
            ]
            let admitsCurrent = shown.admits(current)
            let busyOfferAdmits = GooseCore.recoveryState(busy).admits(current)
            #expect(admitsCurrent, "Current \(kind) offer")
            #expect(busyOfferAdmits == false, "Busy \(kind) offer")
            for state in refused {
                let admitted = shown.admits(state)
                #expect(admitted == false, "\(kind) offer against \(String(describing: state))")
            }
        }
    }

    @Test func reportsDistinguishMissingUnreadableAndRedacted() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        guard case .failed = SafeModeDiagnosticsStore.reports(in: dir) else { Issue.record("Expected failure"); return }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        guard case .missing = SafeModeDiagnosticsStore.reports(in: dir) else { Issue.record("Expected no reports"); return }
        try Data("token=synthetic".utf8).write(to: dir.appendingPathComponent("test.crash"))
        guard case .entries(let entries) = SafeModeDiagnosticsStore.reports(in: dir)
        else { Issue.record("Missing report"); return }
        #expect(entries == ["<redacted-token>"])
    }

    @MainActor
    @Test func doseDetailUsesPresentKeysOnlyWhenChangedAndDurableDeleteUndo() async throws {
        final class ClockBox: @unchecked Sendable {
            var sec: Int64
            init(_ sec: Int64) { self.sec = sec }
        }

        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-dose-detail-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("biohack.sqlite").path
        let clock = ClockBox(Int64(SamplePerson.now.timeIntervalSince1970))
        let bundle = try await SamplePerson.bundle()

        func openCoordinator() throws -> (SqliteBiohackStore, GooseStoreCoordinator) {
            let store = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { clock.sec })
            let whoopHandle = GooseWhoopStoreHandle { try await WhoopStore.inMemory() }
            let ledger = GooseOffloadLedger { dir.appendingPathComponent("ledger.json") }
            let coordinator = GooseStoreCoordinator(
                whoopHandle: whoopHandle,
                openBiohack: { store },
                offloadLedger: ledger,
                admission: GooseWriterAdmission(),
                revisions: GooseStoreRevisions(),
                clock: { Date(timeIntervalSince1970: TimeInterval(clock.sec)) }
            )
            return (store, coordinator)
        }

        // Seed a vial lot, a target dose drawn from that vial with note + custom half-life + site, and an unrelated dose.
        do {
            let (seedStore, seedCoord) = try openCoordinator()
            let lot = try InventoryLot(
                id: "lot-edit-undo", compoundId: "bpc_157", presetId: nil, label: "BPC Vial 1",
                mode: .vialReconstitution, initialAmount: 10.0, remainingAmount: 10.0, unitLabel: "mg",
                vialMg: 10.0, diluentMl: 2.0, reconstitutedAtEpochSec: clock.sec - 86_400,
                expiresAtEpochSec: clock.sec + 28 * 86_400, isActiveDraw: true
            )
            try await seedStore.saveInventoryLot(lot)
            let site = InjectionSite.abdomenUL
            let draft = PendingDoseDraft(
                requestId: "req-target-dose", compoundId: "bpc_157", compoundName: "BPC-157",
                amount: .known(value: 0.5, unit: .mg), route: .subcutaneous, formulation: .immediateRelease,
                fedState: .auto, site: .confirmed(site, source: .userPicked),
                lot: .confirmed(lotId: "lot-edit-undo", presetId: nil, source: .userPicked),
                when: .at(epochSec: clock.sec - 600), note: "Keep across time edit",
                overrideHalfLifeHours: 4.25, zoneId: "UTC"
            )
            let commit = try PendingDoseCommit.make(draft, lots: [lot], nowMs: clock.sec * 1_000, zone: .utc).get()
            let committed = try await seedCoord.commitPendingDose(commit)
            let neighbor = try DoseEvent(
                "d-neighbor-keep", "caffeine", "Caffeine", 100, clock.sec - 1_200, 5.5,
                doseAmount: 100, doseUnit: .mg, route: .oral, formulation: .immediateRelease,
                note: "Neighbor untouched"
            )
            try await seedStore.logDose(neighbor)
            #expect(try await seedStore.getInventoryLot("lot-edit-undo")?.remainingAmount == 9.5)

            // 1. Unrelated time edit via DoseEdit preserves note, overrideHalfLifeHours, quantity, site, and vial balance.
            let storedBefore = try #require(try await seedStore.getDoseById(committed.doseId))
            #expect(storedBefore.injectionSite == site)
            let recordBefore = GooseLiveInputs.dose(storedBefore)
            var timeOnlyEdit = DoseEdit(recordBefore, note: storedBefore.note, bundle: bundle)
            let updatedTakenAt = recordBefore.takenAtEpochSec + 180
            timeOnlyEdit.takenAt = updatedTakenAt
            var mutated = storedBefore
            let keys1 = timeOnlyEdit.write(over: &mutated)
            _ = try await seedStore.updateDose(mutated, presentKeys: keys1, takenFromVial: [])
            try await seedStore.close()

            let (reopened1, _) = try openCoordinator()
            let afterTimeEdit = try #require(try await reopened1.getDoseById(committed.doseId))
            #expect(afterTimeEdit.takenAtEpochSec == updatedTakenAt)
            #expect(afterTimeEdit.note == "Keep across time edit")
            #expect(afterTimeEdit.overrideHalfLifeHours == 4.25)
            #expect(afterTimeEdit.doseAmount == 0.5 && afterTimeEdit.doseUnit == .mg)
            #expect(afterTimeEdit.injectionSite == site)
            #expect(afterTimeEdit.lotId == "lot-edit-undo")
            #expect(try await reopened1.getInventoryLot("lot-edit-undo")?.remainingAmount == 9.5)

            // 2. Explicit clear of note and overrideHalfLifeHours persists cleared fields without altering quantity, time, or lot.
            var clearFieldsEdit = DoseEdit(GooseLiveInputs.dose(afterTimeEdit), note: afterTimeEdit.note, bundle: bundle)
            clearFieldsEdit.note = ""
            clearFieldsEdit.halfLife = ""
            var clearedEvent = afterTimeEdit
            let keys2 = clearFieldsEdit.write(over: &clearedEvent)
            _ = try await reopened1.updateDose(clearedEvent, presentKeys: keys2, takenFromVial: [])
            try await reopened1.close()

            let (reopened2, coord2) = try openCoordinator()
            let afterClear = try #require(try await reopened2.getDoseById(committed.doseId))
            #expect(afterClear.note.isEmpty)
            #expect(afterClear.overrideHalfLifeHours == nil)
            #expect(afterClear.takenAtEpochSec == updatedTakenAt)
            #expect(afterClear.doseAmount == 0.5)
            #expect(afterClear.injectionSite == site)

            // 3. Durable delete credits vial back to 10.0; cold reopen + Undo restores the exact dose and 9.5 vial balance.
            let op1 = "del-undo:\(committed.doseId):\(clock.sec * 1_000)"
            #expect(try await coord2.deleteDoseForUndo(id: committed.doseId, operationId: op1))
            #expect(try await reopened2.getDoseById(committed.doseId) == nil)
            #expect(try await reopened2.getInventoryLot("lot-edit-undo")?.remainingAmount == 10.0)
            try await reopened2.close()

            clock.sec += 60
            let (coldStore, coldCoord) = try openCoordinator()
            try await coldCoord.undo(operationId: op1)
            try await coldStore.close()

            let (afterUndoStore, afterUndoCoord) = try openCoordinator()
            let restored = try #require(try await afterUndoStore.getDoseById(committed.doseId))
            #expect(restored.id == committed.doseId)
            #expect(restored.takenAtEpochSec == updatedTakenAt)
            #expect(restored.doseAmount == 0.5 && restored.doseUnit == .mg)
            #expect(restored.injectionSite == site)
            #expect(restored.lotId == "lot-edit-undo")
            #expect(try await afterUndoStore.getInventoryLot("lot-edit-undo")?.remainingAmount == 9.5)

            // 4. Negative control: delete again, advance just past the 15-minute Undo window, and verify Undo refuses.
            let op2 = "del-undo:\(committed.doseId):\(clock.sec * 1_000):expired"
            #expect(try await afterUndoCoord.deleteDoseForUndo(id: committed.doseId, operationId: op2))
            try await afterUndoStore.close()

            clock.sec += 15 * 60 + 5
            let (expiredStore, expiredCoord) = try openCoordinator()
            await #expect(throws: GooseStoreError.undoIsOver) {
                try await expiredCoord.undo(operationId: op2)
            }
            #expect(try await expiredStore.getDoseById(committed.doseId) == nil)
            #expect(try await expiredStore.getDoseById("d-neighbor-keep")?.note == "Neighbor untouched")
            try await expiredStore.close()
        }
    }

    @Test func aVialSaysItsLastDayAndNoHour() throws {
        func lot(_ doses: Int?, _ lastDay: String?) -> InventoryLotStatus {
            InventoryLotStatus(id: "v", compoundId: "bpc157_sc", label: "Vial A", mode: .vialReconstitution, remainingAmount: 4, initialAmount: 10,
                               unitLabel: "mg", remainingDoses: doses, expiresAtEpochSec: 1_766_000_000, lastDayIso: lastDay)
        }
        let today = try #require(PkLocalDate(iso: "2026-12-24"))
        #expect(GooseVialBench.dosesAndLastDay(lot(4, "2026-12-24"), today: today) == "4 doses left, use by Thu 24 Dec")
        #expect(GooseVialBench.dosesAndLastDay(lot(4, "2026-12-14"), today: today) == "Expired, use by Mon 14 Dec")
        #expect(GooseVialBench.dosesAndLastDay(lot(nil, "2026-12-26"), today: today) == "Use by Sat 26 Dec")
        #expect(GooseVialBench.dosesAndLastDay(lot(nil, nil), today: today) == nil)
    }

    @MainActor
    @Test func vialBenchEditorStartsEmptyAndCallsReconstituteVial() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-vial-bench-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let suite = "goose.tests.vialbench.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }

        let fixedNow = SamplePerson.now
        let nowSec = Int64(fixedNow.timeIntervalSince1970)
        let dbPath = dir.appendingPathComponent("biohack.sqlite").path
        let compoundId = "bpc_157"
        let journal = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { nowSec })
        // The median differs from both the latest dose and the mean.
        for (index, mcg) in [100.0, 250.0, 500.0].enumerated() {
            let amount = DoseQuantity(mcg, .mcg)
            try await journal.logDose(try DoseEvent(
                "bench-\(index)", compoundId, "BPC-157", amount.toCanonical(), nowSec - Int64(index + 1) * 3_600,
                4, doseAmount: mcg, doseUnit: .mcg, route: .subcutaneous, utcOffsetSeconds: 0
            ))
        }
        let whoop = try await WhoopStore.inMemory()
        let ledger = GooseOffloadLedger { dir.appendingPathComponent("ledger.json") }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { whoop },
            openBiohack: { journal },
            offloadLedger: ledger,
            admission: GooseWriterAdmission(),
            revisions: GooseStoreRevisions(),
            clock: { fixedNow }
        )
        let model = GooseAppModel(
            arguments: [], defaults: defaults, store: coordinator,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { fixedNow }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert)
        )
        model.refresh()
        await model.settle()

        // 1. Mount VialBenchEditor with no preset: fields start empty (isTyped == false) and empty draft is not ready to save.
        var typedFlag = false
        let binding = Binding<Bool>(get: { typedFlag }, set: { typedFlag = $0 })
        let host = UIHostingController(
            rootView: VialBenchEditor(compoundId: nil, context: nil, isTyped: binding, saved: {})
                .environment(model)
                .environment(\.gooseTheme, model.theme)
        )
        host.loadViewIfNeeded()
        host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        host.view.layoutIfNeeded()
        #expect(typedFlag == false)

        let emptyDraft = VialDraft(compoundId: compoundId, unit: .mg, doseUnit: .mcg, useWithinDays: 28)
        let emptyAnswer = try await coordinator.vialDraft(emptyDraft)
        #expect(Set(emptyAnswer.missing) == Set<VialDraftAnswer.Missing>([.amount, .water, .dose]))
        #expect(emptyAnswer.strengthPerMl == nil && emptyAnswer.draw == nil)

        // A dry draft has no draw or dates. Reconstitution requires positive water, even on a changed input.
        let revision = try await journal.journalRevision()
        let zeroDiluentDraft = VialDraft(compoundId: compoundId, amount: 10, unit: .mg, diluentMl: 0,
                                         dose: 250, doseUnit: .mcg, mixedDayIso: "2026-12-22", useWithinDays: 28)
        let zeroAnswer = try await coordinator.vialDraft(zeroDiluentDraft)
        #expect(zeroAnswer.missing == [.water])
        #expect(zeroAnswer.strengthPerMl == nil && zeroAnswer.draw == nil)
        #expect(zeroAnswer.mixedDayIso == nil && zeroAnswer.lastDayIso == nil)
        func input(water: Double) throws -> ReconstituteVialInput {
            try ReconstituteVialInput(
                compoundId: compoundId, label: "BPC-157 10 mg", amount: DoseQuantity(10, .mg), diluentMl: water,
                targetDoseAmount: 250, targetDoseUnit: .mcg, shelfLifeDays: 28,
                route: .subcutaneous, reconstitutedAtEpochSec: nowSec
            )
        }
        #expect(throws: PkInvalidArgument.self) { try input(water: 0) }
        let validInput = try input(water: 2)
        var invalid = validInput
        invalid.diluentMl = 0
        await #expect(throws: PkInvalidArgument.self) { try await coordinator.reconstituteVial(invalid) }
        #expect(try await journal.journalRevision() == revision)
        #expect(try await journal.listInventoryLots().isEmpty)
        #expect(try await journal.listPresets().isEmpty)

        // Use the same journal and compound as the form. Five times the median 250 µg is 1.25 mg.
        let bundle = try await coordinator.liveBundle()
        let history = JournalPage.allDoses(bundle)
        #expect(history.map(\.id).sorted() == ["bench-0", "bench-1", "bench-2"])
        var mixedDraft = zeroDiluentDraft
        mixedDraft.diluentMl = validInput.diluentMl
        let mixed = try await coordinator.vialDraft(mixedDraft)
        let strength = try #require(mixed.draw?.strength)
        #expect(mixed.doseFrom == .own && strength.perMl == 5)
        func weigh(_ mg: Double, in records: [GooseDoseRecord]) -> GooseLargeAmount? {
            GooseLargeAmount.weigh(DoseQuantity(mg, .mg), of: validInput.compoundId, name: "BPC-157",
                                   history: records, compounds: bundle.compounds, strength: strength)
        }
        #expect(weigh(5, in: []) == nil)
        #expect(weigh(5, in: Array(history.prefix(2))) == nil)
        #expect(weigh(1.249, in: history) == nil)
        let threshold = try #require(weigh(1.25, in: history))
        #expect(threshold.large.usual == DoseQuantity(250, .mcg))
        #expect(threshold.large.multiple == 5)
        #expect(threshold.usualText == "Usual 250 µg, draw 5 U")
        #expect(threshold.typedText == "Typed 1.25 mg, draw 25 U")
        #expect(weigh(5, in: history)?.large.multiple == 20)
        #expect(try await journal.journalRevision() == revision)

        // The explicit reconstitution saves the requested 250 µg, never an amount used for the warning.
        let write = try #require(model.reconstituteVial(validInput))
        #expect(await write.value == .saved)
        await model.settle()
        try await coordinator.closeForGood()

        let reopened = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { nowSec })
        let lots = try await reopened.listInventoryLots()
        let presets = try await reopened.listPresets()
        try await reopened.close()
        #expect(lots.count == 1 && presets.count == 1)
        let savedLot = try #require(lots.first)
        let preset = try #require(presets.first)
        #expect(savedLot.compoundId == compoundId && savedLot.label == validInput.label)
        #expect(savedLot.presetId == preset.id && preset.activeVialId == savedLot.id)
        #expect(preset.compoundId == compoundId && preset.defaultCountOrDose == 250 && preset.unit == .mcg)
        #expect(savedLot.initialAmount == 10 && savedLot.reconstitutedAtEpochSec == nowSec)
        #expect(savedLot.vialMg == 10.0)
        #expect(savedLot.diluentMl == 2.0)
        #expect(savedLot.remainingAmount == 10.0)
        #expect(savedLot.unitLabel == "mg")
        #expect(savedLot.strength?.perMl == 5.0)
        #expect(savedLot.expiresAtEpochSec == nowSec + 28 * 86_400)
        #expect(savedLot.isActiveDraw)
        let draw = try #require(PendingSyringeDraw(DoseQuantity(preset.defaultCountOrDose, preset.unit), from: savedLot))
        #expect(draw.milliliters == 0.05 && draw.units == 5)
        #expect(PendingSyringeDraw(DoseQuantity(250, .iu), from: savedLot) == nil)
    }

    @MainActor
    @Test func pocketPondRestoresLivingScene() async throws {
        let suite = "goose.tests.pond.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }

        // 1. Populated Today seed with a pond: opening enters the living world, and closing + reopening at a frozen clock restores it.
        let fixedNow = SamplePerson.now
        let stores = try await SamplePerson.stores(now: fixedNow)
        let populatedModel = GooseAppModel(
            arguments: [], defaults: defaults, store: stores.coordinator,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { fixedNow }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert)
        )
        populatedModel.refresh()
        await populatedModel.settle()
        #expect(populatedModel.bundle != nil)

        populatedModel.twin.enterPond()
        // A freshly seeded world would look the same on every open. Advance it once before holding it still.
        let initial = try #require(populatedModel.twin.pond.world)
        populatedModel.twin.pondTick()
        let firstWorld = try #require(populatedModel.twin.pond.world)
        #expect(firstWorld.tick == initial.tick + 1)
        // SwiftUI exposes the Reduce Motion override separately from its read-only environment value.
        let pond = PocketPondSheet()
            .environment(populatedModel)
            .environment(\.gooseTheme, populatedModel.theme)
            .environment(\.scenePhase, .active)
            .environment(\._accessibilityReduceMotion, true)
        let openHost = UIHostingController(rootView: pond)
        openHost.loadViewIfNeeded()
        openHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        openHost.view.layoutIfNeeded()
        let firstImage = UIGraphicsImageRenderer(bounds: openHost.view.bounds).image { _ in
            _ = openHost.view.drawHierarchy(in: openHost.view.bounds, afterScreenUpdates: true)
        }
        #expect(firstImage.size == CGSize(width: 390, height: 844))
        #expect(populatedModel.twin.pond.world == firstWorld)

        // Close and reopen without advancing the clock: living scene state returns and Today selection is preserved.
        let dayBeforeClose = populatedModel.selectedDay
        openHost.view.removeFromSuperview()
        let reopenHost = UIHostingController(rootView: pond)
        reopenHost.loadViewIfNeeded()
        reopenHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        reopenHost.view.layoutIfNeeded()
        #expect(populatedModel.twin.pond.world == firstWorld)
        #expect(populatedModel.selectedDay == dayBeforeClose)

        // An empty dial face with zero arcs paints no residual green ring arc at the outer stroke radius.
        let radius: CGFloat = 80
        let emptyFace = GooseDialFace(arcs: []).frame(width: 2 * radius, height: 2 * radius)
        let renderer = ImageRenderer(content: emptyFace)
        renderer.scale = 1
        let emptyCg = try #require(renderer.cgImage)
        let strokePixel = try #require(emptyCg.cropping(to: CGRect(x: radius + GooseDialSize.ring(0, radius: radius), y: radius, width: 1, height: 1)))
        var pixelBytes = [UInt8](repeating: 0, count: 4)
        let srgb = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        try pixelBytes.withUnsafeMutableBytes { buf in
            let ctx = try #require(CGContext(data: buf.baseAddress, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                             space: srgb, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
            ctx.draw(strokePixel, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        }
        let recoveryMint = Core21Color.recoveryMint.rgba
        #expect(!(pixelBytes[3] > 0 && abs(Int(pixelBytes[1]) - Int(recoveryMint.green)) <= 8))

        // 2. Negative control: unpopulated model without a pond world creates no live scene and preserves Today state.
        let emptySuite = "goose.tests.pond.empty.\(UUID().uuidString)"
        let emptyDefaults = try #require(UserDefaults(suiteName: emptySuite))
        defer { UserDefaults.standard.removePersistentDomain(forName: emptySuite) }
        let emptyModel = GooseAppModel(
            arguments: [], defaults: emptyDefaults, store: .inert,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { fixedNow }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert)
        )
        let emptyDay = emptyModel.selectedDay
        emptyModel.twin.enterPond()
        #expect(emptyModel.twin.pond.world == nil)
        #expect(emptyModel.selectedDay == emptyDay)
    }

    @MainActor
    @Test func dialFacePreservesTheSuppliedColourOnEachRing() throws {
        // These two colours used to be replaced by recovery mint and danger rose based on ring index.
        let outer = Core21Color.oxygenBpc, inner = Core21Color.semaRose
        let radius: CGFloat = 120
        let face = GooseDialFace(arcs: [
            GooseDialArc(ring: 0, start: 45, sweep: 90, colour: outer.color),
            GooseDialArc(ring: 1, start: 225, sweep: 90, colour: inner.color),
        ]).frame(width: 2 * radius, height: 2 * radius)
        let renderer = ImageRenderer(content: face)
        renderer.scale = 1
        let image = try #require(renderer.cgImage)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))

        // Sample the solid centre of each stroke, away from the other ring's glow.
        for (x, token) in [(radius + GooseDialSize.ring(0, radius: radius), outer),
                           (radius - GooseDialSize.ring(1, radius: radius), inner)] {
            let pixel = try #require(image.cropping(to: CGRect(x: x, y: radius, width: 1, height: 1)))
            var bytes = [UInt8](repeating: 0, count: 4)
            try bytes.withUnsafeMutableBytes { buffer in
                let context = try #require(CGContext(data: buffer.baseAddress, width: 1, height: 1,
                                                     bitsPerComponent: 8, bytesPerRow: 4, space: space,
                                                     bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
                context.draw(pixel, in: CGRect(x: 0, y: 0, width: 1, height: 1))
            }
            let expected = token.rgba
            #expect(bytes[3] == expected.alpha)
            #expect(abs(Int(bytes[0]) - Int(expected.red)) <= 2 &&
                    abs(Int(bytes[1]) - Int(expected.green)) <= 2 &&
                    abs(Int(bytes[2]) - Int(expected.blue)) <= 2, "\(token) rendered as \(bytes)")
        }
    }

    @MainActor
    @Test func storeCoordinatorAndProductionScreensContainNoFakeFixtures() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-nofake-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = "goose.tests.nofake.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        let pages = try #require(UserDefaults(suiteName: suite + ".pages"))
        defer {
            UserDefaults.standard.removePersistentDomain(forName: suite)
            UserDefaults.standard.removePersistentDomain(forName: suite + ".pages")
        }

        let ownFolder = root.appendingPathComponent("own", isDirectory: true)
        let sampleRoot = root.appendingPathComponent("sample", isDirectory: true)
        let stagingRoot = root.appendingPathComponent("staging", isDirectory: true)
        try FileManager.default.createDirectory(at: ownFolder, withIntermediateDirectories: true)

        let corePath = root.appendingPathComponent("whoop.sqlite").path
        let journalPath = root.appendingPathComponent("biohack.sqlite").path
        let fixedNow = SamplePerson.now
        let nowSec = Int64(fixedNow.timeIntervalSince1970)
        let ledger = GooseOffloadLedger { root.appendingPathComponent("ledger.json") }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: corePath) },
            openBiohack: { try SqliteBiohackStore(path: journalPath, zone: .timeZone(.current), clock: { nowSec }) },
            offloadLedger: ledger,
            admission: GooseWriterAdmission(),
            revisions: GooseStoreRevisions(),
            clock: { fixedNow }
        )

        // 1. Live boot with empty scratch stores and no demo launch arguments shows true empty data and zero demo rows.
        let model = GooseAppModel(
            arguments: [], defaults: defaults, store: coordinator,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { fixedNow }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert),
            archivePaths: .init(core: URL(fileURLWithPath: corePath), journal: URL(fileURLWithPath: journalPath)),
            backupStagingRoot: stagingRoot, ownPages: pages, ownFiles: .folder(ownFolder), sampleRoot: sampleRoot
        )
        #expect(!model.consentAccepted && !model.onboardingCompleted)
        model.acceptConsent()
        model.completeOnboarding()
        #expect(model.consentAccepted && model.onboardingCompleted)
        model.refresh()
        await model.settle()

        #expect(model.mode == .live && !model.inSample)
        let liveEmptyBundle = try #require(model.bundle)
        #expect(liveEmptyBundle.storesId == coordinator.id)
        #expect(liveEmptyBundle.inputs.today.doses.isEmpty)
        #expect(liveEmptyBundle.inputs.foodDay.entries.isEmpty)
        #expect(liveEmptyBundle.foodDay.mealIds.isEmpty)
        #expect(liveEmptyBundle.today.metrics.recoveryPct == nil)

        let host = UIHostingController(
            rootView: RootTabView(selectedTab: .today)
                .environment(model)
                .environment(\.gooseTheme, model.theme)
        )
        host.loadViewIfNeeded()
        host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        host.view.layoutIfNeeded()

        let projection = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 1,
                sessionId: "honesty-empty",
                sourceRevision: 1,
                nowSec: 1_798_030_800,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                union13: true,
                importedKeys: [],
                storedKeys: [],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: []
            )
        )
        #expect(!projection.labels.contains { $0.contains("68 nights") })
        #expect(projection.answered == 0)

        // 2. Enter Sample through the real control and observe the seeded sample person rows.
        model.enterSample()
        await model.settle()
        #expect(model.mode == .demo && model.inSample)
        let sampleBundle = try #require(model.bundle)
        #expect(model.store !== coordinator && sampleBundle.storesId == model.store.id)
        #expect(!sampleBundle.inputs.today.doses.isEmpty)
        let savedMeals = sampleBundle.inputs.foodDay.entries.map(\.id)
        #expect(!savedMeals.isEmpty)
        #expect(sampleBundle.foodDay.mealIds.sorted() == savedMeals.sorted())

        // 3. Negative control: exit Sample back to live and verify zero sample rows leak into live UI or scratch stores.
        model.exitSample()
        await model.settle()
        #expect(model.mode == .live && !model.inSample)
        let liveAfterSample = try #require(model.bundle)
        #expect(model.store === coordinator && liveAfterSample.storesId == coordinator.id)
        #expect(liveAfterSample.inputs.today.doses.isEmpty)
        #expect(liveAfterSample.inputs.foodDay.entries.isEmpty)
        #expect(liveAfterSample.foodDay.mealIds.isEmpty)

        let reopenedJournal = try SqliteBiohackStore(path: journalPath, zone: .timeZone(.current), clock: { nowSec })
        #expect(try await reopenedJournal.listAllDoses().isEmpty)
        try await reopenedJournal.close()
        let reopenedCore = try await WhoopStore(path: corePath, pruneUndoOnOpen: false)
        defer { try? reopenedCore.close() }
        let foodEntries = try await reopenedCore.foodLogEntries(from: "0000-01-01", to: "9999-12-31")
        #expect(foodEntries.isEmpty)
        #expect((try await reopenedCore.recentFoods(limit: 10)).isEmpty)
    }

    @Test func p01NoVialCommitNeverDebitsActiveLotWhileConfirmedLotDebits() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-p01-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let nowMs: Int64 = 1_766_200_000_000
        let nowSec = nowMs / 1_000
        let store = try SqliteBiohackStore(path: dir.appendingPathComponent("biohack.sqlite").path, zone: .utc, clock: { nowSec })
        let coordinator = GooseStoreCoordinator(openBiohack: { store })
        let lot = try InventoryLot(
            id: "lot-test-1", compoundId: "bpc_157", presetId: nil, label: "BPC Lot 1",
            mode: .vialReconstitution, initialAmount: 10.0, remainingAmount: 10.0, unitLabel: "mg",
            vialMg: 10.0, diluentMl: 2.0, reconstitutedAtEpochSec: nowSec - 86_400,
            expiresAtEpochSec: nowSec + 30 * 86_400, isActiveDraw: true
        )
        try await store.saveInventoryLot(lot)

        let unrecordedDraft = PendingDoseDraft(
            requestId: "req-unrec-1", compoundId: "bpc_157", compoundName: "BPC-157",
            amount: .known(value: 0.5, unit: .mg), route: .subcutaneous, formulation: .immediateRelease,
            fedState: .auto, site: .notRecorded, lot: .notRecorded,
            when: .at(epochSec: nowSec - 60), zoneId: "UTC"
        )
        let unrecordedCommit = try PendingDoseCommit.make(unrecordedDraft, lots: [lot], nowMs: nowMs, zone: .utc).get()
        _ = try await coordinator.commitPendingDose(unrecordedCommit)
        #expect(try await store.getInventoryLot("lot-test-1")?.remainingAmount == 10.0)

        let confirmedDraft = PendingDoseDraft(
            requestId: "req-conf-1", compoundId: "bpc_157", compoundName: "BPC-157",
            amount: .known(value: 0.5, unit: .mg), route: .subcutaneous, formulation: .immediateRelease,
            fedState: .auto, site: .notRecorded, lot: .confirmed(lotId: "lot-test-1", presetId: nil, source: .userPicked),
            when: .at(epochSec: nowSec), zoneId: "UTC"
        )
        let confirmedCommit = try PendingDoseCommit.make(confirmedDraft, lots: [lot], nowMs: nowMs, zone: .utc).get()
        _ = try await coordinator.commitPendingDose(confirmedCommit)
        #expect(try await store.getInventoryLot("lot-test-1")?.remainingAmount == 9.5)
    }

    @Test func p05AndP12DoseUpdatePreservesNoteAndClearsDoseUnknown() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-p05-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let nowSec: Int64 = 1_766_200_000
        let store = try SqliteBiohackStore(path: dir.appendingPathComponent("biohack.sqlite").path, zone: .utc, clock: { nowSec })
        let coordinator = GooseStoreCoordinator(openBiohack: { store })
        let initial = try DoseEvent(
            "d-note-1", "caffeine", "Caffeine", 100, nowSec, 5.5,
            doseAmount: 100, doseUnit: .mg, route: .oral, formulation: .immediateRelease,
            note: "Keep this note"
        )
        try await store.logDose(initial)
        let editedAmountOnly = GooseDoseRecord(
            id: "d-note-1", compoundId: "caffeine", amount: 150, unit: .mg,
            takenAtEpochSec: nowSec, route: .oral, formulation: .immediateRelease,
            fedState: .auto, doseUnknown: false
        )
        try await coordinator.updateDose(editedAmountOnly, note: nil, presentKeys: ["overrideHalfLifeHours"])
        let readBack = try #require(try await store.getDoseById("d-note-1"))
        #expect(readBack.doseAmount == 150)
        #expect(readBack.note == "Keep this note")

        let unknownInitial = try DoseEvent(
            "d-unk-1", "caffeine", "Caffeine", 0, nowSec, 5.5,
            doseAmount: 0, doseUnit: .mg, route: .oral, formulation: .immediateRelease,
            doseUnknown: true
        )
        try await store.logDose(unknownInitial)
        let unknownEdited = GooseDoseRecord(
            id: "d-unk-1", compoundId: "caffeine", amount: 200, unit: .mg,
            takenAtEpochSec: nowSec, route: .oral, formulation: .immediateRelease,
            fedState: .auto, doseUnknown: false
        )
        try await coordinator.updateDose(unknownEdited, note: nil, presentKeys: ["doseUnknown", "overrideHalfLifeHours"])
        let unkReadBack = try #require(try await store.getDoseById("d-unk-1"))
        #expect(unkReadBack.doseUnknown == false)
        #expect(unkReadBack.doseAmount == 200)
    }

    @Test func p03BehavioursDayAnswersAreIsolatedPerDay() async throws {
        // A question the sample person has no answers to.
        let stores = try await SamplePerson.stores(), question = "Read before bed"
        try await stores.coordinator.setJournalAnswer(dayIso: "2026-12-20", question: question, answeredYes: true)
        try await stores.coordinator.setJournalAnswer(dayIso: "2026-12-19", question: question, answeredYes: false)
        let entries = try await stores.bundle().inputs.journalEntries
        let key = JournalRead.normalize(question)

        func answerOn(_ dayIso: String) async throws -> Double? {
            let dayRows = entries.filter { $0.day == dayIso }
            let proj = try await GooseCore.behaviours(
                BehavioursRequest(
                    generation: 1,
                    sessionId: "p03-\(dayIso)",
                    sourceRevision: 1,
                    nowSec: 1_797_858_000,
                    dayISO: dayIso,
                    zoneID: "Australia/Perth",
                    union13: true,
                    importedKeys: dayRows.map(\.question),
                    storedKeys: [],
                    nativeKeys: dayRows.map(\.question),
                    numericAnswers: dayRows.map { $0.answeredYes ? 1.0 : 0.0 },
                    doseIds: []
                )
            )
            guard let idx = proj.orderedIds.firstIndex(where: { JournalRead.normalize($0) == key })
                    ?? proj.labels.firstIndex(where: { JournalRead.normalize($0) == key }),
                  idx < proj.answers.count else {
                return nil
            }
            return proj.answers[idx]
        }

        #expect(try await answerOn("2026-12-20") == 1.0)
        #expect(try await answerOn("2026-12-19") == 0.0)
        #expect(try await answerOn("2026-12-18") == nil)
    }

    @Test func r12TodayWithBurnSoFarAndNoDietPlanHasNoDailyTarget() throws {
        let suite = "goose.tests.r12.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        // On today, burn-so-far is NOT a full-day target: CoreDietPlan.resolveTargets receives 0 and returns nil.
        #expect(CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, defaults: scratchDefaults) == nil)
        #expect(CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: nil, isSampleMode: true, defaults: scratchDefaults) == nil)

        // A finished past day with a real positive full-day burn still produces a target.
        let pastResolved = CoreDietPlan.resolveTargets(fullDayBurnKcal: 2_100, male: true, defaults: scratchDefaults)
        #expect(pastResolved?.kcal == 2_100)

        // Seed today's 300 kcal intake and 425 kcal burn-so-far (6 hours of 1,700 kcal/day resting) with no diet target.
        let day = try #require(PkLocalDate(iso: "2026-12-22"))
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let dayStart = DoseDueSlots.logicalDayWindow(day, zone: .timeZone(perth)).start
        let sixHoursLater = dayStart + 21_600
        let loggedAt = Int(dayStart + 3_600)
        let meal300 = GooseFoodEntry(stored: FoodLogEntry(
            id: "meal-300-today", loggedAt: loggedAt, day: day.description, foodId: nil, name: "Greek yoghurt",
            grams: nil, per100g: nil, totals: ["energy_kcal": 300, "protein_g": 25, "carbs_g": 18, "fat_g": 12],
            origin: .quick, createdAt: loggedAt, updatedAt: loggedAt
        ))
        let seededFood = try FoodDaySnapshot.build(
            FoodDayInputs(dayIso: day.description, dayStartEpochSec: dayStart, entries: [meal300], restingKcalPerDay: 1_700)
        )
        let todayProjection = foodDayProjection(
            from: seededFood,
            nowEpochSec: sixHoursLater,
            dayISO: day.description,
            zoneID: perth.identifier
        )
        #expect(todayProjection.mealIds == [meal300.id])
        let eaten = try #require(todayProjection.energyKcal)
        #expect(eaten == 300)
        #expect(todayProjection.eatenKcal.compactMap { $0 }.last == eaten)
        let burned = try #require(todayProjection.burnedThroughNowKcal)
        // The snapshot stores its hourly rate (1,700 / 24) as Float32.
        #expect(abs(burned - 425) <= Double(Float(425).ulp))
        #expect(todayProjection.goalKcal == nil)

        // Negative control: save a 1,900 kcal maintain plan on the same today state and verify exact goal (1,900) and remaining (1,600) kcal.
        let plan1900 = DietPlan(goal: .maintain, mode: .simple, pacePercent: 0, form: .balanced,
                                startDay: "2026-12-01", startWeightKg: 75)
        #expect(CoreDietPlan.savePlan(plan1900, burnKcal: 1_900, to: scratchDefaults))
        let resolvedPlan = try #require(CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, weightKg: 75, defaults: scratchDefaults))
        #expect(resolvedPlan.kcal == 1_900)
        #expect(resolvedPlan.kcal - Int(eaten.rounded()) == 1_600)
    }

    @Test func r5SavedLosePlanUsesStoredPlanBurnOnToday() throws {
        let suite = "goose.tests.r5lose.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let plan = DietPlan(goal: .lose, mode: .simple, pacePercent: 0.5, form: .balanced,
                            startDay: "2026-12-01", startWeightKg: 80)
        #expect(CoreDietPlan.savePlan(plan, burnKcal: 2_400, to: scratchDefaults))

        let expected = DietTargets.resolve(plan, person: DietPerson(weightKg: 80, heightCm: nil, age: nil, male: true), burnKcal: 2_400)
        let expectedKcal = max(Int(expected.eatingDayKcal.rounded()), Int(FoodTargets.minimumKcal))
        let resolved = CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, weightKg: 80, defaults: scratchDefaults)
        #expect(resolved?.kcal == expectedKcal)
        #expect(resolved?.kcal != Int(FoodTargets.minimumKcal))
        #expect(resolved?.assumesWeightText == nil)

        // With no weight the targets stand on the assumed 70 kg body, and say so explicitly.
        let assumedResolved = CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, weightKg: nil, defaults: scratchDefaults)
        #expect(assumedResolved?.assumesWeightText == "Assumes 70 kg")
    }

    @Test func r5SavedMaintainPlanUsesStoredPlanBurnOnToday() throws {
        let suite = "goose.tests.r5maint.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let plan = DietPlan(goal: .maintain, mode: .simple, pacePercent: 0, form: .balanced,
                            startDay: "2026-12-01", startWeightKg: 80)
        #expect(CoreDietPlan.savePlan(plan, burnKcal: 2_400, to: scratchDefaults))

        let resolved = CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, weightKg: 80, defaults: scratchDefaults)
        #expect(resolved?.kcal == 2_400)
    }

    @Test func r5SavedPlanWithoutStoredPlanBurnReturnsNilOnToday() throws {
        let suite = "goose.tests.r5noburn.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let losePlan = DietPlan(goal: .lose, mode: .simple, pacePercent: 0.5, form: .balanced,
                                startDay: "2026-12-01", startWeightKg: 80)
        #expect(CoreDietPlan.applyPortablePlan(losePlan.encoded(), to: scratchDefaults))
        #expect(CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, defaults: scratchDefaults) == nil)

        let maintainPlan = DietPlan(goal: .maintain, mode: .simple, pacePercent: 0, form: .balanced,
                                    startDay: "2026-12-01", startWeightKg: 80)
        #expect(CoreDietPlan.applyPortablePlan(maintainPlan.encoded(), to: scratchDefaults))
        #expect(CoreDietPlan.resolveTargets(fullDayBurnKcal: 0, male: true, defaults: scratchDefaults) == nil)
    }
}
