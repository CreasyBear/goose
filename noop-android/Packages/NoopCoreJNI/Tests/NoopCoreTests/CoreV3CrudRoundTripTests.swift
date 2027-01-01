import Foundation
import GooseBiohack
import GooseAppState
import StrandCore
import WhoopStore
@testable import NoopCore
import XCTest

final class CoreV3CrudRoundTripTests: XCTestCase {
    func testCustomBehavioursPersistExtendedFieldsD9() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_beh")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        let rep = try await CoreV3TestSupport.call("biohack.replaceCustomBehaviours", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "items": [[
                "id": "beh_sauna",
                "title": "Sauna",
                "prompt": "Did you sauna?",
                "answerKind": "COUNT",
                "group": "Recovery",
                "unit": "min",
                "sortIndex": 3,
                "aliases": ["heat", "dry_sauna"],
            ]],
        ])
        XCTAssertEqual(rep["count"] as? Int, 1)

        let read = try await CoreV3TestSupport.call("biohack.behaviourRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "activeOnly": true,
        ])
        let payloads = try XCTUnwrap(read["payloadsJson"] as? [String])
        XCTAssertEqual(payloads.count, 1)
        let decoded = try BiohackJsonCodec.decodeCustomBehaviour(payloads[0])
        XCTAssertEqual(decoded.group, "Recovery")
        XCTAssertEqual(decoded.unit, "min")
        XCTAssertEqual(decoded.sortIndex, 3)
        XCTAssertEqual(decoded.aliases, ["heat", "dry_sauna"])

        // Refusal: blank title rolls back whole replacement
        let bad = try await CoreV3TestSupport.call("biohack.replaceCustomBehaviours", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "items": [["id": "beh_bad", "title": "", "prompt": "x"]],
        ])
        XCTAssertNotNil(bad["error"])
    }

    func testAllCrudOpsRoundTripAndUnknownSubOpRefusal() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_crud")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now]

        // journalRevision
        let jr = try await CoreV3TestSupport.call("biohack.journalRevision", base)
        XCTAssertNotNil(jr["journalRevision"])

        // catalogWrite & catalogRead
        let stackItem = StackCompound(id: "caffeine", name: "Caffeine", defaultDoseMg: 100, halfLifeHours: 5.5, timingLabel: "AM")
        let cw = try await CoreV3TestSupport.call("biohack.catalogWrite", base.merging([
            "op": "upsertStackCompound", "payloadJson": try BiohackJsonCodec.encodeStack(stackItem),
        ]) { $1 })
        XCTAssertEqual(cw["ok"] as? Bool, true)
        let cr = try await CoreV3TestSupport.call("biohack.catalogRead", base.merging(["op": "listStack"]) { $1 })
        XCTAssertEqual((cr["payloadsJson"] as? [String])?.count, 1)
        let crBad = try await CoreV3TestSupport.call("biohack.catalogRead", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(crBad["error"])
        let cwBad = try await CoreV3TestSupport.call("biohack.catalogWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(cwBad["error"])

        // recoveryWrite & recoveryRead (missing delete claims changed: false)
        let rw = try await CoreV3TestSupport.call("biohack.recoveryWrite", base.merging([
            "op": "saveRecovery", "id": "food_edit_1", "payload": #"{"kind":"foodEdit"}"#,
        ]) { $1 })
        XCTAssertEqual(rw["changed"] as? Bool, true)
        let rr = try await CoreV3TestSupport.call("biohack.recoveryRead", base)
        XCTAssertEqual((rr["entries"] as? [String: String])?["food_edit_1"], #"{"kind":"foodEdit"}"#)
        let rDelMissing = try await CoreV3TestSupport.call("biohack.recoveryWrite", base.merging([
            "op": "deleteRecovery", "id": "does_not_exist",
        ]) { $1 })
        XCTAssertEqual(rDelMissing["changed"] as? Bool, false)
        let rwBad = try await CoreV3TestSupport.call("biohack.recoveryWrite", base.merging(["op": "bogus", "id": "x"]) { $1 })
        XCTAssertNotNil(rwBad["error"])

        // foodDoseSync & foodDoseSync.read
        let fds = try await CoreV3TestSupport.call("biohack.foodDoseSync", base.merging([
            "op": "suppressExternalRef", "externalRefId": "food:coffee:1", "reason": "USER_DELETED",
        ]) { $1 })
        XCTAssertEqual(fds["status"] as? String, "SUPPRESSED")
        let fdsr = try await CoreV3TestSupport.call("biohack.foodDoseSync.read", base.merging([
            "op": "isExternalRefSuppressed", "externalRefId": "food:coffee:1",
        ]) { $1 })
        XCTAssertEqual(fdsr["value"] as? Bool, true)
        let fdsBad = try await CoreV3TestSupport.call("biohack.foodDoseSync", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(fdsBad["error"])
        let fdsrBad = try await CoreV3TestSupport.call("biohack.foodDoseSync.read", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(fdsrBad["error"])

        // noteWrite & noteRead (need existing dose for FK)
        let d = try DoseEvent("d_note", "caffeine", "Caffeine", 100, now, 5.5, doseAmount: 100, doseUnit: .mg)
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", base.merging([
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(d),
        ]) { $1 })
        let note = try DoseSessionNote(id: "n1", doseId: "d_note", recordedAtEpochSec: now, text: "clear focus")
        let nw = try await CoreV3TestSupport.call("biohack.noteWrite", base.merging([
            "op": "insertDoseNote", "payloadJson": try BiohackJsonCodec.encodeDoseNote(note),
        ]) { $1 })
        XCTAssertEqual(nw["ok"] as? Bool, true)
        let nr = try await CoreV3TestSupport.call("biohack.noteRead", base.merging(["op": "listAllDoseNotes"]) { $1 })
        XCTAssertEqual((nr["payloadsJson"] as? [String])?.count, 1)
        let nwBad = try await CoreV3TestSupport.call("biohack.noteWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(nwBad["error"])
        let nrBad = try await CoreV3TestSupport.call("biohack.noteRead", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(nrBad["error"])

        // scheduleWrite & scheduleRead
        let sched = try DoseSchedule(
            id: "sch_rt", compoundId: "caffeine", startEpochSec: now,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 7)])
        let sw = try await CoreV3TestSupport.call("biohack.scheduleWrite", base.merging([
            "op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched),
        ]) { $1 })
        XCTAssertEqual(sw["ok"] as? Bool, true)
        let sr = try await CoreV3TestSupport.call("biohack.scheduleRead", base.merging(["activeOnly": true]) { $1 })
        XCTAssertEqual((sr["payloadsJson"] as? [String])?.count, 1)
        let swBad = try await CoreV3TestSupport.call("biohack.scheduleWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(swBad["error"])

        // programWrite & programRead
        let prog = try ProgramRecord(id: "prog_rt", title: "Focus", kind: .stack, startDayIso: "2026-12-01")
        let pw = try await CoreV3TestSupport.call("biohack.programWrite", base.merging([
            "op": "upsertProgram", "programJson": try BiohackJsonCodec.encodeProgram(prog),
        ]) { $1 })
        XCTAssertEqual(pw["ok"] as? Bool, true)
        let pr = try await CoreV3TestSupport.call("biohack.programRead", base.merging(["activeOnly": true]) { $1 })
        XCTAssertEqual((pr["payloadsJson"] as? [String])?.count, 1)
        let pwBad = try await CoreV3TestSupport.call("biohack.programWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(pwBad["error"])

        // supplyWrite & supplyRead
        let inv = try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 1000)
        let supW = try await CoreV3TestSupport.call("biohack.supplyWrite", base.merging([
            "op": "upsertInventory", "payloadJson": try BiohackJsonCodec.encodeInventory(inv),
        ]) { $1 })
        XCTAssertEqual(supW["ok"] as? Bool, true)
        let supR = try await CoreV3TestSupport.call("biohack.supplyRead", base.merging(["op": "listInventory"]) { $1 })
        XCTAssertEqual((supR["payloadsJson"] as? [String])?.count, 1)
        let supWBad = try await CoreV3TestSupport.call("biohack.supplyWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(supWBad["error"])
        let supRBad = try await CoreV3TestSupport.call("biohack.supplyRead", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(supRBad["error"])

        // trialWrite & trialRead
        let spec = try FrozenTrialProtocol(
            trialId: "tr_rt", hypothesisId: "h_rt",
            hypothesisStatement: "Lower afternoon caffeine improves HRV",
            competingHypothesis: "No change", compound: "caffeine",
            doseMg: 100, timingRule: "before 12:00",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: now)
        let trial = TrialRecord(protocolSpec: spec, state: .baselineGate)
        let tw = try await CoreV3TestSupport.call("biohack.trialWrite", base.merging([
            "op": "saveTrial", "payloadJson": try BiohackJsonCodec.encodeTrial(trial),
        ]) { $1 })
        XCTAssertEqual(tw["ok"] as? Bool, true)
        let tr = try await CoreV3TestSupport.call("biohack.trialRead", base.merging(["op": "listTrials"]) { $1 })
        XCTAssertEqual((tr["payloadsJson"] as? [String])?.count, 1)
        let twBad = try await CoreV3TestSupport.call("biohack.trialWrite", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(twBad["error"])
        let trBad = try await CoreV3TestSupport.call("biohack.trialRead", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(trBad["error"])

        // metabolicWrite & metabolicRead
        let mlog = MetabolicDayLog(date: "2026-12-20", alcoholUnits: 0, electrolytesMg: 500)
        let mw = try await CoreV3TestSupport.call("biohack.metabolicWrite", base.merging([
            "payloadJson": try BiohackJsonCodec.encodeMetabolic(mlog),
        ]) { $1 })
        XCTAssertEqual(mw["ok"] as? Bool, true)
        let mr = try await CoreV3TestSupport.call("biohack.metabolicRead", base.merging(["op": "listMetabolicLogs"]) { $1 })
        XCTAssertEqual((mr["payloadsJson"] as? [String])?.count, 1)
        let mrBad = try await CoreV3TestSupport.call("biohack.metabolicRead", base.merging(["op": "bogus"]) { $1 })
        XCTAssertNotNil(mrBad["error"])

        // archiveWrite & archiveRead (sailing)
        let report = SailingSessionReport(
            sessionId: "sail_1", title: "Harbour", startedAtSec: now - 3600, durationSec: 3600,
            avgHr: 112, peakHr: 148, zoneMinutes: [1: 20, 2: 40],
            isometricZ1Z2BasePct: 80.0, anaerobicZ4Z5Pct: 5.0, tackBursts: [],
            peakBurstHr: 148, firstWindowBaselineHr: 110, finalWindowBaselineHr: 114,
            cardiacDriftPct: 3.6, driftSeverity: .low,
            estimatedFluidLossLiters: 0.7, estimatedSodiumLossMg: 500,
            sessionLoadScore: 90.0, acuteLoad7d: 200.0, chronicLoad28d: nil,
            acwr: nil, acwrBand: .calibrating, distanceNm: 4.2, avgSpeedKnots: 4.2, maxSpeedKnots: 6.1)
        let aw = try await CoreV3TestSupport.call("biohack.archiveWrite", base.merging([
            "payloadJson": try BiohackJsonCodec.encodeSailing(StoredSailingSession(report: report)),
        ]) { $1 })
        XCTAssertEqual(aw["ok"] as? Bool, true)
        let ar = try await CoreV3TestSupport.call("biohack.archiveRead", base)
        XCTAssertEqual((ar["payloadsJson"] as? [String])?.count, 1)
        let awBad = try await CoreV3TestSupport.call("biohack.archiveWrite", base.merging(["payloadJson": "{bad"]) { $1 })
        XCTAssertNotNil(awBad["error"])

        // biomarkerWrite & biomarkerRead (qualitative NaN survives)
        let reading = try BiomarkerReading(
            markerKey: "hla_b27", displayName: "HLA-B27", value: .nan, unit: "",
            date: "2026-12-17", labName: "Lab", valueText: "Negative")
        let panel = BiomarkerPanel(panelId: "p_rt", date: "2026-12-17", labName: "Lab", readings: [reading])
        let bw = try await CoreV3TestSupport.call("biohack.biomarkerWrite", base.merging([
            "payloadJson": try BiohackJsonCodec.encodePanel(panel),
        ]) { $1 })
        XCTAssertEqual(bw["ok"] as? Bool, true)
        let br = try await CoreV3TestSupport.call("biohack.biomarkerRead", base)
        XCTAssertEqual((br["payloadsJson"] as? [String])?.count, 1)
        let decodedPanel = try BiohackJsonCodec.decodePanel(try XCTUnwrap((br["payloadsJson"] as? [String])?.first))
        XCTAssertEqual(decodedPanel.readings.first?.valueText, "Negative")
        let bwBad = try await CoreV3TestSupport.call("biohack.biomarkerWrite", base.merging(["payloadJson": "{bad"]) { $1 })
        XCTAssertNotNil(bwBad["error"])

        // twinWrite & twinRead
        let tw2 = try await CoreV3TestSupport.call("biohack.twinWrite", base.merging([
            "payloadJson": #"{"v":1}"#,
        ]) { $1 })
        XCTAssertEqual(tw2["ok"] as? Bool, true)
        let tr2 = try await CoreV3TestSupport.call("biohack.twinRead", base)
        XCTAssertEqual(tr2["payloadJson"] as? String, #"{"v":1}"#)
        let tw2Bad = try await CoreV3TestSupport.call("biohack.twinWrite", ["dbPath": dbPath])
        XCTAssertNotNil(tw2Bad["error"])
    }
}

extension CoreV3CrudRoundTripTests {
    func testAppleArchiveRestoresMicrogramTrialForAndroid() async throws {
        let root = try CoreV3TestSupport.makeScratchDir("mcg-archive")
        defer { try? FileManager.default.removeItem(at: root) }
        let now: Int64 = 1_797_705_000
        let source = root.appendingPathComponent("apple.sqlite").path
        let whoop = try await WhoopStore(path: source)
        let journal = try SqliteBiohackStore(path: root.appendingPathComponent("goose_biohack.sqlite").path,
                                              zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        let plan = try FrozenTrialProtocol(trialId: "mcg", hypothesisId: "h", hypothesisStatement: "Change",
            competingHypothesis: "None", compound: "caffeine", doseMg: 112.5, timingRule: "AM",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: now, doseUnit: .mcg)
        let finding = EvidenceEntry(evidenceId: "e", trialId: "mcg", hypothesisId: "h", compound: "caffeine",
            doseMg: 112.5, doseUnit: .mcg, primaryMetric: .hrvMs, expectedDirection: .increase, verdict: .inconclusive,
            effect: BlockBootstrapResult(metric: .hrvMs, pointEstimate: 1, ciLower95: -1, ciUpper95: 3,
                baselineMeanResidual: 0, activeMeanResidual: 1, baselineCount: 14, activeCount: 14,
                blockLengthDays: 2, bootstrapIterations: 1000, practicalThreshold: 2),
            adherencePct: 100, confounderOverlapPct: 0, observedConfounders: [], washoutCleanDays: 7,
            auditedAtEpochSec: now, rationale: "Synthetic")
        try await journal.saveTrial(TrialRecord(protocolSpec: plan, state: .inconclusive, evidence: finding))
        try await journal.saveEvidence(finding)
        try await whoop.checkpointWAL()
        let extras = root.appendingPathComponent("extras")
        let digest = try await NoopBakArchive.stageExportSidecars(journal: journal, coreDatabasePath: source,
            prefs: [:], linkLedgerPath: nil, into: extras.path)
        try await journal.close()
        let settings = try JSONSerialization.data(withJSONObject: [GooseBackupPrefsCodec.journalDigestKey: try XCTUnwrap(digest)])
        let archive = root.appendingPathComponent("mcg.noopbak")
        let scratch = root.appendingPathComponent("scratch")
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        let export = await CoreBackup.export(store: whoop, dbPath: source, to: archive.path, scratch: scratch.path,
            appVersion: "test", appBuild: "1", hostSettings: settings,
            extraFiles: [
                NoopBakArchive.journalEntry: extras.appendingPathComponent(NoopBakArchive.journalEntry),
                NoopBakArchive.prefsEntry: extras.appendingPathComponent(NoopBakArchive.prefsEntry),
            ],
            platform: "ios")
        XCTAssertEqual(export, .done)
        let target = root.appendingPathComponent("android.sqlite").path
        let restore = root.appendingPathComponent("restore")
        try FileManager.default.createDirectory(at: restore, withIntermediateDirectories: true)
        XCTAssertEqual(CoreBackup.restore(from: archive.path, toDatabaseAt: target, scratch: restore.path,
            wantedExtraEntries: [NoopBakArchive.journalEntry, NoopBakArchive.prefsEntry]), .imported)
        let path = CoreBackup.restoredExtrasDirectoryURL(scratch: restore.path).appendingPathComponent(NoopBakArchive.journalEntry).path
        defer { Task { await CoreV3TestSupport.release(dbPath: path) } }
        func payload(_ op: String) async throws -> String {
            let result = try await CoreV3TestSupport.call("biohack.trialRead", [
                "dbPath": path, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now, "op": op,
            ])
            let rows = try XCTUnwrap(result["payloadsJson"] as? [String])
            XCTAssertEqual(rows.count, 1)
            return try XCTUnwrap(rows.first)
        }
        let raw = try await payload("listTrials")
        let restored = try BiohackJsonCodec.decodeTrial(raw)
        XCTAssertEqual(restored.protocolSpec.doseUnit, .mcg)
        XCTAssertEqual(restored.protocolSpec.doseMg, 112.5)
        XCTAssertEqual(restored.evidence, finding)
        let evidence = try await payload("listEvidence")
        XCTAssertEqual(try BiohackJsonCodec.decodeEvidence(evidence), finding)
        if let transfer = ProcessInfo.processInfo.environment["GOOSE_MCG_TRANSFER"] {
            let records = try JSONSerialization.data(withJSONObject: ["trial": raw, "evidence": evidence])
            try records.write(to: URL(fileURLWithPath: transfer), options: .withoutOverwriting)
        }
    }
}
