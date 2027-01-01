import Foundation
import GooseAppState
import GooseBiohack

// Complete 78-method `CoreBiohack` CRUD & lazy panel RPC bridge (`v03-core-unification-spec.md` §1.1 & §2.5).
// Uses `BiohackJsonCodec` for lossless wire parity with `BiohackVaultCodec` and Kotlin `BiohackJsonCodec.kt`,
// `openReadOnlyStore` (`SQLITE_OPEN_READONLY`) for every read op, and `openStore` + `CloseGuard` for every write op.

extension CoreBiohack {
    static func runCrudOp(_ op: String, _ argsJSON: String) async -> String? {
        switch op {
        // Lazy Phase 0 §1.1 Panels + Persistent Journal Revision
        case "biohack.vialBench":
            return await decodeAndRun(argsJSON) { (input: VialBenchArgs) in try await vialBench(input) }
        case "biohack.bloodworkVault":
            return await decodeAndRun(argsJSON) { (input: BloodworkVaultArgs) in try await bloodworkVault(input) }
        case "biohack.journalRevision":
            return await decodeAndRun(argsJSON) { (input: BaseReadArgs) in try await readJournalRevision(input) }

        // Catalog (rows 1, 2, 43-50)
        case "biohack.catalogRead":
            return await decodeAndRunRawJSON(argsJSON) { (input: CatalogReadArgs) in try await catalogRead(input) }
        case "biohack.catalogWrite":
            return await decodeAndRun(argsJSON) { (input: CatalogWriteArgs) in try await catalogWrite(input) }

        // Doses & Undo (rows 3-8, 10-12, 16, 17, 30, 32, 34)
        case "biohack.doseRead":
            return await decodeAndRunRawJSON(argsJSON) { (input: DoseReadArgs) in try await doseRead(input) }
        case "biohack.doseRead.window":
            return await decodeAndRun(argsJSON) { (input: DoseWindowArgs) in try await doseReadWindow(input) }
        case "biohack.doseWrite":
            return await decodeAndRun(argsJSON) { (input: DoseWriteArgs) in try await doseWrite(input) }
        case "biohack.doseWrite.stack":
            return await decodeAndRun(argsJSON) { (input: DoseWriteStackArgs) in try await doseWriteStack(input) }
        case "biohack.doseUndo":
            return await decodeAndRun(argsJSON) { (input: DoseUndoArgs) in try await doseUndo(input) }
        case "biohack.doseUndo.restore":
            return await decodeAndRun(argsJSON) { (input: DoseUndoRestoreArgs) in try await doseUndoRestore(input) }

        // Undo of any tap, and the copies of the journal kept before an upgrade
        case "biohack.undoList":
            return await decodeAndRun(argsJSON) { (input: UndoListArgs) in try await undoList(input) }
        case "biohack.undo":
            return await decodeAndRun(argsJSON) { (input: UndoArgs) in try await undo(input) }
        case "biohack.journalCopies":
            return await decodeAndRun(argsJSON) { (input: JournalCopiesArgs) in try await journalCopies(input) }

        // The ways out when the journal does not open. None of them opens it as it is.
        case "biohack.restoreHold":
            return await decodeAndRun(argsJSON) { (input: RestoreHoldArgs) in
                RestoreHold(backupIsInPlace: input.backupIsInPlace, hasDataFromBefore: input.hasDataFromBefore,
                            needBytes: input.needBytes, opensWithoutNights: input.opensWithoutNights)
            }
        case "biohack.journalHold":
            return await decodeAndRun(argsJSON) { (input: JournalHoldArgs) in try await journalHold(input) }
        case "biohack.journalIsOlder":
            return await decodeAndRun(argsJSON) { (input: JournalPathArgs) -> [String: Bool] in
                do {
                    return ["isOlder": try JournalFile.isOlder(input.dbPath), "inspected": true]
                } catch {
                    throw BiohackStoreError.keepingShut(error, path: input.dbPath)
                }
            }
        case "biohack.journalHasEntries":
            return await decodeAndRun(argsJSON) { (input: JournalImageArgs) in
                ["hasEntries": try NoopBakArchive.hasEntries(journalAt: input.path)]
            }
        case "biohack.forgetMealDoses":
            return await decodeAndRun(argsJSON) { (input: JournalPathArgs) in try forgetMealDoses(input) }
        case "biohack.journalFile":
            return await decodeAndRun(argsJSON) { (input: JournalPathArgs) in try JournalFile.toSave(input.dbPath) }
        case "biohack.journalBackupCheck":
            return await decodeAndRun(argsJSON) { (input: JournalBackupArgs) in try await journalBackupCheck(input) }
        case "biohack.journalCopyCheck":
            return await decodeAndRun(argsJSON) { (input: JournalCopyArgs) in try await journalCopyCheck(input) }
        case "biohack.journalRestore":
            return await decodeAndRun(argsJSON) { (input: JournalRestoreArgs) in try await journalRestore(input) }
        case "biohack.journalRestoreCancel":
            return await decodeAndRun(argsJSON) { (input: JournalPathArgs) in try await journalRestoreCancel(input) }

        // Recoveries (rows 13-15)
        case "biohack.recoveryRead":
            return await decodeAndRun(argsJSON) { (input: BaseReadArgs) in try await recoveryRead(input) }
        case "biohack.recoveryWrite":
            return await decodeAndRun(argsJSON) { (input: RecoveryWriteArgs) in try await recoveryWrite(input) }
        case "biohack.unfinishedMealWrite":
            return await decodeAndRun(argsJSON) { (input: JournalImageArgs) in try unfinishedMealWrite(input) }

        // Marks that a dose is not to be made or asked for again (rows 18-22). The doses that meals give are `MealDoses`.
        case "biohack.foodDoseSync.read":
            return await decodeAndRunRawJSON(argsJSON) { (input: FoodSyncReadArgs) in try await foodDoseSyncRead(input) }
        case "biohack.foodDoseSync":
            return await decodeAndRun(argsJSON) { (input: FoodSyncWriteArgs) in try await foodDoseSyncWrite(input) }

        // Dose notes (rows 26-29)
        case "biohack.noteRead":
            return await decodeAndRun(argsJSON) { (input: NoteReadArgs) in try await noteRead(input) }
        case "biohack.noteWrite":
            return await decodeAndRun(argsJSON) { (input: NoteWriteArgs) in try await noteWrite(input) }

        // Schedules (rows 35, 36, 42)
        case "biohack.scheduleRead":
            return await decodeAndRun(argsJSON) { (input: FilteredListArgs) in try await scheduleRead(input) }
        case "biohack.scheduleWrite":
            return await decodeAndRun(argsJSON) { (input: ScheduleWriteArgs) in try await scheduleWrite(input) }

        // Programs (rows 37-39)
        case "biohack.programRead":
            return await decodeAndRun(argsJSON) { (input: FilteredListArgs) in try await programRead(input) }
        case "biohack.programWrite":
            return await decodeAndRunRawJSON(argsJSON) { (input: ProgramWriteArgs) in try await programWrite(input) }

        // Custom behaviours read (row 40; row 41 is `biohack.replaceCustomBehaviours`)
        case "biohack.behaviourRead":
            return await decodeAndRun(argsJSON) { (input: FilteredListArgs) in try await behaviourRead(input) }

        // Presets, aggregate inventory & v6 lots (rows 51-57)
        case "biohack.supplyRead":
            return await decodeAndRunRawJSON(argsJSON) { (input: SupplyReadArgs) in try await supplyRead(input) }
        case "biohack.supplyWrite":
            return await decodeAndRun(argsJSON) { (input: SupplyWriteArgs) in try await supplyWrite(input) }

        // Trials & evidence (rows 58-62)
        case "biohack.trialRead":
            return await decodeAndRunRawJSON(argsJSON) { (input: TrialReadArgs) in try await trialRead(input) }
        case "biohack.trialWrite":
            return await decodeAndRun(argsJSON) { (input: TrialWriteArgs) in try await trialWrite(input) }

        // Metabolic logs (rows 63-65)
        case "biohack.metabolicRead":
            return await decodeAndRunRawJSON(argsJSON) { (input: MetabolicReadArgs) in try await metabolicRead(input) }
        case "biohack.metabolicWrite":
            return await decodeAndRun(argsJSON) { (input: PayloadWriteArgs) in try await metabolicWrite(input) }

        // Sailing sessions archive compat (rows 66-67)
        case "biohack.archiveRead":
            return await decodeAndRun(argsJSON) { (input: BaseReadArgs) in try await archiveRead(input) }
        case "biohack.archiveWrite":
            return await decodeAndRun(argsJSON) { (input: PayloadWriteArgs) in try await archiveWrite(input) }

        // Biomarker panels (rows 68-69)
        case "biohack.biomarkerRead":
            return await decodeAndRun(argsJSON) { (input: BaseReadArgs) in try await biomarkerRead(input) }
        case "biohack.biomarkerWrite":
            return await decodeAndRun(argsJSON) { (input: PayloadWriteArgs) in try await biomarkerWrite(input) }

        default:
            return nil
        }
    }

    // MARK: - Shared Wire Envelopes

    struct BaseReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct FilteredListArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let activeOnly: Bool?
    }

    struct PayloadWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let payloadJson: String
    }

    struct PayloadsResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let payloadsJson: [String]
    }

    struct SinglePayloadResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let payloadJson: String?
    }

    struct BoolMutationResponse: Encodable, ExplicitNullEncoding {
        let ok: Bool
        let changed: Bool
        let journalRevision: UInt64
    }

    struct JournalRevisionResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
    }

    private static func readJournalRevision(_ args: BaseReadArgs) async throws -> JournalRevisionResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return JournalRevisionResponse(journalRevision: try await store.journalRevision())
    }

    // MARK: - Lazy biohack.vialBench (Pure Read)

    struct VialBenchArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let compoundId: String?
        let cooldownDays: Int?
    }

    private static func vialBench(_ args: VialBenchArgs) async throws -> VialBenchSnapshot {
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }

        let (customs, _, _, _) = try await mergedSpecs(store: store)
        let lots = try await store.listInventoryLots(compoundId: args.compoundId, activeOnly: false)
        let presets = try await store.listPresets(compoundId: args.compoundId)
        let schedules = try await store.activeSchedules()
        let siteUses = try await store.siteUses(nowEpochSec: args.nowEpochSec)
        let supplyDoses = try await store.supplyHistory(schedules, nowEpochSec: args.nowEpochSec, zone: pkZone).doses

        let lotCards = try lots.map { lot -> VialBenchSnapshot.LotCard in
            let status = try InventoryLotStatus.evaluated(
                lot: lot, presets: presets, schedules: schedules, doses: supplyDoses, nowEpochSec: args.nowEpochSec, zone: pkZone)
            let matchedPreset = lot.presetId.flatMap { pid in presets.first { $0.id == pid } }
            let target = matchedPreset?.doseQuantity
            let targetAmount = target?.amount
            let targetUnit = target?.unit
            let drawMl = target.flatMap { PendingSyringeDraw($0, from: lot)?.milliliters }
            return VialBenchSnapshot.LotCard(
                id: lot.id,
                compoundId: lot.compoundId,
                presetId: lot.presetId,
                label: lot.label,
                mode: lot.mode,
                isActiveDraw: lot.isActiveDraw,
                vialMg: lot.vialMg,
                diluentMl: lot.diluentMl,
                concentrationMgPerMl: status.concentrationMgPerMl,
                targetDoseAmount: targetAmount,
                targetDoseUnit: targetUnit,
                drawMl: drawMl,
                u100UnitsPerDose: status.u100UnitsPerDose,
                initialAmount: lot.initialAmount,
                remainingAmount: lot.remainingAmount,
                unitLabel: lot.unitLabel,
                remainingDoses: status.remainingDoses,
                lowThreshold: lot.lowThreshold,
                isLow: status.isLow,
                expiresAtEpochSec: lot.expiresAtEpochSec,
                expiresAtUtcMs: lot.expiresAtEpochSec.map { $0 * 1_000 },
                isExpired: status.isExpired
            )
        }

        var compoundIds = Set<String>()
        if let cid = args.compoundId, !cid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            compoundIds.insert(GoosePkSampling.resolveSpec(cid, customCompounds: customs)?.id ?? cid)
        } else {
            for sched in schedules where sched.rotateInjectionSites
                || sched.route == .subcutaneous || sched.route == .intramuscular || sched.route == .ivBolus {
                compoundIds.insert(GoosePkSampling.resolveSpec(sched.compoundId, customCompounds: customs)?.id ?? sched.compoundId)
            }
            for lot in lots where lot.mode == .vialReconstitution || lot.mode == .clickPen {
                compoundIds.insert(GoosePkSampling.resolveSpec(lot.compoundId, customCompounds: customs)?.id ?? lot.compoundId)
            }
        }

        let siteRings = compoundIds.sorted().map { cid -> VialBenchSnapshot.SiteRotationRing in
            let spec = GoosePkSampling.resolveSpec(cid, customCompounds: customs)
            let sched = schedules.first {
                (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == cid
            }
            let route = sched?.route ?? spec?.defaultRoute ?? .subcutaneous
            let rotation = InjectionSiteRotationAdvisor.rotationStatus(
                route: route,
                policy: sched?.sitePolicy,
                allowedSites: sched?.allowedSites,
                uses: siteUses,
                nowEpochSec: args.nowEpochSec,
                cooldownDays: args.cooldownDays ?? 7
            )
            return VialBenchSnapshot.SiteRotationRing(compoundId: cid, route: route, status: rotation)
        }

        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let asOf = iso.string(from: Date(timeIntervalSince1970: TimeInterval(args.nowEpochSec)))
        return VialBenchSnapshot(asOfUtcIso: asOf, lots: lotCards, siteRings: siteRings)
    }

    // MARK: - Lazy biohack.bloodworkVault (Pure Read)

    struct BloodworkVaultArgs: Decodable {
        let dbPath: String?
        let whoopDbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct BloodworkVaultResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let panelPayloadsJson: [String]
        let intervals: [BiomarkerIntervalSummary]
        let draws: [BiomarkerDrawPointV4]
    }

    private static func bloodworkVault(_ args: BloodworkVaultArgs) async throws -> BloodworkVaultResponse {
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }

        let (_, _, _, allSpecs) = try await mergedSpecs(store: store)
        let panels = try await store.listBiomarkerPanels()
        let labMarkers = try await readWhoopLabMarkers(whoopDbPath: args.whoopDbPath)
        let merged = BiomarkerBridge.mergeUnitSafe(panels: panels, labMarkers: labMarkers)
        let doses = try await store.listAllDoses()
        let schedules = try await store.activeSchedules()
        let intervals = try BiomarkerBridge.computeIntervalDeltas(
            panels: panels, labMarkers: labMarkers, doses: doses, specs: allSpecs, schedules: schedules, zone: pkZone)
        // Use the same text-only limits and unit-safe comparisons as the native marker library.
        let draws = try await bloodMarkers(.panels(primary: merged, secondary: [])).draws
        return BloodworkVaultResponse(
            journalRevision: try await store.journalRevision(),
            panelPayloadsJson: try merged.map(BiohackJsonCodec.encodePanel),
            intervals: intervals,
            draws: draws
        )
    }

    // MARK: - Catalog Read / Write (rows 1, 2, 43-50)

    struct CatalogReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let compoundId: String?
    }

    private static func catalogRead(_ args: CatalogReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "listStack":
            let rows = try await store.listStack()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeStack)))
        case "listCustomCompounds":
            let rows = try await store.listCustomCompounds()
            // A deleted one is in the list, marked, for the doses that name it.
            let deleted = try await store.deletedCompoundIds()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map {
                try BiohackJsonCodec.encodeListedCompound($0, isDeleted: deleted.contains($0.id))
            }))
        case "listCompoundOverrides":
            let rows = try await store.listCompoundOverrides()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeCompoundOverride)))
        case "getCompoundOverride":
            let cid = args.compoundId ?? ""
            let found = try await store.getCompoundOverride(cid)
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try found.map(BiohackJsonCodec.encodeCompoundOverride)))
        default:
            throw GooseSnapshotError.invalid("catalogRead.op: \(args.op)")
        }
    }

    struct CatalogWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let payloadJson: String?
        /// "upsertStackCompounds": every compound of the stack.
        let payloadsJson: [String]?
        let appliedPayloadJson: String?
        let previousPayloadJson: String?
    }

    private static func catalogWrite(_ args: CatalogWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        var changed = false
        switch args.op {
        case "upsertStackCompound":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.upsertStackCompound(try BiohackJsonCodec.decodeStack(json))
            changed = true
        case "upsertStackCompounds":
            guard let list = args.payloadsJson else { throw GooseSnapshotError.invalid("payloadsJson") }
            try await store.upsertStackCompounds(try list.map(BiohackJsonCodec.decodeStack))
            changed = !list.isEmpty
        case "upsertCustomCompound":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.upsertCustomCompound(try BiohackJsonCodec.decodeCustomCompound(json))
            changed = true
        case "deleteCustomCompound":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deleteCustomCompound(id)
        case "upsertCompoundOverride":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.upsertCompoundOverride(try BiohackJsonCodec.decodeCompoundOverride(json))
            changed = true
        case "restoreCompoundOverride":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            let applied = try args.appliedPayloadJson.map(BiohackJsonCodec.decodeCompoundOverride)
            let previous = try args.previousPayloadJson.map(BiohackJsonCodec.decodeCompoundOverride)
            try await store.restoreCompoundOverride(id, applied: applied, previous: previous)
            changed = true
        case "deleteCompoundOverride":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deleteCompoundOverride(id)
        default:
            throw GooseSnapshotError.invalid("catalogWrite.op: \(args.op)")
        }
        return BoolMutationResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision())
    }

    // MARK: - Doses & Undo Read / Write (rows 3-8, 10-12, 16, 17, 30, 32, 34)

    struct DoseReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let externalRefId: String?
        let prefix: String?
        let limit: Int?
    }

    struct BoolReadResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let value: Bool
    }

    struct CapturedStockResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let inventoryPayloadJson: String?
        let applied: Double?
    }

    private static func doseRead(_ args: DoseReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "originalDose":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            let d = try await store.originalDose(id)
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try d.map(BiohackJsonCodec.encodeDose)))
        case "capturedStock":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            let hit = try await store.capturedStock(id)
            return try encode(CapturedStockResponse(
                journalRevision: rev,
                inventoryPayloadJson: try hit.map { try BiohackJsonCodec.encodeInventory($0.0) },
                applied: hit?.1
            ))
        case "doseRetired":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            return try encode(BoolReadResponse(journalRevision: rev, value: try await store.doseRetired(id)))
        case "getDoseById":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            let d = try await store.getDoseById(id)
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try d.map(BiohackJsonCodec.encodeDose)))
        case "findDoseByExternalRef":
            guard let ref = args.externalRefId else { throw GooseSnapshotError.invalid("externalRefId") }
            let d = try await store.findDoseByExternalRef(ref)
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try d.map(BiohackJsonCodec.encodeDose)))
        case "dosesWithExternalRefPrefix":
            guard let prefix = args.prefix else { throw GooseSnapshotError.invalid("prefix") }
            let rows = try await store.dosesWithExternalRefPrefix(prefix)
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeDose)))
        case "recentDoses":
            let rows = try await store.recentDoses(limit: args.limit ?? 50)
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeDose)))
        default:
            throw GooseSnapshotError.invalid("doseRead.op: \(args.op)")
        }
    }

    struct DoseWindowArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let startEpochSec: Int64
        let endEpochSec: Int64
    }

    private static func doseReadWindow(_ args: DoseWindowArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = try await store.dosesForWindow(startEpochSec: args.startEpochSec, endEpochSec: args.endEpochSec)
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodeDose))
    }

    struct DoseWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let payloadJson: String?
        /// "logDose" and "updateDose": the user's yes to "Was it taken from this vial?" (`DoseRefusal.asksIfTaken`). False from a page that
        /// asks it and has no yes yet. Absent: nobody can be asked, and the dose is stored.
        let takenFromVial: Bool?
        /// "updateDose": the dose's compound, when it is one of the phone's own library that the core does not have. The unit is checked
        /// against it. Nothing of it is stored.
        let customCompounds: [PkCompoundSpec]?
    }

    struct DoseWriteResponse: Encodable {
        let ok: Bool
        let changed: Bool
        let journalRevision: UInt64
        /// "updateDose": how much more the dose takes now than Goose counted in its vial (`StockLotEffect.lotCountedShort`). Absent when
        /// the count held it.
        let lotCountedShort: Double?
        /// "updateDose": true when nobody could say which units measure the compound, so this one was taken at its word. Absent otherwise.
        let unitNotChecked: Bool?
    }

    private static func doseWrite(_ args: DoseWriteArgs) async throws -> DoseWriteResponse {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        var changed = false, countedShort: Double?, notChecked: Bool?
        switch args.op {
        case "logDose":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            changed = try await store.logDoseReturningChanged(try BiohackJsonCodec.decodeDose(json), takenFromVial: args.takenFromVial ?? true)
        case "updateDose":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            let presentKeys: Set<String>?
            if let dict = (try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any] {
                presentKeys = Set(dict.keys)
            } else {
                presentKeys = nil
            }
            let dose = try BiohackJsonCodec.decodeDose(json)
            let known = args.customCompounds ?? []
            countedShort = try await store.updateDose(dose, presentKeys: presentKeys, takenFromVial: args.takenFromVial.map { $0 ? [dose.id] : [] },
                                                      knownCompounds: known)
            let customs = try await store.listCustomCompounds() + known
            notChecked = BiohackStoreValidation.isKnown(dose.compoundId, customCompounds: customs) ? nil : true
            changed = true
        case "deleteDose":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deleteDose(id)
        default:
            throw GooseSnapshotError.invalid("doseWrite.op: \(args.op)")
        }
        return DoseWriteResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision(), lotCountedShort: countedShort,
                                 unitNotChecked: notChecked)
    }

    struct DoseWriteStackArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let recipeName: String
        let recipeSignature: String
        let eventsJson: [String]
    }

    private static func doseWriteStack(_ args: DoseWriteStackArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let recipe = try StackRecipe(name: args.recipeName, signature: args.recipeSignature)
        let events = try args.eventsJson.map(BiohackJsonCodec.decodeDose)
        let inserted = try await store.logDoseStack(recipe, events)
        return BoolMutationResponse(ok: true, changed: inserted, journalRevision: try await store.journalRevision())
    }

    struct DoseUndoArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let id: String
        let operationId: String
        let journalOnly: Bool?
    }

    private static func doseUndo(_ args: DoseUndoArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let removed = try await store.deleteDoseForUndo(args.id, operationId: args.operationId, journalOnly: args.journalOnly ?? false)
        return BoolMutationResponse(ok: true, changed: removed, journalRevision: try await store.journalRevision())
    }

    struct DoseUndoRestoreArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let id: String
        let operationId: String
    }

    private static func doseUndoRestore(_ args: DoseUndoRestoreArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let restored = try await store.restoreDeletedDose(args.id, operationId: args.operationId)
        return BoolMutationResponse(ok: true, changed: restored, journalRevision: try await store.journalRevision())
    }

    // MARK: - Undo

    struct UndoListArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochMs: Int64
    }

    struct UndoListResponse: Encodable {
        let journalRevision: UInt64
        let operations: [UndoableOperation]
    }

    private static func undoList(_ args: UndoListArgs) async throws -> UndoListResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone,
                                          nowEpochSec: floorDivSec(args.nowEpochMs))
        defer { closeBeforeAnswering(store) }
        // The strap's store is another session's, and can be closing. What it has is then not offered, and the doses are.
        var all = try await store.undoable(nowMs: args.nowEpochMs)
        if let nights = ShadowSession.reader?.store {
            let strapNowMs = nights.clockNowMs()
            all += (try? await CanBeUndone.list(strap: nights, journal: nil, zone: known(args.zone).pkZone, nowMs: strapNowMs)) ?? []
        }
        return UndoListResponse(journalRevision: try await store.journalRevision(), operations: CanBeUndone.newestFirst(all))
    }

    struct UndoArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let operationId: String
        let nowEpochMs: Int64
    }

    struct UndoResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        /// `done`, `tooLate`, `notFound` or `changedSince`. With the last, the other three say what is in the way, and when.
        let answer: String
        let kind: String?
        let name: String?
        let atMs: Int64?
    }

    private static func undo(_ args: UndoArgs) async throws -> UndoResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: floorDivSec(args.nowEpochMs))
        defer { closeBeforeAnswering(store) }
        let answer: UndoAnswer
        if args.operationId.hasPrefix(MealRemoval.prefix) {
            // Meals and the doses that went with them: two stores, so their owner puts them back.
            guard let meals = ShadowSession.reader?.store else { throw GooseSnapshotError.invalid("no strap store is open") }
            answer = try await MealDoses.putBack(args.operationId, meals: meals, journal: store, zone: try known(args.zone).pkZone,
                                                 nowMs: args.nowEpochMs)
        } else if CanBeUndone.isOfTheStrap(args.operationId) {
            guard let nights = ShadowSession.reader?.store else { throw GooseSnapshotError.invalid("no strap store is open") }
            answer = try await CanBeUndone.undo(args.operationId, strap: nights, zone: try known(args.zone).pkZone,
                                                nowMs: nights.clockNowMs()).answer
        } else {
            answer = try await store.undo(operationId: args.operationId, nowMs: args.nowEpochMs)
        }
        let wire = words(answer)
        return UndoResponse(journalRevision: try await store.journalRevision(), answer: wire.answer, kind: wire.kind, name: wire.name, atMs: wire.atMs)
    }

    /// What an Undo answers, for `biohack.undo` and `food.takeBack`.
    static func words(_ answer: UndoAnswer) -> (answer: String, kind: String?, name: String?, atMs: Int64?) {
        switch answer {
        case .done: ("done", nil, nil, nil)
        case .tooLate: ("tooLate", nil, nil, nil)
        case .notFound: ("notFound", nil, nil, nil)
        case .changedSince(let kind, let name, let atMs): ("changedSince", kind, name, atMs)
        }
    }

    struct JournalPathArgs: Decodable {
        let dbPath: String
    }

    struct JournalCopiesArgs: Decodable {
        let dbPath: String
        let zone: GooseZoneRecord?
        let nowEpochMs: Int64
    }

    /// Reads the folder beside the journal, so it answers also when the journal cannot be opened. How many entries of the one in use cannot
    /// be read is asked over a connection of its own that cannot write, whether anybody has the journal open or not.
    private static func journalCopies(_ args: JournalCopiesArgs) async throws -> KeptJournals {
        let zone = try known(args.zone).pkZone, nowSec = floorDivSec(args.nowEpochMs)
        let inUse = try? SqliteBiohackStore(readOnlyPath: args.dbPath, zone: zone, clock: { nowSec })
        let leftOut = try? await inUse?.leftOutRows()
        try? await inUse?.close()
        return KeptJournals(try SqliteBiohackStore.journalCopies(beside: args.dbPath), beside: args.dbPath, leftOut: leftOut ?? 0,
                            zone: zone, nowMs: args.nowEpochMs)
    }

    // MARK: - A restore that stopped half way, and a journal that does not open

    /// What the phone found (`RestoreHold.init`). Opens no store.
    struct RestoreHoldArgs: Decodable {
        let backupIsInPlace: Bool
        let hasDataFromBefore: Bool
        let needBytes: Int64?
        let opensWithoutNights: Bool
    }

    struct JournalHoldArgs: Decodable {
        /// What stopped the app before it could ask the core for the journal.
        let cause: String
    }

    /// The hold for a cause that the core did not find itself.
    private static func journalHold(_ args: JournalHoldArgs) async throws -> JournalHold {
        guard let hold = BiohackStoreError.keepingShut(BiohackStoreError.journalNotOpened(args.cause)).hold else {
            throw GooseSnapshotError.invalid("cause")
        }
        return hold
    }

    struct JournalBackupArgs: Decodable {
        let dbPath: String
        /// The backup the user chose, as a file of the app's own.
        let archivePath: String
        let zone: GooseZoneRecord?
        let nowEpochMs: Int64
    }

    private static func journalBackupCheck(_ args: JournalBackupArgs) async throws -> JournalRestoreOffer {
        try await JournalFile.checkBackup(args.archivePath, for: args.dbPath, zone: known(args.zone).pkZone, nowMs: args.nowEpochMs)
    }

    struct JournalCopyArgs: Decodable {
        let dbPath: String
        /// `JournalCopy.path` of the kept journal.
        let copyPath: String
        let zone: GooseZoneRecord?
        let nowEpochMs: Int64
    }

    /// The same question about a journal that Goose kept. The yes and the no are those of a backup.
    private static func journalCopyCheck(_ args: JournalCopyArgs) async throws -> JournalRestoreOffer {
        try await JournalFile.checkCopy(args.copyPath, for: args.dbPath, zone: known(args.zone).pkZone, nowMs: args.nowEpochMs)
    }

    struct JournalRestoreArgs: Decodable {
        let dbPath: String
        let zone: GooseZoneRecord?
        let nowEpochMs: Int64
    }

    /// Android works doses out from meals, so every day that has a meal goes with the journal (`JournalFile.restoreChecked`).
    private static func journalRestore(_ args: JournalRestoreArgs) async throws -> JournalRestoreDone {
        guard let meals = try? await ShadowSession.storeAndPath?.store.foodLogEntries(from: "0001-01-01", to: "9999-12-31") else {
            throw JournalRestoreRefusal.mealsNotRead
        }
        // The step failed. That says nothing about the file, so there is no hold.
        if let error = liveStoreCache.release(path: args.dbPath).error { throw error }
        return try await JournalFile.restoreChecked(args.dbPath, mealDays: meals.map(\.day), zone: known(args.zone).pkZone,
                                                    nowMs: args.nowEpochMs)
    }

    struct JournalStepDone: Encodable { let ok: Bool }

    private static func journalRestoreCancel(_ args: JournalPathArgs) async throws -> JournalStepDone {
        try JournalFile.discardChecked(args.dbPath)
        return JournalStepDone(ok: true)
    }

    /// Before a restore that replaces the meals and leaves the journal: the next start works out from the new ones what meals give.
    private static func forgetMealDoses(_ args: JournalPathArgs) throws -> JournalStepDone {
        if let error = liveStoreCache.release(path: args.dbPath).error { throw error }
        try SqliteBiohackStore.forgetMealDoses(inJournalAt: args.dbPath)
        return JournalStepDone(ok: true)
    }

    // MARK: - Recoveries Read / Write (rows 13-15)

    struct RecoveriesResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let entries: [String: String]
    }

    private static func recoveryRead(_ args: BaseReadArgs) async throws -> RecoveriesResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return RecoveriesResponse(journalRevision: try await store.journalRevision(), entries: try await store.recoveries())
    }

    struct RecoveryWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String
        let payload: String?
    }

    private static func recoveryWrite(_ args: RecoveryWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let revBefore = try await store.journalRevision()
        switch args.op {
        case "saveRecovery":
            guard let payload = args.payload else { throw GooseSnapshotError.invalid("payload") }
            try await store.saveRecovery(args.id, payload: payload)
        case "deleteRecovery":
            try await store.deleteRecovery(args.id)
        default:
            throw GooseSnapshotError.invalid("recoveryWrite.op: \(args.op)")
        }
        let revAfter = try await store.journalRevision()
        return BoolMutationResponse(ok: true, changed: revAfter != revBefore, journalRevision: revAfter)
    }

    struct JournalImageArgs: Decodable {
        /// A copy of the journal that nobody writes to, as an export puts it in its folder. Never the journal itself.
        let path: String
    }

    struct UnfinishedMealWriteResponse: Encodable {
        /// A change of a meal is half done in that copy, so no backup may be made of it.
        let unfinished: Bool
    }

    /// The question of every export, before it makes an archive (`PendingFoodWrite.blocksExport`). It answers also while the strap's
    /// store is latched. A copy that cannot be read is an error and never "nothing is under way".
    private static func unfinishedMealWrite(_ args: JournalImageArgs) throws -> UnfinishedMealWriteResponse {
        UnfinishedMealWriteResponse(unfinished: try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: args.path))
    }

    // MARK: - Food Dose Sync Read / Write (rows 18-22)

    struct FoodSyncReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let externalRefId: String?
    }

    private static func foodDoseSyncRead(_ args: FoodSyncReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "isExternalRefSuppressed":
            guard let ref = args.externalRefId else { throw GooseSnapshotError.invalid("externalRefId") }
            return try encode(BoolReadResponse(journalRevision: rev, value: try await store.isExternalRefSuppressed(ref)))
        case "listFoodSuppressions":
            let rows = try await store.listFoodSuppressions()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeFoodSuppression)))
        default:
            throw GooseSnapshotError.invalid("foodDoseSync.read.op: \(args.op)")
        }
    }

    struct FoodSyncWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let externalRefId: String?
        let reason: String?
        let suppressedAtEpochSec: Int64?
    }

    struct FoodSyncWriteResponse: Encodable, ExplicitNullEncoding {
        let status: String
        let count: Int
        let journalRevision: UInt64
    }

    private static func foodDoseSyncWrite(_ args: FoodSyncWriteArgs) async throws -> FoodSyncWriteResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        switch args.op {
        case "suppressExternalRef":
            guard let ref = args.externalRefId, let reason = args.reason else {
                throw GooseSnapshotError.invalid("externalRefId/reason")
            }
            try await store.suppressExternalRef(ref, reason: reason, suppressedAtEpochSec: args.suppressedAtEpochSec)
            return FoodSyncWriteResponse(status: "SUPPRESSED", count: 1, journalRevision: try await store.journalRevision())
        case "unsuppressExternalRef":
            guard let ref = args.externalRefId else { throw GooseSnapshotError.invalid("externalRefId") }
            let removed = try await store.unsuppressExternalRef(ref, reason: args.reason)
            return FoodSyncWriteResponse(status: removed ? "UNSUPPRESSED" : "NOT_FOUND", count: removed ? 1 : 0,
                                         journalRevision: try await store.journalRevision())
        default:
            throw GooseSnapshotError.invalid("foodDoseSync.op: \(args.op)")
        }
    }

    // MARK: - Dose Notes Read / Write (rows 26-29)

    struct NoteReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let doseId: String?
    }

    private static func noteRead(_ args: NoteReadArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows: [DoseSessionNote]
        switch args.op {
        case "getDoseNotes":
            guard let doseId = args.doseId else { throw GooseSnapshotError.invalid("doseId") }
            rows = try await store.getDoseNotes(doseId)
        case "listAllDoseNotes":
            rows = try await store.listAllDoseNotes()
        default:
            throw GooseSnapshotError.invalid("noteRead.op: \(args.op)")
        }
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodeDoseNote))
    }

    struct NoteWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let noteId: String?
        let payloadJson: String?
    }

    private static func noteWrite(_ args: NoteWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        var changed = false
        switch args.op {
        case "insertDoseNote":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.insertDoseNote(try BiohackJsonCodec.decodeDoseNote(json))
            changed = true
        case "deleteDoseNote":
            guard let id = args.noteId else { throw GooseSnapshotError.invalid("noteId") }
            changed = try await store.deleteDoseNote(id)
        default:
            throw GooseSnapshotError.invalid("noteWrite.op: \(args.op)")
        }
        return BoolMutationResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision())
    }

    // MARK: - Schedules Read / Write (rows 35, 36, 42)

    private static func scheduleRead(_ args: FilteredListArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = (args.activeOnly == true) ? try await store.activeSchedules() : try await store.listSchedules()
        // One from an older build, made nobody knows where, says `firstDayNotKnown`.
        let notKnown = try await store.firstDaysNotKnown()
        return PayloadsResponse(journalRevision: try await store.journalRevision(), payloadsJson: try rows.map {
            try BiohackJsonCodec.encodeListedSchedule($0, firstDayNotKnown: notKnown.contains($0.id))
        })
    }

    struct ScheduleWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let payloadJson: String?
    }

    private static func scheduleWrite(_ args: ScheduleWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        var changed = false
        switch args.op {
        case "upsertSchedule":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            let form = try BiohackJsonCodec.decodeScheduleFromForm(json)
            try await store.upsertSchedule(form.schedule, unsaid: form.unsaid)
            changed = true
        case "deleteSchedule":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deleteSchedule(id)
        default:
            throw GooseSnapshotError.invalid("scheduleWrite.op: \(args.op)")
        }
        return BoolMutationResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision())
    }

    // MARK: - Programs Read / Write (rows 37-39)

    private static func programRead(_ args: FilteredListArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = try await store.listPrograms(activeOnly: args.activeOnly ?? false)
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodeProgram))
    }

    struct ProgramWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let programJson: String?
        let stackRecipeJson: String?
        let schedulesJson: [String]?
        let trialJson: String?
        /// For `saveProgramDraft`: the fields of `ProgramDraft`. What is absent the form does not show, and it stays as it is.
        let programId: String?
        let title: String?
        let active: Bool?
        let notes: String?
        let timezoneId: String?
        let removedScheduleIds: [String]?
    }

    struct ProgramBundleResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let programJson: String
        let stackRecipeJson: String?
        let schedulesJson: [String]
        let trialJson: String?
    }

    struct ProgramDraftResponse: Encodable, ExplicitNullEncoding {
        let journalRevision: UInt64
        let programJson: String
        let schedulesJson: [String]
        /// The ids of the program's other doses, which were not sent and are still in it.
        let untouched: [String]
    }

    private static func programWrite(_ args: ProgramWriteArgs) async throws -> String {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        switch args.op {
        case "upsertProgram":
            guard let json = args.programJson else { throw GooseSnapshotError.invalid("programJson") }
            try await store.saveProgram(try BiohackJsonCodec.decodeProgram(json))
            return try encode(BoolMutationResponse(ok: true, changed: true, journalRevision: try await store.journalRevision()))
        case "saveProgramBundle":
            guard let json = args.programJson else { throw GooseSnapshotError.invalid("programJson") }
            let program = try BiohackJsonCodec.decodeProgram(json)
            let recipe = try args.stackRecipeJson.map(BiohackJsonCodec.decodeStackRecipe)
            let (schedules, unsaid) = try formSchedules(args)
            let trial = try args.trialJson.map(BiohackJsonCodec.decodeTrial)
            let res = try await store.saveProgramBundle(program, stackRecipe: recipe, schedules: schedules, trial: trial, unsaid: unsaid)
            return try encode(ProgramBundleResponse(
                journalRevision: try await store.journalRevision(),
                programJson: try BiohackJsonCodec.encodeProgram(res.program),
                stackRecipeJson: try res.stackRecipe.map(BiohackJsonCodec.encodeStackRecipe),
                schedulesJson: try res.schedules.map(BiohackJsonCodec.encodeSchedule),
                trialJson: try res.trial.map(BiohackJsonCodec.encodeTrial)
            ))
        case "saveProgramDraft":
            guard let programId = args.programId else { throw GooseSnapshotError.invalid("programId") }
            // The days of the program are read in the first, and the second is stored with it.
            guard args.zone != nil else { throw GooseSnapshotError.invalid("zone") }
            guard let timezoneId = args.timezoneId else { throw GooseSnapshotError.invalid("timezoneId") }
            let (schedules, unsaid) = try formSchedules(args)
            let res = try await store.saveProgramBundle(ProgramDraft(
                programId: programId, title: args.title, active: args.active, notes: args.notes, zoneId: timezoneId, schedules: schedules,
                unsaid: unsaid, removedScheduleIds: args.removedScheduleIds ?? [],
                stackRecipe: try args.stackRecipeJson.map(BiohackJsonCodec.decodeStackRecipe),
                trial: try args.trialJson.map(BiohackJsonCodec.decodeTrial)))
            return try encode(ProgramDraftResponse(
                journalRevision: try await store.journalRevision(), programJson: try BiohackJsonCodec.encodeProgram(res.program),
                schedulesJson: try res.schedules.map(BiohackJsonCodec.encodeSchedule), untouched: res.untouched))
        case "setProgramActive":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            guard let active = args.active else { throw GooseSnapshotError.invalid("active") }
            let changed = try await store.setProgramActive(id, active)
            return try encode(BoolMutationResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision()))
        case "endProgram":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            // No dose of it after now, its record kept, and one Undo for the whole end.
            let ended = try await store.endProgram(id, nowEpochSec: args.nowEpochSec, zone: known(args.zone).pkZone)
            return try encode(BoolMutationResponse(ok: true, changed: ended, journalRevision: try await store.journalRevision()))
        case "deleteProgram":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            let removed = try await store.deleteProgram(id)
            return try encode(BoolMutationResponse(ok: true, changed: removed, journalRevision: try await store.journalRevision()))
        default:
            throw GooseSnapshotError.invalid("programWrite.op: \(args.op)")
        }
    }

    private static func formSchedules(_ args: ProgramWriteArgs) throws -> ([DoseSchedule], [String: Set<ScheduleField>]) {
        let forms = try (args.schedulesJson ?? []).map(BiohackJsonCodec.decodeScheduleFromForm)
        return (forms.map(\.schedule), Dictionary(forms.map { ($0.schedule.id, $0.unsaid) }, uniquingKeysWith: { first, _ in first }))
    }

    // MARK: - Custom Behaviours Read (row 40)

    private static func behaviourRead(_ args: FilteredListArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = try await store.listCustomBehaviours(activeOnly: args.activeOnly ?? false)
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodeCustomBehaviour))
    }

    // MARK: - Supply Read / Write: Presets, Inventory & v6 Lots (rows 51-57)

    struct SupplyReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let compoundId: String?
        let id: String?
        let activeOnly: Bool?
    }

    struct PresetDoseResponse: Encodable {
        let journalRevision: UInt64
        /// Both absent when the preset does not say: two capsules of nobody knows what have no amount. The form then stays blank.
        let amount: Double?
        let unit: DoseUnit?
    }

    private static func supplyRead(_ args: SupplyReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "listPresets":
            let rows = try await store.listPresets(compoundId: args.compoundId)
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodePreset)))
        case "presetDose":
            // What one use of the preset is, for a form to fill in (`PkPreset.doseQuantity`).
            guard let preset = try await store.listPresets(compoundId: nil).first(where: { $0.id == args.id }) else {
                throw GooseSnapshotError.invalid("id")
            }
            let compound = GoosePkSampling.resolveSpec(preset.compoundId, customCompounds: try await store.listCustomCompounds())
            let dose = preset.doseQuantity.flatMap { compound?.units().contains($0.unit) == false ? nil : $0 }
            return try encode(PresetDoseResponse(journalRevision: rev, amount: dose?.amount, unit: dose?.unit))
        case "listInventory":
            // Each count and each vial comes with its `note` where Goose cannot be sure of the number (`SupplyNote`).
            let rows = try await store.listInventory(), notes = try await store.supplyNotes()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map {
                try BiohackJsonCodec.encodeListed(try BiohackJsonCodec.encodeInventory($0), note: notes.compound($0.compoundId))
            }))
        case "getInventory":
            let cid = args.compoundId ?? ""
            let item = try await store.getInventory(cid), notes = try await store.supplyNotes()
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try item.map {
                try BiohackJsonCodec.encodeListed(try BiohackJsonCodec.encodeInventory($0), note: notes.compound($0.compoundId))
            }))
        case "listInventoryLots":
            let rows = try await store.listInventoryLots(compoundId: args.compoundId, activeOnly: args.activeOnly ?? false)
            let notes = try await store.supplyNotes()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map {
                try BiohackJsonCodec.encodeListed(try BiohackJsonCodec.encodeInventoryLot($0), note: notes.vials[$0.id])
            }))
        case "getInventoryLot":
            let lid = args.id ?? ""
            let lot = try await store.getInventoryLot(lid), notes = try await store.supplyNotes()
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try lot.map {
                try BiohackJsonCodec.encodeListed(try BiohackJsonCodec.encodeInventoryLot($0), note: notes.vials[$0.id])
            }))
        default:
            throw GooseSnapshotError.invalid("supplyRead.op: \(args.op)")
        }
    }

    struct SupplyWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let id: String?
        let compoundId: String?
        let payloadJson: String?
    }

    private static func supplyWrite(_ args: SupplyWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        var changed = false
        switch args.op {
        case "upsertPreset":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            guard try BiohackJsonCodec.presetHasUnit(json) else { throw GooseSnapshotError.invalid("a preset with no unit") }
            try await store.upsertPreset(try BiohackJsonCodec.decodePreset(json))
            changed = true
        case "deletePreset":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deletePreset(id)
        case "upsertInventory":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.upsertInventory(try BiohackJsonCodec.decodeInventory(json))
            changed = true
        case "deleteInventory":
            guard let cid = args.compoundId ?? args.id else { throw GooseSnapshotError.invalid("compoundId") }
            changed = try await store.deleteInventory(cid)
        case "saveInventoryLot":
            guard let json = args.payloadJson else { throw GooseSnapshotError.invalid("payloadJson") }
            try await store.saveInventoryLot(try BiohackJsonCodec.decodeInventoryLot(json))
            changed = true
        case "deleteInventoryLot":
            guard let id = args.id else { throw GooseSnapshotError.invalid("id") }
            changed = try await store.deleteInventoryLot(id)
        default:
            throw GooseSnapshotError.invalid("supplyWrite.op: \(args.op)")
        }
        return BoolMutationResponse(ok: true, changed: changed, journalRevision: try await store.journalRevision())
    }

    // MARK: - Trials & Evidence Read / Write (rows 58-62)

    struct TrialReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
    }

    private static func trialRead(_ args: TrialReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "listTrials":
            let rows = try await store.listTrials()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeTrial)))
        case "activeTrial":
            let trial = try await store.activeTrial()
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try trial.map(BiohackJsonCodec.encodeTrial)))
        case "listEvidence":
            let rows = try await store.listEvidence()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeEvidence)))
        default:
            throw GooseSnapshotError.invalid("trialRead.op: \(args.op)")
        }
    }

    struct TrialWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let payloadJson: String
        let expectedRevision: UInt64?
        let expectedActiveTrialId: String?
    }

    private static func trialWrite(_ args: TrialWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        switch args.op {
        case "activateTrial", "updateTrial":
            guard let revision = args.expectedRevision else { throw GooseSnapshotError.invalid("expectedRevision") }
            let change: SqliteBiohackStore.TrialChange = args.op == "activateTrial"
                ? .insert(replacing: args.expectedActiveTrialId) : .update
            let committed = try await store.commitTrial(
                try BiohackJsonCodec.decodeTrial(args.payloadJson), change: change,
                expectedRevision: revision, nowSec: args.nowEpochSec)
            return BoolMutationResponse(ok: true, changed: true, journalRevision: committed)
        case "saveTrial":
            try await store.saveTrial(try BiohackJsonCodec.decodeTrial(args.payloadJson))
        case "saveEvidence":
            try await store.saveEvidence(try BiohackJsonCodec.decodeEvidence(args.payloadJson))
        default:
            throw GooseSnapshotError.invalid("trialWrite.op: \(args.op)")
        }
        return BoolMutationResponse(ok: true, changed: true, journalRevision: try await store.journalRevision())
    }

    // MARK: - Metabolic Logs (rows 63-65)

    struct MetabolicReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let op: String
        let date: String?
    }

    private static func metabolicRead(_ args: MetabolicReadArgs) async throws -> String {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rev = try await store.journalRevision()
        switch args.op {
        case "metabolicLog":
            guard let date = args.date else { throw GooseSnapshotError.invalid("date") }
            let row = try await store.metabolicLog(date)
            return try encode(SinglePayloadResponse(journalRevision: rev, payloadJson: try row.map(BiohackJsonCodec.encodeMetabolic)))
        case "listMetabolicLogs":
            let rows = try await store.listMetabolicLogs()
            return try encode(PayloadsResponse(journalRevision: rev, payloadsJson: try rows.map(BiohackJsonCodec.encodeMetabolic)))
        default:
            throw GooseSnapshotError.invalid("metabolicRead.op: \(args.op)")
        }
    }

    private static func metabolicWrite(_ args: PayloadWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        try await store.saveMetabolicLog(try BiohackJsonCodec.decodeMetabolic(args.payloadJson))
        return BoolMutationResponse(ok: true, changed: true, journalRevision: try await store.journalRevision())
    }

    // MARK: - Sailing Archive Compat (rows 66-67)

    private static func archiveRead(_ args: BaseReadArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = try await store.listSailingSessions()
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodeSailing))
    }

    private static func archiveWrite(_ args: PayloadWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        try await store.saveSailingSession(try BiohackJsonCodec.decodeSailing(args.payloadJson))
        return BoolMutationResponse(ok: true, changed: true, journalRevision: try await store.journalRevision())
    }

    // MARK: - Biomarker Panels (rows 68-69)

    private static func biomarkerRead(_ args: BaseReadArgs) async throws -> PayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let rows = try await store.listBiomarkerPanels()
        return PayloadsResponse(journalRevision: try await store.journalRevision(),
                                payloadsJson: try rows.map(BiohackJsonCodec.encodePanel))
    }

    private static func biomarkerWrite(_ args: PayloadWriteArgs) async throws -> BoolMutationResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        try await store.saveBiomarkerPanel(try BiohackJsonCodec.decodePanel(args.payloadJson))
        return BoolMutationResponse(ok: true, changed: true, journalRevision: try await store.journalRevision())
    }

    // MARK: - Shared Encoder

    private static func encode<T: Encodable>(_ value: T) throws -> String {
        String(decoding: try CoreGoose.encoder.encode(value), as: UTF8.self)
    }
}
