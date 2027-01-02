import Foundation
import GooseAppState
import GooseBiohack

// Wave A1 typed `biohack.*` RPC bridge completing the 78-method Android cutover contract,
// lazy biological-day curve reads, paged journal reads with composite `(storeGeneration, journalRevision)`
// snapshot tokens, millisecond-authoritative Undo, and migration-free checkpoint snapshots.

extension CoreBiohack {
    static func runV3Op(_ op: String, _ argsJSON: String) async -> String? {
        switch op {
        case "biohack.channelCurveForBiologicalDay":
            return await decodeAndRun(argsJSON) { (input: ChannelCurveForDayArgs) in
                try await channelCurveForBiologicalDay(input)
            }
        case "biohack.doseDetailPaged":
            return await decodeAndRun(argsJSON) { (input: DoseDetailPagedArgs) in
                try await doseDetailPaged(input)
            }
        case "biohack.deleteDosesByIds":
            return await decodeAndRun(argsJSON) { (input: DeleteDosesByIdsArgs) in
                try await deleteDosesByIds(input)
            }
        case "biohack.confirmScheduledStack":
            return await decodeAndRun(argsJSON) { (input: ConfirmScheduledStackArgs) in
                try await confirmScheduledStack(input)
            }
        case "biohack.takeDue":
            return await decodeAndRun(argsJSON) { (input: TakeDueArgs) in
                try await takeDue(input)
            }
        case "biohack.mealDoses":
            return await decodeAndRun(argsJSON) { (input: MealDosesArgs) in
                try await mealDoses(input)
            }
        case "biohack.usableLots":
            return await decodeAndRun(argsJSON) { (input: UsableLotsArgs) in
                try await usableLots(input)
            }
        case "biohack.daySlots":
            return await decodeAndRun(argsJSON) { (input: DaySlotsArgs) in
                try await daySlots(input)
            }
        case "biohack.slotsFilledBy":
            return await decodeAndRun(argsJSON) { (input: SlotsFilledByArgs) in
                try await slotsFilledBy(input)
            }
        case "biohack.recipeDoses":
            return await decodeAndRun(argsJSON) { (input: RecipeDosesArgs) in
                try await recipeDoses(input)
            }
        case "biohack.stackShortfalls":
            return await decodeAndRun(argsJSON) { (input: StackShortfallsArgs) in
                try await stackShortfalls(input)
            }
        case "biohack.doseHabit":
            return await decodeAndRun(argsJSON) { (input: DoseHabitArgs) in
                try await doseHabit(input)
            }
        case "biohack.doseUnits":
            return await decodeAndRun(argsJSON) { (input: DoseUnitsArgs) in
                try await doseUnits(input)
            }
        case "biohack.addCompound":
            return await decodeAndRun(argsJSON) { (input: AddCompoundArgs) in
                try await addCompound(input)
            }
        case "biohack.doseVial":
            return await decodeAndRun(argsJSON) { (input: DoseVialArgs) in
                try await doseVial(input)
            }
        case "biohack.answerNearDose":
            return await decodeAndRun(argsJSON) { (input: AnswerNearDoseArgs) in
                try await answerNearDose(input)
            }
        case "biohack.snooze":
            return await decodeAndRun(argsJSON) { (input: SnoozeArgs) in
                try await snooze(input)
            }
        case "biohack.takeOverSnoozes":
            return await decodeAndRun(argsJSON) { (input: TakeOverSnoozesArgs) in
                try await takeOverSnoozes(input)
            }
        case "biohack.commitDoseStack":
            return await decodeAndRun(argsJSON) { (input: CommitDoseStackArgs) in
                try await commitDoseStack(input)
            }
        case "biohack.replaceCustomBehaviours":
            return await decodeAndRun(argsJSON) { (input: ReplaceCustomBehavioursArgs) in
                try await replaceCustomBehaviours(input)
            }
        case "biohack.hasPendingRecovery":
            return await decodeAndRun(argsJSON) { (input: HasPendingRecoveryArgs) in
                try hasPendingRecovery(input)
            }
        case "biohack.programHorizonDraftPreview":
            return await decodeAndRun(argsJSON) { (input: ProgramHorizonDraftPreviewArgs) in
                try programHorizonDraftPreview(input)
            }
        case "biohack.backupSnapshot":
            return await decodeAndRun(argsJSON) { (input: BackupSnapshotArgs) in
                try backupSnapshot(input)
            }
        case "biohack.siteRotation":
            return await decodeAndRun(argsJSON) { (input: SiteRotationArgs) in
                try await siteRotation(input)
            }
        case "biohack.vaultExport":
            return await decodeAndRun(argsJSON) { (input: VaultExportArgs) in
                try await vaultExport(input)
            }
        case "biohack.vaultOffer":
            return await decodeAndRun(argsJSON) { (input: VaultOfferArgs) in
                try VaultOffer(input.vaultJson, zone: known(input.zone).pkZone, nowMs: input.nowMs)
            }
        case "biohack.vaultImport":
            return await decodeAndRun(argsJSON) { (input: VaultImportArgs) in
                try await vaultImport(input)
            }
        case "biohack.maintenance":
            return await decodeAndRun(argsJSON) { (input: MaintenanceArgs) in
                try await runMaintenance(input)
            }
        case "biohack.clearStore":
            return await decodeAndRun(argsJSON) { (input: ClearStoreArgs) in
                try await clearStore(input)
            }
        case "biohack.twinRead":
            return await decodeAndRun(argsJSON) { (input: TwinReadArgs) in
                try await twinRead(input)
            }
        case "biohack.twinWrite":
            return await decodeAndRun(argsJSON) { (input: TwinWriteArgs) in
                try await twinWrite(input)
            }
        case "biohack.listAllDoses":
            return await decodeAndRun(argsJSON) { (input: PagedDosesArgs) in
                try await listAllDosesPaged(input)
            }
        case "biohack.doseExportPayloads":
            return await decodeAndRun(argsJSON) { (input: PagedDosesArgs) in
                try await doseExportPayloadsPaged(input)
            }
        case CoreV4OpName.biohackEnsureSchema:
            return await decodeAndRun(argsJSON) { (input: EnsureSchemaArgs) in
                try await ensureSchema(input)
            }
        case CoreV4OpName.biohackOpenReceipts:
            return await decodeAndRun(argsJSON) { (input: OpenReceiptsArgs) in
                try await openReceipts(input)
            }
        case CoreV4OpName.biohackCommitDose:
            return await decodeAndRun(argsJSON) { (input: CommitDoseArgs) in
                try await commitDose(input)
            }
        default:
            return await runCrudOp(op, argsJSON)
        }
    }

    // MARK: - Helper: Zone & Fence Verification

    private static func verifyJournalToken(expected: JournalFenceToken?, actual: JournalFenceToken) throws {
        if let expected {
            try expected.verify(matches: actual)
        }
    }

    // MARK: - biohack.channelCurveForBiologicalDay (Pure Read)

    struct ChannelCurveForDayArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let zoneId: String?
        let compoundId: String
        let logicalDayIso: String
        let nowEpochSec: Int64
        let mealEpochsSec: [Int64]?
        let bodyWeightKg: Double?
        let bodySex: String?
    }

    struct ChannelCurveForDayResponse: Encodable {
        let compoundId: String
        let logicalDayIso: String
        let windowStartEpochSec: Int64
        let windowEndEpochSec: Int64
        let sampleCount: Int
        let displayUnitLabel: String
        /// These three are absent, and the samples empty, when nobody can give a level: the compound has no curve, or it was taken and
        /// no dose of it can be used.
        let peakInHistoryCanonical: Double?
        let dayPeakCanonical: Double?
        let currentAtNowCanonical: Double?
        /// The doses that still reach into the day and are in no level here.
        let dosesLeftOut: DosesLeftOut?
        let onBoard: Bool
        let normalizedSamples: Float32Samples
        let rawCanonicalSamples: Float32Samples
        /// `Assumes 75 kg`, beside a level of alcohol. Absent when the weight was given.
        let weightAssumed: String?
    }

    private static func channelCurveForBiologicalDay(_ args: ChannelCurveForDayArgs) async throws -> ChannelCurveForDayResponse {
        guard let day = PkLocalDate(iso: args.logicalDayIso) else {
            throw GooseSnapshotError.invalid("logicalDayIso")
        }
        let pkZone = try knownZone(args.zone, id: args.zoneId)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }

        let (customs, _, overridesMap, _) = try await mergedSpecs(store: store)
        let overrideRecords = overridesMap.map {
            GooseCompoundOverrideRecord(compoundId: $0.key, overrideHalfLifeHours: $0.value)
        }
        let resolvedOverrides = try overrideRecords.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours)
        }
        guard let spec = GoosePkSampling.resolveSpec(
            args.compoundId, customCompounds: customs, compoundOverrides: resolvedOverrides
        ) else {
            throw GooseSnapshotError.invalid("compoundId")
        }

        let bounds = DoseDueSlots.logicalDayWindow(day, zone: pkZone)
        let lookback = GoosePkSampling.lookbackStart(spec, windowStart: bounds.start)
        let rawDoses = try await store.dosesForWindow(startEpochSec: lookback, endEpochSec: bounds.end)
        let taken = try rawDoses.filter {
            (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == spec.id
        }.map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }
        let (matchedInputs, leftOut) = spec.usable(taken)
        let solvableInputs = matchedInputs.filter { spec.canSolve($0) }
        let isKnown = GoosePkSampling.isDrawn(spec) && (!solvableInputs.isEmpty || (taken.isEmpty && leftOut == nil))

        let meals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec, lookbackStart: lookback, windowEnd: bounds.end)
        let body = PkBodyContext.resolved(weightKg: args.bodyWeightKg, sex: args.bodySex)
        let epochs = isKnown ? GoosePkSampling.sampleEpochs(start: bounds.start, span: bounds.end - bounds.start) : []
        let raw = solvableInputs.isEmpty
            ? [Double](repeating: 0.0, count: epochs.count)
            : try GoosePkSampling.levels(spec, solvableInputs, at: epochs, meals: meals, bodyContext: body).central

        let dayPeak = raw.max() ?? 0.0
        let historyPeak = solvableInputs.isEmpty
            ? 0.0
            : try GoosePkSampling.historyPeak(
                spec, solvableInputs.filter { $0.takenAtEpochSec <= bounds.end },
                start: bounds.start - 8 * GoosePkSampling.daySeconds,
                end: bounds.end, meals: meals, bodyContext: body)
        let peak = historyPeak > 0 ? historyPeak : dayPeak
        let denom = max(peak, 1e-12)
        let pastAtNow = solvableInputs.filter { $0.takenAtEpochSec <= args.nowEpochSec }
        let current = pastAtNow.isEmpty
            ? 0.0
            : (try GoosePkSampling.levels(spec, pastAtNow, at: [args.nowEpochSec], meals: meals, bodyContext: body).central.first ?? 0.0)
        let onBoard = try GooseOnBoard.at(args.nowEpochSec, doses: taken, meals: meals, zone: pkZone, customCompounds: customs,
                                          compoundOverrides: resolvedOverrides, bodyContext: body).compoundIds.contains(spec.id)

        return ChannelCurveForDayResponse(
            compoundId: spec.id,
            logicalDayIso: day.description,
            windowStartEpochSec: bounds.start,
            windowEndEpochSec: bounds.end,
            sampleCount: epochs.count,
            displayUnitLabel: GoosePkSampling.displayUnitLabel(spec),
            peakInHistoryCanonical: isKnown ? peak : nil,
            dayPeakCanonical: isKnown ? dayPeak : nil,
            currentAtNowCanonical: isKnown ? current : nil,
            dosesLeftOut: leftOut,
            onBoard: onBoard,
            normalizedSamples: Float32Samples(raw.map { Float(min(max($0 / denom, 0.0), 1.5)) }),
            rawCanonicalSamples: Float32Samples(raw.map(Float.init)),
            weightAssumed: body.weightAssumed(for: [spec])
        )
    }

    // MARK: - biohack.doseDetailPaged (Pure Read, Fence-Checked)

    struct DoseDetailPagedArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let compoundId: String
        let nowEpochSec: Int64
        let startDayIso: String?
        let outcomes: [DoseDetailInputs.Outcome]?
        let behaviours: [DoseDetailInputs.Behaviour]?
        let sleepCovariateKey: String?
        let cursor: Int?
        let limit: Int?
        let expectedFenceToken: JournalFenceToken?
        let storeGeneration: UInt64?
        let journalRevision: UInt64?
    }

    struct DoseDetailPagedResponse: Encodable, ExplicitNullEncoding {
        let fenceToken: JournalFenceToken
        let totalHistoryCount: Int
        let cursor: Int
        let nextCursor: Int?
        let history: [DoseHistoryRow]
        let analysis: DoseDetailSnapshotV4?
        let siteRotation: SiteRotationStatus
    }

    private static func doseDetailPaged(_ args: DoseDetailPagedArgs) async throws -> DoseDetailPagedResponse {
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }

        let currentToken = JournalFenceToken(
            storeGeneration: args.storeGeneration ?? args.expectedFenceToken?.storeGeneration ?? 0,
            journalRevision: try await store.journalRevision())
        if let cursor = args.cursor, cursor > 0 {
            try verifyJournalToken(expected: args.expectedFenceToken, actual: currentToken)
        }

        let (customs, _, overridesMap, _) = try await mergedSpecs(store: store)
        let spec = GoosePkSampling.resolveSpec(args.compoundId, customCompounds: customs)
        let canonicalId = spec?.id ?? args.compoundId

        let allDoses = try await store.listAllDoses()
        let matched = allDoses.filter {
            (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == canonicalId
        }.sorted { ($0.takenAtEpochSec, $0.id) > ($1.takenAtEpochSec, $1.id) }

        let pageSize = min(max(1, args.limit ?? 50), 50)
        let offset = max(0, args.cursor ?? 0)
        let page = Array(matched.dropFirst(offset).prefix(pageSize))
        let nextCursor = (offset + page.count < matched.count) ? (offset + page.count) : nil

        let notesByDose = Dictionary(grouping: try await store.listAllDoseNotes(), by: \.doseId)
        let rows = page.map { d in
            DoseHistoryRow(
                id: d.id, takenAtEpochSec: d.takenAtEpochSec, doseAmount: d.doseAmount,
                doseUnit: d.doseUnit, doseMg: d.doseMg, route: d.recordedRoute, formulation: d.formulation,
                fedState: d.fedState, doseUnknown: d.doseUnknown, note: d.note,
                injectionSite: d.injectionSite, programId: d.programId, lotId: d.lotId,
                presetId: d.presetId,
                sessionNotes: (notesByDose[d.id] ?? []).map {
                    SessionNoteWire(id: $0.id, recordedAtEpochSec: $0.recordedAtEpochSec, text: $0.text)
                }
            )
        }

        let analysis: DoseDetailSnapshotV4?
        if let startIso = args.startDayIso, let outcomes = args.outcomes, !outcomes.isEmpty {
            let startDate = PkLocalDate(iso: startIso) ?? DoseDueSlots.logicalDay(nowSec: args.nowEpochSec, zone: pkZone)
            let count = outcomes.map(\.values.count).max() ?? 0
            let doseTaken = CoreBiohack.doseTaken(matched, startDate: startDate, count: count, outcomes: outcomes, zone: pkZone)
            var inputs = DoseDetailInputs(
                compoundId: canonicalId, startDayIso: startDate.description, doseTaken: doseTaken,
                outcomes: outcomes, behaviours: args.behaviours ?? [],
                sleepCovariateKey: args.sleepCovariateKey, customCompounds: customs,
                siteHistory: matched.compactMap(\.injectionSite))
            // Android refuses a key it does not know in this answer. So days that cannot be read are an error of it all.
            if let reader = ShadowSession.reader {
                let (from, to) = inputs.stretch
                inputs.daysLeftOut = try await CoreRead.daysLeftOut(from: from, to: to, reader: reader).sorted()
            }
            analysis = try DoseDetailSnapshotV4.build(
                inputs,
                fenceToken: currentToken,
                nextCursor: nextCursor.map(String.init)
            )
        } else {
            analysis = nil
        }

        let scheduleForCompound = try await store.activeSchedules().first {
            (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == canonicalId
        }
        let rotation = InjectionSiteRotationAdvisor.rotationStatus(
            route: spec?.defaultRoute ?? .oral,
            policy: scheduleForCompound?.sitePolicy,
            allowedSites: scheduleForCompound?.allowedSites,
            uses: SiteUse.of(allDoses, zone: pkZone),
            nowEpochSec: args.nowEpochSec
        )

        return DoseDetailPagedResponse(
            fenceToken: currentToken,
            totalHistoryCount: matched.count,
            cursor: offset,
            nextCursor: nextCursor,
            history: rows,
            analysis: analysis,
            siteRotation: rotation
        )
    }

    // MARK: - biohack.deleteDosesByIds (Write Op)

    struct DeleteDosesByIdsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let ids: [String]
        let operationId: String
        let journalOnly: Bool?
    }

    private static func deleteDosesByIds(_ args: DeleteDosesByIdsArgs) async throws -> BatchDeleteReceipt {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return try await store.deleteDosesAtomicallyByIds(
            args.ids, operationId: args.operationId, journalOnly: args.journalOnly ?? false)
    }

    // MARK: - biohack.confirmScheduledStack (Write Op)

    struct ConfirmScheduledStackArgs: Decodable {
        struct Item: Decodable {
            let scheduleId: String
            let slotKey: String
            let doseId: String
            let compoundId: String
            let compoundName: String?
            let doseAmount: Double
            let doseUnit: DoseUnit
            let takenAtEpochSec: Int64
            let route: Route?
            let formulation: Formulation?
            let note: String?
            let injectionSite: InjectionSite?
            let injectionSiteSource: String?
            let programId: String?
            let lotId: String?
            let presetId: String?
            let stepIndex: Int?
            let scheduleStepIndex: Int?
            let takenFromVial: Bool?
        }

        let dbPath: String?
        let zone: GooseZoneRecord?
        let items: [Item]
        let commitUtcMs: Int64
        let stackCaptureId: String?
        let requestId: String?
        let payloadHash: String?
        let expectedGeneration: Int64?
    }

    private static func confirmScheduledStack(_ args: ConfirmScheduledStackArgs) async throws -> StackConfirmReceipt {
        let pkZone = try known(args.zone).pkZone
        let nowSec = floorDivSec(args.commitUtcMs)
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: nowSec)
        defer { closeBeforeAnswering(store) }
        let (customs, _, _, _) = try await mergedSpecs(store: store)

        let confirmations = try args.items.map { item -> ScheduledDoseConfirmation in
            let spec = GoosePkSampling.resolveSpec(item.compoundId, customCompounds: customs)
            let canonicalId = spec?.id ?? item.compoundId
            guard let route = item.route else { throw GooseSnapshotError.invalid("route") }
            let quantity = DoseQuantity(item.doseAmount, item.doseUnit)
            let event = try DoseEvent(
                item.doseId, canonicalId, item.compoundName ?? spec?.name ?? CompoundName.unknown,
                quantity.family == .mass ? quantity.toCanonical() : 0.0,
                item.takenAtEpochSec, spec?.halfLifeHours ?? 0.0,
                doseAmount: item.doseAmount, doseUnit: item.doseUnit,
                route: route,
                formulation: item.formulation ?? spec?.defaultFormulation ?? .immediateRelease,
                scheduleId: item.scheduleId, note: item.note ?? "",
                sourceKind: .schedule, externalRefId: item.slotKey,
                utcOffsetSeconds: pkZone.offsetSec(atEpoch: item.takenAtEpochSec),
                injectionSite: item.injectionSite,
                injectionSiteSource: item.injectionSiteSource,
                programId: item.programId,
                lotId: item.lotId, presetId: item.presetId,
                stackCaptureId: args.stackCaptureId,
                scheduleStepIndex: item.scheduleStepIndex ?? item.stepIndex
            )
            return try ScheduledDoseConfirmation(scheduleId: item.scheduleId, slotKey: item.slotKey, doseEvent: event,
                                                 takenFromVial: item.takenFromVial ?? true)
        }

        return try await store.confirmScheduledStackWithReceipts(
            confirmations, commitUtcMs: args.commitUtcMs,
            stackCaptureId: args.stackCaptureId, requestId: args.requestId,
            payloadHash: args.payloadHash, expectedGeneration: args.expectedGeneration)
    }

    // MARK: - biohack.takeDue (Write Op)

    /// Only for an admitted, single-card Android Take. The host holds writer admission across JNI.
    struct WidgetTakeKey: Decodable, Sendable {
        let requestId: String
        let payloadHash: String
        let generation: Int64
        let revision: UInt64
        let committedAtMs: Int64
    }

    struct TakeDueArgs: Decodable {
        let widget: WidgetTakeKey?
        let expectedGeneration: Int64?
        /// An item of `biohack.dueGroups`, as it came.
        struct Shown: Decodable {
            let slotKey: String
            let compoundId: String
            let amount: Double
            let unit: DoseUnit
            let route: Route
            let formulation: Formulation
            /// `slots[].dueAtEpochSec`.
            let dueAtEpochSec: Int64?
        }
        let dbPath: String?
        let zone: GooseZoneRecord?
        /// The slots to take, from `biohack.dueGroups`: one, or a whole stack.
        let slotKeys: [String]
        /// What each card showed. When a schedule says another dose by now, nothing is stored and the refusal is
        /// `draftHashMismatch`. It has every slot that is taken. Without it nothing is stored.
        let shown: [Shown]?
        let nowMs: Int64
        /// By schedule id. The vial is the one the card showed (`slots[].drawLot`) or the one the wearer picked instead. A
        /// slot left out draws from no vial, and one left out of `siteDecisions` stores no site.
        let siteDecisions: [String: SiteDecision]?
        let lotDecisions: [String: LotDecision]?
        /// The slots of which the user said yes to "Was it taken from this vial?". A page that asks it sends the list, empty at first, and
        /// gets a refusal that `asksIfTaken`. Absent: nobody can be asked, and the dose is stored.
        let takenFromVial: [String]?
    }

    /// Undo with `biohack.undoStackBatch` and the receipt's `stackCaptureId`: it removes every dose and refills the vials.
    private static func takeDue(_ args: TakeDueArgs) async throws -> ConfirmStackResponse {
        let pkZone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: floorDivSec(args.nowMs))
        defer { closeBeforeAnswering(store) }
        let shown = Dictionary((args.shown ?? []).map {
            ($0.slotKey, ShownDose(compoundId: $0.compoundId, amount: $0.amount, unit: $0.unit, route: $0.route, formulation: $0.formulation,
                                   dueAtSec: $0.dueAtEpochSec))
        }, uniquingKeysWith: { first, _ in first })
        func take() async throws -> ConfirmStackResponse {
            ConfirmStackResponse(try await IntakeCommit.takeDue(
                slotKeys: args.slotKeys, shown: shown, siteDecisions: try intakeSiteDecisions(args.siteDecisions),
                lotDecisions: try intakeLotDecisions(args.lotDecisions), takenFromVial: args.takenFromVial.map(Set.init), store: store,
                nowMs: args.nowMs, zone: pkZone))
        }
        guard let key = args.widget else { return try await take() }
        guard args.slotKeys.count == 1, args.shown?.count == 1, shown[args.slotKeys[0]] != nil,
              key.committedAtMs == args.nowMs, key.generation == args.expectedGeneration,
              key.requestId.hasPrefix("android-take:"), key.payloadHash.utf8.count == 64,
              args.siteDecisions?.isEmpty != false, args.lotDecisions?.isEmpty != false
        else { throw BiohackStoreError.draftHashMismatch }
        let admittedGeneration = args.expectedGeneration
        let admission = IntakeCommit.WidgetAdmission(
            revision: key.revision, generation: key.generation, isCurrent: { admittedGeneration == key.generation },
            requestId: key.requestId, card: key.payloadHash)
        return try await IntakeCommit.$widgetAdmission.withValue(admission) { try await take() }
    }

    // MARK: - biohack.mealDoses (Write)

    struct MealDosesArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        /// The day that is about to be read. Absent when the app starts.
        let dayIso: String?
    }

    struct MealDosesResponse: Encodable {
        /// The doses that were added, changed or removed. With 0 nothing was written, and nothing has to be read again.
        let changed: Int
        /// The meals the user removed that can still be put back (`biohack.undo` with the id), also after the app was closed.
        let removals: [MealRemoval]
        /// The doses of the day's meals that are not in the journal because a logged one stands for them, each with the sentence for its
        /// meal. Absent without a day, and when there are none.
        let standIns: [MealDoseStandIn]?
    }

    /// Makes the caffeine and alcohol doses of logged meals right (`MealDoses`): before a day is read, and when the app starts. The
    /// calls that save, change or delete a meal do it themselves. Never for the sample, whose meals are not in the strap's store.
    private static func mealDoses(_ args: MealDosesArgs) async throws -> MealDosesResponse {
        let zone = try known(args.zone).pkZone
        guard let meals = ShadowSession.reader?.store else { throw GooseSnapshotError.invalid("no strap store is open") }
        let day = try args.dayIso.map { iso -> PkLocalDate in
            guard let day = PkLocalDate(iso: iso) else { throw GooseSnapshotError.invalid("dayIso") }
            return day
        }
        let journal = try openStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(journal) }
        let changed = if let day { try await MealDoses.settle(day: day, meals: meals, journal: journal, zone: zone) } else {
            try await MealDoses.settle(meals: meals, journal: journal, zone: zone)
        }
        let standIns = if let day { try await MealDoses.standIns(on: day, meals: meals, journal: journal, zone: zone) } else { [MealDoseStandIn]() }
        return MealDosesResponse(changed: changed, removals: try await journal.mealRemovals(nowMs: args.nowEpochSec * 1_000),
                                 standIns: standIns.isEmpty ? nil : standIns)
    }

    // MARK: - biohack.usableLots (Pure Read)

    struct UsableLotsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let compoundId: String
        let amount: Double
        let unit: DoseUnit
        let route: Route
        /// When the dose was taken, if not now. Each vial is judged at that time: one closed since can still be named, after the
        /// open ones and with its `closedDayIso`. One mixed later, or whose last day was over, cannot.
        let atEpochSec: Int64?
    }

    struct UsableLotsResponse: Encodable {
        /// The vial the sheet opens with, already picked and named, beside "No vial". Absent when no open vial can give the dose, and
        /// when there is more than one: then the wearer picks.
        let drawLot: DueDoseLot?
        let usableLots: [DueDoseLot]
    }

    /// The vials the dose on the Log dose sheet could be drawn from, by the same rule as a due dose.
    private static func usableLots(_ args: UsableLotsArgs) async throws -> UsableLotsResponse {
        let zone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let quantity = DoseQuantity(args.amount, args.unit)
        try quantity.validate()
        // Every vial. The rule says which of them could give this dose at its time, and one closed since is never `drawLot`.
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: false)
        let presets = try await store.listPresets(compoundId: nil)
        let schedules = try await store.activeSchedules()
        let usable = try LotSupplyEvaluator.counting(
            DoseDueSlots.usableLots(compoundId: args.compoundId, quantity: quantity, route: args.route, lots: lots, presets: presets,
                                    atSec: args.atEpochSec ?? args.nowEpochSec, zone: zone),
            lots: lots, presets: presets, schedules: schedules,
            history: try await store.supplyHistory(schedules, nowEpochSec: args.nowEpochSec, zone: zone), nowEpochSec: args.nowEpochSec, zone: zone)
        return UsableLotsResponse(drawLot: DoseDueSlots.drawLot(among: usable), usableLots: usable)
    }

    // MARK: - biohack.daySlots (Pure Read)

    struct DaySlotsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let fromDayIso: String
        let toDayIso: String
    }

    struct DaySlotsResponse: Encodable {
        /// Every slot of those days, in the order of their times. `result` is `comingUp`, `due`, `taken`, `takenLate`, `skipped` or
        /// `missed`. `loggedByHand` is what was logged of its compound by hand and fills no slot.
        let slots: [DaySlot]
        /// The schedules that cannot be read. A dose of theirs may have been due, so a page names them.
        let unreadable: [String]
    }

    /// What became of every due dose, for a past day, a calendar and today (`DoseDueSlots.days`).
    private static func daySlots(_ args: DaySlotsArgs) async throws -> DaySlotsResponse {
        guard let from = PkLocalDate(iso: args.fromDayIso), let to = PkLocalDate(iso: args.toDayIso), from <= to else {
            throw GooseSnapshotError.invalid("fromDayIso/toDayIso")
        }
        let zone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let (schedules, unreadable) = try await store.readableSchedules()
        let doses = try await store.slotDoses(schedules, from: from, to: to, nowSec: args.nowEpochSec, zone: zone)
        let skipped = DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: schedules, zone: zone)
        return DaySlotsResponse(
            slots: DoseDueSlots.days(from: from, to: to, nowSec: args.nowEpochSec, zone: zone, schedules: schedules,
                                     doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: skipped),
            unreadable: unreadable)
    }

    // MARK: - biohack.slotsFilledBy (Pure Read)

    struct SlotsFilledByArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        /// Every dose the save would store, in its order, as `biohack.commitDoseStack` takes them. They have one time.
        let drafts: [DoseDraftContract]
    }

    struct SlotsFilledByResponse: Encodable {
        struct Slot: Encodable {
            let slotKey: String, compoundId: String
            let dueAtEpochSec: Int64, amount: Double, unit: DoseUnit
            /// The place in `drafts` of the dose that fills it. Absent when it stays due.
            let filledBy: Int?
        }
        /// The open due doses of the day of the save that have a compound of it, in the order of their times.
        let slots: [Slot]
    }

    /// Which due doses the doses on the Log dose sheet fill (`DoseDueSlots.filled`).
    private static func slotsFilledBy(_ args: SlotsFilledByArgs) async throws -> SlotsFilledByResponse {
        let zone = try knownZone(args.zone, id: args.drafts.first?.zoneId)
        let typed = try args.drafts.map(convertDraft).map { draft -> DoseDueSlots.DoseEvidence in
            guard case .at(let sec) = draft.when else { return DoseDueSlots.DoseEvidence(draft, takenAtSec: args.nowEpochSec) }
            return DoseDueSlots.DoseEvidence(draft, takenAtSec: sec)
        }
        guard let first = typed.first else { return SlotsFilledByResponse(slots: []) }
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return SlotsFilledByResponse(slots: try await DoseDueSlots.filled(
            by: typed, takenAtSec: first.takenAtSec, store: store, nowSec: args.nowEpochSec, zone: zone).map { slot, place in
                SlotsFilledByResponse.Slot(
                    slotKey: slot.key, compoundId: DoseDueSlots.canonicalCompoundId(slot.schedule.compoundId), dueAtEpochSec: slot.atSec,
                    amount: slot.step.doseQuantity.amount, unit: slot.step.doseQuantity.unit, filledBy: place)
            })
    }

    // MARK: - biohack.recipeDoses (Pure Read)

    struct RecipeDosesArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let recipeId: String
        /// When the doses were taken, if not now.
        let atEpochSec: Int64?
    }

    struct RecipeDosesResponse: Encodable {
        struct Dose: Encodable {
            let index: Int
            let compoundId: String
            /// Absent when the core has no name for the compound.
            let compoundName: String?
            let amount: Double
            let unit: DoseUnit
            let route: Route
            let formulation: Formulation
            let presetId: String?
            /// The vial to show as picked. Absent when there is none, and when there is more than one: then the user picks.
            let drawLot: DueDoseLot?
            let usableLots: [DueDoseLot]
            /// `compoundGone`, `unitDoesNotFit` or `onlyVialExpired`, for the page to say. The other doses can be logged.
            let problem: RecipeProblem?
        }
        let recipeId: String
        let name: String
        /// Every item of the recipe, in its order.
        let doses: [Dose]
    }

    /// What a recipe's items are now (`RecipeDoses.look`).
    private static func recipeDoses(_ args: RecipeDosesArgs) async throws -> RecipeDosesResponse {
        let zone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        guard let recipe = try await store.listStackRecipes(activeOnly: false).first(where: { $0.id == args.recipeId }) else {
            throw GooseSnapshotError.invalid("recipeId")
        }
        let doses = try await RecipeDoses.look(recipe, store: store, atSec: args.atEpochSec ?? args.nowEpochSec, zone: zone)
        return RecipeDosesResponse(recipeId: recipe.id, name: recipe.name, doses: doses.map {
            RecipeDosesResponse.Dose(index: $0.index, compoundId: $0.compoundId, compoundName: $0.compoundName, amount: $0.quantity.amount,
                                     unit: $0.quantity.unit, route: $0.route, formulation: $0.formulation, presetId: $0.presetId,
                                     drawLot: $0.drawLot, usableLots: $0.usableLots, problem: $0.problem)
        })
    }

    // MARK: - biohack.doseHabit (Pure Read)

    struct DoseHabitArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let compoundId: String
    }

    /// What a form may fill in or suggest for a compound (`CompoundHabit`): `usual` with its amount, unit and source, and the unit
    /// and the route of the last dose. Each is absent when there is none, and `usual` is never an amount of 0.
    private static func doseHabit(_ args: DoseHabitArgs) async throws -> CompoundHabit {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let customs = try await store.listCustomCompounds()
        let doses = try await store.listAllDoses().filter { $0.takenAtEpochSec <= args.nowEpochSec }
        return CompoundHabit(compoundId: args.compoundId, doses: doses.map(DoseDueSlots.DoseEvidence.init),
                             spec: GoosePkSampling.resolveSpec(args.compoundId, customCompounds: customs))
    }

    // MARK: - biohack.doseUnits (Pure Read)

    struct DoseUnitsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let compoundId: String
        /// The vial the form names. mL is among the units when it says how strong it is.
        let lotId: String?
    }

    struct DoseUnitsResponse: Encodable {
        /// `MCG`, `MG`, `G`, `ML`, `IU`, in the order to offer them.
        let units: [DoseUnit]
        /// The compound's own, for a form with no amount in it yet.
        let ownUnit: DoseUnit
    }

    /// The units a form with an amount offers (`PkCompoundSpec.units`). Every write refuses any other one.
    private static func doseUnits(_ args: DoseUnitsArgs) async throws -> DoseUnitsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        guard let spec = GoosePkSampling.resolveSpec(args.compoundId, customCompounds: try await store.listCustomCompounds()) else {
            throw GooseSnapshotError.invalid("compoundId")
        }
        var vial: InventoryLot?
        if let lotId = args.lotId {
            vial = try await store.getInventoryLot(lotId)
            guard vial != nil else { throw GooseSnapshotError.invalid("lotId") }
        }
        return DoseUnitsResponse(units: spec.units(from: vial), ownUnit: spec.defaultDose.unit)
    }

    // MARK: - biohack.addCompound (Write Op)

    /// The fields of `NewCompound`, beside the three that every operation takes.
    struct AddCompoundArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let compound: NewCompound

        private enum CodingKeys: String, CodingKey { case dbPath, zone, nowEpochSec }

        init(from decoder: any Decoder) throws {
            let fields = try decoder.container(keyedBy: CodingKeys.self)
            dbPath = try fields.decodeIfPresent(String.self, forKey: .dbPath)
            zone = try fields.decodeIfPresent(GooseZoneRecord.self, forKey: .zone)
            nowEpochSec = try fields.decode(Int64.self, forKey: .nowEpochSec)
            compound = try NewCompound(from: decoder)
        }
    }

    struct AddCompoundResponse: Encodable {
        /// `added`, or `exists` when a compound goes by that name already. Nothing was written then.
        let status: String
        /// The compound to log with, either way.
        let compoundJson: String
    }

    /// Adds a compound of the user's own (`BiohackStore.addCompound`).
    private static func addCompound(_ args: AddCompoundArgs) async throws -> AddCompoundResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let answer = try await store.addCompound(args.compound)
        let status = switch answer {
        case .added: "added"
        case .exists: "exists"
        }
        return AddCompoundResponse(status: status, compoundJson: try BiohackJsonCodec.encodeListedCompound(answer.compound, isDeleted: false))
    }

    // MARK: - biohack.doseVial (Pure Read)

    struct DoseVialArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let doseId: String
    }

    struct DoseVialResponse: Encodable {
        /// Absent when the dose names no vial, or the vial is gone.
        let lotId: String?
        let label: String?
        /// The vial's last day was over when this dose was taken: "Already taken from Vial B, which has expired", and that day.
        let hadExpired: Bool
        let lastDayIso: String?
    }

    /// What a saved dose's own page says about its vial.
    private static func doseVial(_ args: DoseVialArgs) async throws -> DoseVialResponse {
        let zone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        guard let dose = try await store.getDoseById(args.doseId) else { throw GooseSnapshotError.invalid("doseId") }
        var lot: InventoryLot?
        if let lotId = dose.lotId { lot = try await store.getInventoryLot(lotId) }
        return DoseVialResponse(
            lotId: lot?.id, label: lot?.label, hadExpired: lot.map { VialRule.hadExpired($0, for: dose) } ?? false,
            lastDayIso: lot.flatMap { VialRule.lastDay(of: $0, zone: dose.captureZoneOr(zone)) }?.description)
    }

    // MARK: - biohack.answerNearDose (Write Op)

    struct AnswerNearDoseArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowMs: Int64
        /// `slots[].slotKey` and `slots[].nearDose.doseId` of `biohack.dueGroups`.
        let slotKey: String
        let doseId: String
        let wasTheDueDose: Bool
    }

    struct AnswerNearDoseResponse: Encodable {
        /// False when the slot is not due any more, or the dose is gone. Then nothing was changed.
        let changed: Bool
    }

    private static func answerNearDose(_ args: AnswerNearDoseArgs) async throws -> AnswerNearDoseResponse {
        let zone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: zone, nowEpochSec: floorDivSec(args.nowMs))
        defer { closeBeforeAnswering(store) }
        return AnswerNearDoseResponse(changed: try await IntakeCommit.answerNearDose(
            slotKey: args.slotKey, doseId: args.doseId, wasTheDueDose: args.wasTheDueDose, store: store, nowMs: args.nowMs, zone: zone))
    }

    // MARK: - biohack.snooze

    struct SnoozeArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        /// `slots[].slotKey` of `biohack.dueGroups`.
        let slotKey: String
        /// When Snooze was tapped. The 15 minutes and the day are those of the tap, also when this call had to wait.
        let tappedAtEpochSec: Int64
        let nowEpochSec: Int64
    }

    struct SnoozeResponse: Encodable {
        /// False when nothing was put off: the dose is not due, was taken or skipped by now, or the snooze would be over already.
        let isSnoozed: Bool
        /// When the reminder comes again. `biohack.dueGroups` gives the same beside the dose.
        let untilEpochSec: Int64?
    }

    private static func snooze(_ args: SnoozeArgs) async throws -> SnoozeResponse {
        let zone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let until = try await DoseSnoozes.start(args.slotKey, tappedAtSec: args.tappedAtEpochSec, store: store, nowSec: args.nowEpochSec, zone: zone)
        return SnoozeResponse(isSnoozed: until != nil, untilEpochSec: until)
    }

    struct TakeOverSnoozesArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        /// The ones that the phone kept itself, before the journal did: the tap and 15 minutes, by slot key.
        let snoozes: [String: Int64]
    }

    struct TakeOverSnoozesResponse: Encodable {
        /// How many are kept. Whatever it says, the phone deletes its own when it has this answer.
        let kept: Int
    }

    private static func takeOverSnoozes(_ args: TakeOverSnoozesArgs) async throws -> TakeOverSnoozesResponse {
        let zone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: zone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return TakeOverSnoozesResponse(kept: try await DoseSnoozes.takeOver(args.snoozes, store: store, nowSec: args.nowEpochSec, zone: zone))
    }

    // MARK: - biohack.stackShortfalls (Pure Read)

    struct StackShortfallsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowMs: Int64
        /// Every dose the save would store, in its order, as `biohack.commitDoseStack` takes them.
        let drafts: [DoseDraftContract]
    }

    struct StackShortfallsResponse: Encodable {
        /// The doses their vial cannot give once the ones before them are out, whatever units they are in. Empty when all fit.
        let shortfalls: [StackShortfall]
        /// The doses that are refused by themselves, each with its `doseIndex`. They take nothing from the others. One with
        /// `slotAlreadyLogged` is for a due dose that has been logged since, also by hand.
        let refusals: [DoseRefusal]
    }

    /// The whole stack against its vials, before the save. The save asks the same again and stores all of it or nothing.
    private static func stackShortfalls(_ args: StackShortfallsArgs) async throws -> StackShortfallsResponse {
        let zone = try knownZone(args.zone, id: args.drafts.first?.zoneId)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: zone, nowEpochSec: floorDivSec(args.nowMs))
        defer { closeBeforeAnswering(store) }
        let drafts = try args.drafts.map(convertDraft)
        let lots = try await store.lots(for: drafts)
        let presets = try await store.listPresets(compoundId: nil)
        let customs = try await store.listCustomCompounds()
        var refusals: [DoseRefusal] = []
        let commits = drafts.enumerated().map { index, draft -> PendingDoseCommit? in
            switch PendingDoseCommit.make(draft, lots: lots, nowMs: args.nowMs, zone: zone, customCompounds: customs,
                                          presets: presets) {
            case .success(let commit): return commit
            case .failure(let blocked):
                if var refusal = blocked.refusals.first {
                    refusal.doseIndex = index
                    refusals.append(refusal)
                }
                return nil
            }
        }
        for (index, commit) in commits.enumerated() {
            guard let commit, let slot = commit.draft.slot,
                  case .filled = try await store.standing(ofSlot: slot.slotKey, takenAtSec: commit.resolvedEpochSec, zone: zone) else { continue }
            refusals.append(DoseRefusal(.slotAlreadyLogged, compoundId: commit.draft.compoundId, compoundName: commit.compoundName, doseIndex: index))
        }
        return StackShortfallsResponse(shortfalls: PendingDoseCommit.shortfalls(commits, lots: lots, presets: presets), refusals: refusals)
    }

    // MARK: - biohack.replaceCustomBehaviours (Write Op)

    struct ReplaceCustomBehavioursArgs: Decodable {
        struct BehaviourItem: Decodable {
            let id: String
            let title: String
            let prompt: String
            let answerKind: BehaviourAnswerKind?
            let linkedConfounder: String?
            let active: Bool?
            let createdAtEpochSec: Int64?
            let updatedAtEpochSec: Int64?
            let group: String?
            let unit: String?
            let sortIndex: Int?
            let aliases: [String]?
        }
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let items: [BehaviourItem]
    }

    struct ReplaceCustomBehavioursResponse: Encodable {
        let count: Int
    }

    private static func replaceCustomBehaviours(_ args: ReplaceCustomBehavioursArgs) async throws -> ReplaceCustomBehavioursResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let records = try args.items.map { item in
            try CustomBehaviourRecord(
                id: item.id, title: item.title, prompt: item.prompt,
                answerKind: item.answerKind ?? .toggle,
                linkedConfounder: item.linkedConfounder.flatMap { ConfounderType(rawValue: $0.uppercased()) },
                active: item.active ?? true,
                createdAtEpochSec: item.createdAtEpochSec ?? args.nowEpochSec,
                updatedAtEpochSec: item.updatedAtEpochSec ?? args.nowEpochSec,
                group: item.group,
                unit: item.unit,
                sortIndex: item.sortIndex,
                aliases: item.aliases ?? [])
        }
        let count = try await store.replaceCustomBehaviours(records)
        return ReplaceCustomBehavioursResponse(count: count)
    }

    // MARK: - biohack.hasPendingRecovery (Pure Read-Only EXISTS Probe)

    struct HasPendingRecoveryArgs: Decodable {
        let dbPath: String
    }

    struct HasPendingRecoveryResponse: Encodable {
        let hasPendingRecovery: Bool
    }

    private static func hasPendingRecovery(_ args: HasPendingRecoveryArgs) throws -> HasPendingRecoveryResponse {
        let pending = try SqliteBiohackStore.hasPendingRecoveryReadOnly(path: args.dbPath)
        return HasPendingRecoveryResponse(hasPendingRecovery: pending)
    }

    // MARK: - biohack.programHorizonDraftPreview (Pure Read)

    struct ProgramHorizonDraftPreviewArgs: Decodable {
        let zone: GooseZoneRecord?
        let schedule: GooseScheduleRecord
        let compoundSpec: PkCompoundSpec?
        let confirmedDoses: [GooseDoseRecord]?
        let fromDayIso: String
        let toDayIso: String
        let asOfEpochSec: Int64
        let stepSec: Int64?
        let mealEpochsSec: [Int64]?
    }

    struct ProgramHorizonDraftPreviewResponse: Encodable {
        let compoundId: String
        let displayUnit: DoseUnit
        let startEpochSec: Int64
        let endEpochSec: Int64
        let sampleCount: Int
        let overallPeakCanonical: Double
        let overallTroughCanonical: Double
        let epochs: [Int64]
        let centralSamples: Float32Samples
        let isProjectedFlags: [Bool]
    }

    private static func programHorizonDraftPreview(_ args: ProgramHorizonDraftPreviewArgs) throws -> ProgramHorizonDraftPreviewResponse {
        let pkZone = try known(args.zone).pkZone
        let schedule = try args.schedule.schedule()
        guard let spec = args.compoundSpec ?? GoosePkSampling.resolveSpec(schedule.compoundId) else {
            throw GooseSnapshotError.invalid("compoundId")
        }
        let confirmed = try (args.confirmedDoses ?? []).map { try $0.pkInput() }
        guard let eval = try PkHorizonEngine.draftPreview(
            compound: spec, schedule: schedule, confirmedDoses: confirmed,
            fromDayIso: args.fromDayIso, toDayIso: args.toDayIso,
            asOfEpochSec: args.asOfEpochSec, stepSec: args.stepSec ?? 3_600,
            mealEpochsSec: args.mealEpochsSec ?? [], zone: pkZone)
        else {
            throw GooseSnapshotError.invalid("nonKineticCompound")
        }
        return ProgramHorizonDraftPreviewResponse(
            compoundId: eval.compoundId,
            displayUnit: eval.displayUnit,
            startEpochSec: eval.startEpochSec,
            endEpochSec: eval.endEpochSec,
            sampleCount: eval.points.count,
            overallPeakCanonical: eval.overallPeakCanonical,
            overallTroughCanonical: eval.overallTroughCanonical,
            epochs: eval.points.map(\.epochSec),
            centralSamples: Float32Samples(eval.points.map { Float($0.centralCanonical) }),
            isProjectedFlags: eval.points.map(\.isProjected)
        )
    }

    // MARK: - biohack.backupSnapshot (Scoped Restore — Migration-Free)

    struct BackupSnapshotArgs: Decodable {
        let dbPath: String
        let destPath: String
    }

    private static func backupSnapshot(_ args: BackupSnapshotArgs) throws -> BackupSnapshotResult {
        try SqliteBiohackStore.backupSnapshot(fromPath: args.dbPath, toPath: args.destPath)
    }

    // MARK: - biohack.siteRotation (Pure Read)

    struct SiteRotationArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let route: Route
        let policy: InjectionSitePolicy?
        let allowedSites: [InjectionSite]?
        let nowEpochSec: Int64
        let cooldownDays: Int?
    }

    private static func siteRotation(_ args: SiteRotationArgs) async throws -> SiteRotationStatus {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return InjectionSiteRotationAdvisor.rotationStatus(
            route: args.route, policy: args.policy, allowedSites: args.allowedSites,
            uses: try await store.siteUses(nowEpochSec: args.nowEpochSec), nowEpochSec: args.nowEpochSec,
            cooldownDays: args.cooldownDays ?? 7)
    }

    // MARK: - biohack.vaultExport / biohack.vaultOffer / biohack.vaultImport

    struct VaultExportArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowMs: Int64
    }

    struct VaultExportResponse: Encodable {
        let json: String
        let schemaVersion: Int
        /// For the page, once the file is written (`VaultExport.said`).
        let said: String
    }

    private static func vaultExport(_ args: VaultExportArgs) async throws -> VaultExportResponse {
        let nowSec = floorDivSec(args.nowMs)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: nowSec)
        defer { closeBeforeAnswering(store) }
        let vault = try await store.exportVault(nowMs: args.nowMs)
        return VaultExportResponse(json: vault.json, schemaVersion: BiohackVaultCodec.schemaVersion, said: vault.said)
    }

    /// What is asked before a vault is added. It opens no store.
    struct VaultOfferArgs: Decodable {
        let zone: GooseZoneRecord?
        let nowMs: Int64
        let vaultJson: String
    }

    struct VaultImportArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let vaultJson: String
    }

    struct VaultImportResponse: Encodable, ExplicitNullEncoding {
        let schemaVersion: Int
        let exportedAtMs: Int64
        let totalRecords: Int
        let stackCount: Int
        let doseCount: Int
        let protocolCount: Int
        let observationCount: Int
        let evidenceCount: Int
        let metabolicCount: Int
        let sailingCount: Int
        let biomarkerPanelCount: Int
        let scheduleCount: Int
        let customCompoundCount: Int
        let compoundOverrideCount: Int
        let doseNoteCount: Int
        let foodSuppressionCount: Int
        let presetCount: Int
        let inventoryCount: Int
        let stackRecipeCount: Int
        let programCount: Int
        let inventoryLotCount: Int
        let customBehaviourCount: Int
        /// Vials of a file from before version 7, whose last day was worked out (`BiohackRestoreSummary`). The page says how many.
        let vialsWithWorkedOutLastDay: Int
        /// For the page (`BiohackRestoreSummary.said`).
        let said: String
    }

    private static func vaultImport(_ args: VaultImportArgs) async throws -> VaultImportResponse {
        let store = try openStore(dbPath: args.dbPath, zone: known(args.zone).pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let summary = try await store.importBackupJson(args.vaultJson)
        return VaultImportResponse(
            schemaVersion: summary.schemaVersion,
            exportedAtMs: summary.exportedAtMs,
            totalRecords: summary.totalRecords,
            stackCount: summary.stackCount,
            doseCount: summary.doseCount,
            protocolCount: summary.protocolCount,
            observationCount: summary.observationCount,
            evidenceCount: summary.evidenceCount,
            metabolicCount: summary.metabolicCount,
            sailingCount: summary.sailingCount,
            biomarkerPanelCount: summary.biomarkerPanelCount,
            scheduleCount: summary.scheduleCount,
            customCompoundCount: summary.customCompoundCount,
            compoundOverrideCount: summary.compoundOverrideCount,
            doseNoteCount: summary.doseNoteCount,
            foodSuppressionCount: summary.foodSuppressionCount,
            presetCount: summary.presetCount,
            inventoryCount: summary.inventoryCount,
            stackRecipeCount: summary.stackRecipeCount,
            programCount: summary.programCount,
            inventoryLotCount: summary.inventoryLotCount,
            customBehaviourCount: summary.customBehaviourCount,
            vialsWithWorkedOutLastDay: summary.vialsWithWorkedOutLastDay,
            said: summary.said
        )
    }

    // MARK: - biohack.maintenance & biohack.clearStore

    struct MaintenanceArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct MaintenanceResponse: Encodable {
        let dbName: String
        let quickCheckOk: Bool
        let quickCheckMessage: String
        let walCheckpointed: Bool
        let optimized: Bool
        let sizeBytes: Int64
    }

    private static func runMaintenance(_ args: MaintenanceArgs) async throws -> MaintenanceResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let r = try await store.runMaintenance()
        return MaintenanceResponse(
            dbName: r.dbName, quickCheckOk: r.quickCheckOk, quickCheckMessage: r.quickCheckMessage,
            walCheckpointed: r.walCheckpointed, optimized: r.optimized, sizeBytes: r.sizeBytes)
    }

    struct ClearStoreArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let storeScope: String
    }

    struct ClearStoreResponse: Encodable {
        let ok: Bool
        let storeScope: String
    }

    private static func clearStore(_ args: ClearStoreArgs) async throws -> ClearStoreResponse {
        guard args.storeScope == "LIVE" || args.storeScope == "SAMPLE" else {
            throw GooseSnapshotError.invalid("storeScope must be LIVE or SAMPLE")
        }
        // D12: Verify scope label matches actual database path so SAMPLE can never clear LIVE or vice versa.
        if let rawPath = args.dbPath, !rawPath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, rawPath != ":memory:" {
            let lower = URL(fileURLWithPath: rawPath).lastPathComponent.lowercased()
            let isSamplePath = lower.contains("sample") || lower.contains("sandbox")
            if args.storeScope == "SAMPLE" && !isSamplePath {
                throw GooseSnapshotError.invalid("storeScope SAMPLE does not match live database path '\(lower)'")
            }
            if args.storeScope == "LIVE" && isSamplePath {
                throw GooseSnapshotError.invalid("storeScope LIVE does not match sample database path '\(lower)'")
            }
        }
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        try await store.clearAll()
        return ClearStoreResponse(ok: true, storeScope: args.storeScope)
    }

    // MARK: - biohack.twinRead / biohack.twinWrite

    struct TwinReadArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let key: String?
    }

    struct TwinReadResponse: Encodable, ExplicitNullEncoding {
        let key: String
        let payloadJson: String?
    }

    private static func twinRead(_ args: TwinReadArgs) async throws -> TwinReadResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let key = args.key ?? BiohackStoreConstants.twinStateSingletonKey
        let json = try await store.readTwinStateJson(key: key)
        return TwinReadResponse(key: key, payloadJson: json)
    }

    struct TwinWriteArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let key: String?
        let payloadJson: String
        let schemaVersion: Int?
        let updatedEpochSec: Int64?
    }

    struct TwinWriteResponse: Encodable {
        let ok: Bool
        let key: String
    }

    private static func twinWrite(_ args: TwinWriteArgs) async throws -> TwinWriteResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let key = args.key ?? BiohackStoreConstants.twinStateSingletonKey
        try await store.writeTwinStateJson(
            args.payloadJson,
            updatedEpochSec: args.updatedEpochSec ?? args.nowEpochSec,
            schemaVersion: args.schemaVersion ?? GooseTwinPersistedState.currentSchemaVersion,
            key: key)
        return TwinWriteResponse(ok: true, key: key)
    }

    // MARK: - Paged biohack.listAllDoses & biohack.doseExportPayloads

    struct PagedDosesArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let cursor: Int?
        let limit: Int?
        let expectedFenceToken: JournalFenceToken?
        let storeGeneration: UInt64?
        let journalRevision: UInt64?
    }

    struct PagedDosesResponse: Encodable, ExplicitNullEncoding {
        let fenceToken: JournalFenceToken
        let totalCount: Int
        let cursor: Int
        let nextCursor: Int?
        let doses: [GooseDoseRecord]
    }

    private static func listAllDosesPaged(_ args: PagedDosesArgs) async throws -> PagedDosesResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let token = JournalFenceToken(
            storeGeneration: args.storeGeneration ?? args.expectedFenceToken?.storeGeneration ?? 0,
            journalRevision: try await store.journalRevision())
        if let cursor = args.cursor, cursor > 0 {
            try verifyJournalToken(expected: args.expectedFenceToken, actual: token)
        }
        let (customs, _, overridesMap, _) = try await mergedSpecs(store: store)
        let all = try await store.listAllDoses()
        let pageSize = min(max(1, args.limit ?? 50), 200)
        let offset = max(0, args.cursor ?? 0)
        let page = Array(all.dropFirst(offset).prefix(pageSize))
        let next = (offset + page.count < all.count) ? (offset + page.count) : nil
        return PagedDosesResponse(
            fenceToken: token,
            totalCount: all.count,
            cursor: offset,
            nextCursor: next,
            doses: page.map { toGooseDose($0, customs: customs, overrides: overridesMap) }
        )
    }

    struct PagedExportPayloadsResponse: Encodable, ExplicitNullEncoding {
        let fenceToken: JournalFenceToken
        let totalCount: Int
        let cursor: Int
        let nextCursor: Int?
        let payloads: [String]
    }

    private static func doseExportPayloadsPaged(_ args: PagedDosesArgs) async throws -> PagedExportPayloadsResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let token = JournalFenceToken(
            storeGeneration: args.storeGeneration ?? args.expectedFenceToken?.storeGeneration ?? 0,
            journalRevision: try await store.journalRevision())
        if let cursor = args.cursor, cursor > 0 {
            try verifyJournalToken(expected: args.expectedFenceToken, actual: token)
        }
        let all = try await store.doseExportPayloads()
        let pageSize = min(max(1, args.limit ?? 50), 200)
        let offset = max(0, args.cursor ?? 0)
        let page = Array(all.dropFirst(offset).prefix(pageSize))
        let next = (offset + page.count < all.count) ? (offset + page.count) : nil
        return PagedExportPayloadsResponse(
            fenceToken: token, totalCount: all.count, cursor: offset, nextCursor: next, payloads: page)
    }

    // MARK: - Phase 4 Ops: biohack.ensureSchema, biohack.openReceipts, biohack.commitDose

    struct EnsureSchemaArgs: Decodable {
        let dbPath: String
        let zone: GooseZoneRecord?
        let zoneId: String?
        let nowEpochSec: Int64
    }

    private static func ensureSchema(_ args: EnsureSchemaArgs) async throws -> EnsureSchemaResponse {
        let pkZone = try knownZone(args.zone, id: args.zoneId)
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec, countUnindexedDoses: true)
        defer { closeBeforeAnswering(store) }
        return EnsureSchemaResponse(
            foundVersion: store.foundSchemaVersion,
            currentVersion: BiohackSchema.version,
            unindexedDoses: store.unindexedDoseCount,
            programsWithoutFirstDay: store.programsWithoutFirstDay,
            vialsWithWorkedOutLastDay: store.vialsWithWorkedOutLastDay
        )
    }

    struct OpenReceiptsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowMs: Int64
        let widget: WidgetTakeKey?
        let expectedGeneration: Int64?
    }

    struct OpenReceiptsResponse: Encodable {
        let receipts: [OpenReceiptContract]
        var widgetStatus: String? = nil
        var widgetReceipt: WidgetReceipt? = nil
    }

    struct WidgetReceipt: Encodable {
        let stackCaptureId: String
        let scheduleId: String
        let slotKey: String
        let doseId: String
        let committedAtMs: Int64
    }

    /// Never run takeDue to recover. The request copy and the live Undo must describe the same single capture.
    private static func widgetReceipt(_ key: WidgetTakeKey, store: SqliteBiohackStore,
                                      nowMs: Int64) async throws -> OpenReceiptsResponse {
        let stale = OpenReceiptsResponse(receipts: [], widgetStatus: "STALE")
        let revision = try await store.journalRevision()
        guard let saved = try await store.existingCommitReceipt(requestId: key.requestId, payloadHash: nil) else {
            return OpenReceiptsResponse(receipts: [], widgetStatus: "MISSING")
        }
        guard saved.status == "REPLAYED", saved.expectedGeneration == key.generation,
              saved.requestId == key.requestId, saved.payloadHash == key.payloadHash,
              saved.commitUtcMs == key.committedAtMs, saved.commitUtcMs >= 0, nowMs >= saved.commitUtcMs,
              nowMs < saved.undoDeadlineUtcMs, saved.undoDeadlineUtcMs - saved.commitUtcMs == IntakeCommit.undoWindowMs,
              saved.operationId == "confirm:\(saved.stackCaptureId)",
              saved.insertedDoseIds.count == 1, let id = saved.insertedDoseIds.first,
              saved.stockLotEffects.map(\.doseId) == [id],
              let original = try await store.originalDose(id), original.stackCaptureId == saved.stackCaptureId,
              let schedule = original.scheduleId, let slot = original.externalRefId,
              try await store.getDoseById(id) == original, try await store.getDoseNotes(id).isEmpty
        else { return stale }
        let live = try await store.openReceipts(nowMs: nowMs).filter {
            $0.requestId == key.requestId || $0.stackCaptureId == saved.stackCaptureId
        }
        guard live.count == 1, let active = live.first, active.status == "COMMITTED",
              active.requestId == saved.requestId, active.payloadHash == saved.payloadHash,
              active.expectedGeneration == saved.expectedGeneration, active.operationId == saved.operationId,
              active.stackCaptureId == saved.stackCaptureId, active.insertedDoseIds == [id],
              active.stockLotEffects == saved.stockLotEffects, active.commitUtcMs == saved.commitUtcMs,
              active.undoDeadlineUtcMs == saved.undoDeadlineUtcMs, try await store.journalRevision() == revision
        else { return stale }
        return OpenReceiptsResponse(receipts: [], widgetStatus: "MATCHED", widgetReceipt: WidgetReceipt(
            stackCaptureId: saved.stackCaptureId, scheduleId: schedule, slotKey: slot, doseId: id,
            committedAtMs: saved.commitUtcMs))
    }

    private static func openReceipts(_ args: OpenReceiptsArgs) async throws -> OpenReceiptsResponse {
        let pkZone = args.zone?.pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: floorDivSec(args.nowMs))
        defer { closeBeforeAnswering(store) }
        if let key = args.widget {
            guard key.generation == args.expectedGeneration else { throw BiohackStoreError.draftHashMismatch }
            return try await widgetReceipt(key, store: store, nowMs: args.nowMs)
        }
        let active = try await store.openReceipts(nowMs: args.nowMs)
        let allDoses = try await store.listAllDoses()
        let dosesById = Dictionary(uniqueKeysWithValues: allDoses.map { ($0.id, $0) })
        let items: [OpenReceiptContract] = active.map { rec in
            let matchedDoses = rec.insertedDoseIds.compactMap { dosesById[$0] }
            let takenAt = matchedDoses.first?.takenAtEpochSec ?? floorDivSec(rec.commitUtcMs)
            // P1-9: Single shared sentence formatter covering `doseUnknown == true` ("(amount not recorded)").
            let sentence = PendingDoseCommit.formatReceiptSummary(doses: matchedDoses)
            return OpenReceiptContract(
                stackCaptureId: rec.stackCaptureId,
                doseIds: rec.insertedDoseIds,
                takenAtEpochSec: takenAt,
                commitUtcMs: rec.commitUtcMs,
                undoDeadlineUtcMs: rec.undoDeadlineUtcMs,
                sentence: sentence,
                status: rec.status
            )
        }
        return OpenReceiptsResponse(receipts: items)
    }

    struct CommitDoseArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let draft: DoseDraftContract
        let draftHash: String
        let tapEpochMs: Int64
    }

    struct CommitDoseResponse: Encodable {
        let status: String
        let sentence: String
        let draftHash: String
        let doseId: String
        let receipt: StackConfirmReceipt
    }

    static func convertDraft(_ d: DoseDraftContract) throws -> PendingDoseDraft {
        let amount: PendingDoseAmount
        switch d.amount {
        case .known(let v, let unitRaw):
            guard let unit = DoseUnit(code: unitRaw) else { throw GooseSnapshotError.invalid("Unknown doseUnit '\(unitRaw)'") }
            amount = .known(value: v, unit: unit)
        case .unrecorded:
            amount = .unrecorded
        }
        let site: IntakeSiteDecision
        switch d.site {
        case .confirmed(let code, let src):
            guard let parsed = InjectionSite.fromCode(code) else {
                throw GooseSnapshotError.invalid("Unknown injectionSite '\(code)'")
            }
            guard let prov = InjectionSiteProvenance(rawValue: src.rawValue) else {
                throw GooseSnapshotError.invalid("Unknown injectionSiteSource '\(src.rawValue)'")
            }
            site = .confirmed(parsed, source: prov)
        case .notRecorded:
            site = .notRecorded
        }
        let lot: IntakeLotDecision
        switch d.lot {
        case .confirmed(let lid, let pid, let src):
            guard let prov = InjectionSiteProvenance(rawValue: src.rawValue) else {
                throw GooseSnapshotError.invalid("Unknown lot provenance '\(src.rawValue)'")
            }
            lot = .confirmed(lotId: lid, presetId: pid, source: prov)
        case .notRecorded:
            lot = .notRecorded
        }
        let when: PendingDoseWhen
        switch d.when {
        case .now: when = .now
        case .at(let ep): when = .at(epochSec: ep)
        }
        let slot = d.slot.map {
            PendingDoseSlotRef(
                scheduleId: $0.scheduleId,
                slotKey: $0.slotKey,
                programId: $0.programId,
                scheduleStepIndex: $0.scheduleStepIndex
            )
        }
        guard let route = Route.allCases.first(where: { $0.rawValue.caseInsensitiveCompare(d.route) == .orderedSame }) else {
            throw GooseSnapshotError.invalid("Unknown route '\(d.route)'")
        }
        guard let formulation = Formulation.allCases.first(where: { $0.rawValue.caseInsensitiveCompare(d.formulation) == .orderedSame }) else {
            throw GooseSnapshotError.invalid("Unknown formulation '\(d.formulation)'")
        }
        guard let fedState = FedState.allCases.first(where: { $0.rawValue.caseInsensitiveCompare(d.fedState) == .orderedSame }) else {
            throw GooseSnapshotError.invalid("Unknown fedState '\(d.fedState)'")
        }
        return PendingDoseDraft(
            requestId: d.requestId,
            compoundId: d.compoundId,
            compoundName: d.compoundName,
            amount: amount,
            route: route,
            formulation: formulation,
            fedState: fedState,
            site: site,
            lot: lot,
            when: when,
            slot: slot,
            note: d.note,
            overrideHalfLifeHours: d.overrideHalfLifeHours,
            zoneId: d.zoneId,
            takenFromVial: d.takenFromVial ?? false
        )
    }

    private static func commitDose(_ args: CommitDoseArgs) async throws -> CommitDoseResponse {
        let pkZone = try knownZone(args.zone, id: args.draft.zoneId)
        let nowSec = floorDivSec(args.tapEpochMs)
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: nowSec)
        defer { closeBeforeAnswering(store) }
        let draft = try convertDraft(args.draft)
        let requestId = draft.requestId.trimmingCharacters(in: .whitespacesAndNewlines)
        // Without it a tap that arrives twice is two doses.
        guard !requestId.isEmpty else { throw GooseSnapshotError.invalid("requestId") }
        // §5.1: Check idempotency BEFORE lot-size blockers so retrying the last dose of a depleted vial returns REPLAYED/UNDONE.
        if let replay = try await store.existingCommitReceipt(requestId: requestId, payloadHash: args.draftHash) {
            var savedDoses: [DoseEvent] = []
            for id in replay.insertedDoseIds {
                if let live = try await store.getDoseById(id) {
                    savedDoses.append(live)
                } else if let orig = try await store.originalDose(id) {
                    savedDoses.append(orig)
                }
            }
            let replaySentence = PendingDoseCommit.formatReceiptSummary(doses: savedDoses)
            return CommitDoseResponse(
                status: replay.status,
                sentence: replaySentence,
                draftHash: replay.payloadHash ?? args.draftHash,
                doseId: replay.insertedDoseIds.first ?? "",
                receipt: replay
            )
        }
        let lots = try await store.lots(for: [draft])
        let (customs, _, _, _) = try await mergedSpecs(store: store)
        // What is doubted about the vial was the preview's to say (`goose.doseCommitPreview`). The tap is made, so it stops nothing here.
        let result = PendingDoseCommit.make(draft, lots: lots, nowMs: args.tapEpochMs, zone: pkZone, customCompounds: customs,
                                            presets: try await store.listPresets(compoundId: nil), isTapped: true)
        let pending: PendingDoseCommit
        switch result {
        case .success(let p):
            pending = p
        case .failure(let blocked):
            throw blocked
        }
        guard pending.draftHash == args.draftHash else {
            throw BiohackStoreError.draftHashMismatch
        }
        let event = try pending.event(tapMs: args.tapEpochMs)
        let stackCaptureId = "commitcap:\(requestId)"
        let receipt = try await store.commitDoseWithReceipt(
            event,
            stackCaptureId: stackCaptureId,
            commitUtcMs: args.tapEpochMs,
            requestId: requestId,
            payloadHash: pending.draftHash
        )
        // R4 §5.2: On ALREADY_LOGGED slot collision, describe the EXISTING saved dose rather than the rejected incoming attempt.
        let responseSentence: String
        if receipt.status == "ALREADY_LOGGED", let existingId = receipt.insertedDoseIds.first,
           let existingDose = try await store.getDoseById(existingId) {
            responseSentence = PendingDoseCommit.formatReceiptSummary(doses: [existingDose])
        } else {
            responseSentence = pending.sentence()
        }
        return CommitDoseResponse(
            status: receipt.status,
            sentence: responseSentence,
            draftHash: pending.draftHash,
            doseId: receipt.insertedDoseIds.first ?? event.id,
            receipt: receipt
        )
    }

    // MARK: - biohack.commitDoseStack (Write Op)

    struct CommitDoseStackArgs: Decodable {
        /// A draft and the hash its preview showed, as `biohack.commitDose` takes one, with what a tap can hold besides.
        struct Item: Decodable {
            struct Words: Decodable {
                let amount: String
                let unit: String
            }
            struct Group: Decodable {
                let name: String
                let signature: String
            }
            let draft: DoseDraftContract
            let draftHash: String
            /// The dose's own id, when the form makes one from what the dose is, such as a check-in's coffee of 08:00. The same
            /// dose again is then left as it is, and named in `keptDoseIds`. Without it the id comes from the draft's `requestId`.
            let doseId: String?
            /// The amount in the user's own words, such as `2` `cups`. The draft's own amount is then `unrecorded`.
            let journalQuantity: Words?
            /// The named group this dose is saved in. Those with the same name and signature are one group. A due dose has none.
            let group: Group?
            /// The saved preset that was picked for a dose from no vial, such as 2 capsules of 500 mg. The count then goes down by
            /// as many as were taken. A dose from a vial has the preset of its vial, in the draft.
            let presetId: String?

            var ownId: String? { doseId.flatMap { $0.isEmpty ? nil : $0 } }
            /// The id its dose is saved under.
            var savedId: String { ownId ?? PendingDoseDraft.doseId(ofRequest: draft.requestId) }
            /// The preview's hash, and what it does not know of. Another group under the same request id is another save.
            var savedHash: String {
                var more: [String?] = [ownId, journalQuantity.map { "\($0.amount) \($0.unit)" }, group.map { "\($0.name) \($0.signature)" }]
                if let presetId { more.append("preset \(presetId)") }
                return more.contains { $0 != nil } ? "\(draftHash)#\(more.map { $0 ?? "" }.joined(separator: "#"))" : draftHash
            }
        }
        let dbPath: String?
        let zone: GooseZoneRecord?
        let items: [Item]
        /// One id for the whole save. Sending it again returns the first answer and stores nothing.
        let requestId: String
        let tapEpochMs: Int64
        /// The recipe that the stack is saved as, in the same write. It holds what these doses are.
        struct Recipe: Decodable {
            let id: String
            let name: String
        }
        let recipe: Recipe?
    }

    struct CommitDoseStackResponse: Encodable {
        let status: String
        let sentences: [String]
        let doseIds: [String]
        let receipt: StackConfirmReceipt
        /// The doses with an id of their own that were stored already, or that the user took away. Nothing was changed about them.
        var keptDoseIds: [String]?
    }

    /// Every dose or none, with one Undo: `biohack.undoStackBatch` with the receipt's `stackCaptureId`.
    private static func commitDoseStack(_ args: CommitDoseStackArgs) async throws -> CommitDoseStackResponse {
        let requestId = args.requestId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let first = args.items.first else { throw GooseSnapshotError.invalid("items") }
        guard !requestId.isEmpty else { throw GooseSnapshotError.invalid("requestId") }
        let pkZone = try knownZone(args.zone, id: first.draft.zoneId)
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: floorDivSec(args.tapEpochMs))
        defer { closeBeforeAnswering(store) }
        let payloadHash = args.items.map(\.savedHash).joined(separator: "|")
        // Before the lot checks, so a retry of a stack that emptied its vial is a replay and not `lotTooSmall`.
        if let replay = try await store.existingCommitReceipt(requestId: requestId, payloadHash: payloadHash) {
            var sentences: [String] = []
            for id in replay.insertedDoseIds {
                var saved = try await store.getDoseById(id)
                if saved == nil { saved = try await store.originalDose(id) }
                if let saved { sentences.append(PendingDoseCommit.formatReceiptSummary(doses: [saved])) }
            }
            // The hash holds that these are the first request's own items, so what it did not store is what it left alone.
            return CommitDoseStackResponse(status: replay.status, sentences: sentences, doseIds: replay.insertedDoseIds, receipt: replay,
                                           keptDoseIds: keptIds(args.items.map(\.savedId), by: replay))
        }
        let drafts = try args.items.map { try convertDraft($0.draft) }
        let lots = try await store.lots(for: drafts)
        let presets = try await store.listPresets(compoundId: nil)
        let (customs, _, _, _) = try await mergedSpecs(store: store)
        var commits: [PendingDoseCommit] = []
        for (index, (item, draft)) in zip(args.items, drafts).enumerated() {
            // As in `commitDose`: `biohack.stackShortfalls` says before the tap what is doubted about a vial.
            switch PendingDoseCommit.make(draft, lots: lots, nowMs: args.tapEpochMs, zone: pkZone, customCompounds: customs,
                                          presets: presets, isTapped: true) {
            case .success(let commit):
                guard commit.draftHash == item.draftHash else { throw BiohackStoreError.draftHashMismatch }
                commits.append(commit)
            case .failure(let blocked):
                throw DoseStackCommitError(index: index, compoundName: blocked.refusals.first?.compoundName ?? CompoundName.unknown, blocked)
            }
        }
        let events = try zip(args.items, commits).map { item, commit -> DoseEvent in
            var event = try commit.event(tapMs: args.tapEpochMs, doseId: item.ownId)
            if let words = item.journalQuantity {
                guard event.doseUnknown else { throw GooseSnapshotError.invalid("journalQuantity") }
                event.journalQuantity = try JournalQuantity(amount: words.amount, unit: words.unit)
            }
            if event.lotId == nil, let presetId = item.presetId { event.presetId = presetId }
            return event
        }
        let groups = try zip(args.items, events).compactMap { item, event in
            try item.group.map { (event.id, try StackRecipe(name: $0.name, signature: $0.signature)) }
        }
        let receipt = try await store.commitDoseStackWithReceipt(
            events, stackCaptureId: "stackcap:\(requestId)", commitUtcMs: args.tapEpochMs, requestId: requestId, payloadHash: payloadHash,
            recipe: try args.recipe.map {
                try StackRecipeRecord(id: $0.id, name: $0.name, of: events, savedAtSec: floorDivSec(args.tapEpochMs))
            },
            groups: Dictionary(groups, uniquingKeysWith: { first, _ in first }), ownIds: Set(args.items.compactMap(\.ownId)))
        let stored = Set(receipt.insertedDoseIds)
        return CommitDoseStackResponse(
            status: receipt.status,
            sentences: zip(events, commits).filter { stored.contains($0.0.id) }.map { event, commit in
                event.journalQuantity == nil ? commit.sentence() : PendingDoseCommit.formatReceiptSummary(doses: [event])
            },
            doseIds: receipt.insertedDoseIds, receipt: receipt, keptDoseIds: keptIds(events.map(\.id), by: receipt))
    }

    /// Those of a save's doses that its receipt did not store. Nil when it stored them all.
    private static func keptIds(_ ids: [String], by receipt: StackConfirmReceipt) -> [String]? {
        let kept = ids.filter { !receipt.insertedDoseIds.contains($0) }
        return kept.isEmpty ? nil : kept
    }
}
