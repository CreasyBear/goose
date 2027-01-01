import Foundation
import GooseAppState
import GooseCore
import GRDB
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import enum WhoopStore.CoreStoreError

/// One door for the Android screens into the shared code (Android parity plan 1.2): an operation name and its
/// arguments as a JSON object in, a JSON answer out, so a new screen adds an operation here instead of a JNI
/// function. Runs against the store the shadow session opened; `{"error": …}` when there is none.
package enum CoreCall {
    private struct SleepReadRequest: Decodable { let nightRef: NightRef? }

    /// Read-only RPCs that must never mutate `CoreDefaults` or SQLite state.
    package static let pureReadOps: Set<String> = benchOps.union([
        "battery.timeline", "biohack.programEditor", "sleep.editor",
        "sleep.checkWindow", "sleep.tonightNeed", "sleep.bedtime", "workout.readRunning", "workout.readRating", "live.read",
        "read.body", "read.heartRateZones", "read.nightOfDay", "read.usualRange", "read.historyRebuild", "read.scores", "read.nightsRecorded", "read.daysLeftOut", "read.workoutEnergy", "read.runningWorkoutEnergy",
        "read.weekBaselines",
        "read.chargeProvenance",
        "read.chargeProvenanceRange",
        "read.sleepProvenance",
        "read.sleepProvenanceRange",
        "read.sleepEpochs",
        "read.sleepRegularity",
        "read.sleepAbCompare",
        "read.sleepNapCandidates",
        "sleep.listOverrides",
        "workout.decoupling",
        "diagnostics.nightFunnels",
        "analysis.witness",
        "analysis.passLog",
        "analysis.background",
        "math.hrMax",
        "math.rest",
        "restMode.latest",
        "energy.burns",
        "food.daysInRange",
        "store.hrSamples",
        "store.hrBuckets",
        "store.hrBucketsForNights",
        "store.hrWindowStats",
        "store.timedSamples",
        "store.rrIntervals",
        "store.sensorSamples",
        "store.stepQuery",
        "store.meta",
        // R6-02b `GooseAppState` snapshot ops (`CoreGoose`): pure builders over the arguments, no store, no defaults.
        "goose.todayCore",
        "goose.substancesCore",
        "goose.doseDetailCore",
        "goose.foodDay",
        "goose.trends",
        "goose.spacetimeMicro",
        "goose.phaseLock",
        "goose.hardwareConsole",
        "goose.phaseLockNightCurves",
        "goose.spacetime36h",
        "goose.rrWindow",
        CoreV4OpName.gooseDoseCommitPreview,
        "goose.doseAmountCheck",
        "goose.doseUnitChange",
        "goose.injectedRoutes",
        "goose.syringeDraws",
        "goose.newCompoundAssumes",
        "goose.doseNights",
        CoreV4OpName.gooseVitalBands,
        "goose.foodTargets",
        "goose.checkinSummary",
        "biohack.snapshot24h",
        "biohack.overlay",
        "biohack.levelChoice",
        "biohack.compoundPlaces",
        "biohack.doseDetail",
        "biohack.doseDetailPaged",
        "biohack.channelCurveForBiologicalDay",
        "biohack.dueGroups",
        "biohack.doorBundle",
        "biohack.programHorizon",
        "biohack.programHorizonDraftPreview",
        "biohack.programOverview",
        "biohack.programResponseRollup",
        "biohack.adherenceCalendar",
        "biohack.vialLots",
        "biohack.vialDraft",
        "biohack.usableLots",
        "biohack.doseHabit", "biohack.doseUnits", "biohack.recipeDoses", "biohack.daySlots", "biohack.slotsFilledBy",
        "biohack.stackShortfalls",
        "biohack.doseVial",
        "biohack.undoList",
        "biohack.journalCopies",
        "biohack.journalHold", "biohack.journalFile", "biohack.journalIsOlder", "biohack.restoreHold",
        "biohack.siteRotation",
        "biohack.stackRecipes",
        "biohack.hasPendingRecovery",
        "biohack.twinRead",
        "biohack.listAllDoses",
        "biohack.doseExportPayloads",
        "biohack.vaultExport",
        "biohack.vaultOffer",
        "biohack.vialBench",
        "biohack.bloodworkVault",
        "biohack.journalRevision",
        "biohack.catalogRead",
        "biohack.doseRead",
        "biohack.doseRead.window",
        "biohack.recoveryRead",
        "biohack.unfinishedMealWrite", "biohack.journalHasEntries",
        "biohack.foodDoseSync.read",
        "biohack.noteRead",
        "biohack.scheduleRead",
        "biohack.programRead",
        "biohack.behaviourRead",
        "biohack.supplyRead",
        "biohack.trialRead",
        "biohack.metabolicRead",
        "biohack.archiveRead",
        "biohack.biomarkerRead",
        CoreV4OpName.biohackOpenReceipts,
        // The four PK ops that open the dose journal, as the nine above it do: `goose_biohack.sqlite` is the app's own
        // file (the Kotlin side hands it over for the call), never the core's store, and none of them writes a row.
        "biohack.caffeineAtBedtime",
        "biohack.caffeineOnBoard",
        "biohack.mealTiming",
        "biohack.dosePreview",
        "biohack.steadyState",
        "biohack.trialProtocolAdvice",
        "biohack.regimeShifts",
        "biohack.spo2Deviation",
        "capture.suggestions",
        "capture.dayHandles",
        // Reads the Android app may still make while its core-store latch is set (Kotlin `CoreRuntime.readsWhileLatched`).
        "storeFile.verify",
        "storeFile.foodRows",
        "storeFile.snapshot",
    ]).union(StoreRead.allCases.map(\.rawValue))

    #if NOOP_BENCH
    private static let benchOps: Set<String> = ["goose.benchSnapshot"]
    #else
    private static let benchOps: Set<String> = []
    #endif

    struct SeedSampleArgs: Decodable {
        /// The text of `spec/sample-person.json`.
        let json: String
        /// The sample's own journal, new and empty. The strap's store is the one that is open.
        let dbPath: String
        /// `file`: the day in the file, for a gate. `phone`: the file moved so that its day is today, up to now.
        let clock: String
        let nowEpochSec: Int64
        let zone: GooseZoneRecord
        let variant: String?
    }

    /// Fills the two empty stores of the sample from the one sample person, and answers what a phone keeps as a setting.
    private static func seedSample(_ args: SeedSampleArgs) async throws -> GooseSampleSettings {
        let clock: GooseSampleClock
        switch args.clock {
        case "file": clock = .file
        case "phone": clock = .phone(now: args.nowEpochSec, zone: args.zone.pkZone)
        default: throw GooseSnapshotError.invalid("clock")
        }
        let resolvedVariant: SampleVariant
        switch args.variant {
        case nil, "base":
            resolvedVariant = .base
        case "area5":
            resolvedVariant = .area5
        default:
            throw GooseSnapshotError.invalid("variant")
        }
        // Without its own path the journal beside the open store would be taken.
        guard !args.dbPath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw GooseSnapshotError.invalid("dbPath") }
        guard let (strap, _) = ShadowSession.storeAndPath else { throw GooseSnapshotError.invalid("the strap's store is not open") }
        let journal = try CoreBiohack.openStore(dbPath: args.dbPath, zone: args.zone.pkZone, nowEpochSec: args.nowEpochSec)
        defer { CoreBiohack.closeBeforeAnswering(journal) }
        return try await GooseSamplePerson.seed(
            json: args.json,
            journal: journal,
            strap: strap,
            clock: clock,
            variant: resolvedVariant
        )
    }

    private static func resolvedFoodLanguage(_ args: [String: Any]) -> String {
        let raw = (args["language"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() ?? ""
        let base = raw.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? ""
        return base == "de" ? "de" : "en"
    }

    package static func run(_ op: String, _ argsJSON: String) async -> String {
        // Reject retired namespaces before defaults, parsing, session lookup or writer admission.
        if op.hasPrefix("sql.") { return #"{"error":"unknownOp"}"# }
        // A pure call (`CorePk`, ADR-002): arithmetic over its arguments, before anything that could open a store or
        // touch the defaults. It never reaches `perform`, which needs a session.
        if op == "battery.timeline" { return CoreBatteryTimeline.run(argsJSON) }
        if op.hasPrefix(CorePk.prefix) { return CorePk.run(op, argsJSON) }
        // Whatever the shared code wrote to UserDefaults during the call reaches the disk (`CoreDefaults`).
        defer {
            if !pureReadOps.contains(op) { CoreDefaults.save() }
        }
        return await perform(op, argsJSON)
    }

    private static func perform(_ op: String, _ argsJSON: String) async -> String {
        #if NOOP_BENCH
        // R6-02a honest-floor latency bench (`CoreGooseBench`): pure, store-free; bench builds only, called from androidTest
        // and `NoopCoreCheck bench` (tools/perf/p07_main_thread.py refuses it in production Kotlin).
        if op == "goose.benchSnapshot" { return CoreGooseBench.run(argsJSON) }
        #endif
        // Internal JNI lifecycle hook: checkpoints & closes the process-shared Swift biohack store before Kotlin SQLite opens it.
        // Intentionally NOT in `pureReadOps` or `CoreV4OpName.admittedOps`.
        if op == CoreInternalLifecycleHook.releaseStore {
            return CoreBiohack.releaseCachedStore(argsJSON)
        }
        if op.hasPrefix("goose."), let answer = CoreGoose.run(op, argsJSON) { return answer }
        if op.hasPrefix("storePort.") { return await CoreStorePort.dispatch(op, json: argsJSON) }
        switch op {
        case "biohack.programEditor", "sleep.editor", "sleep.commit":
            return await editor(op, Data(argsJSON.utf8))
        case "read.weekBaselines":
            if Task.isCancelled {
                return weekBaselinesErrorJSON(.unavailable("cancelled"))
            }
            guard let request = try? JSONDecoder().decode(WeekBaselinesRequest.self, from: Data(argsJSON.utf8)) else {
                return weekBaselinesErrorJSON(.invalidArgument("invalid_request"))
            }
            let result = await GooseCore.weekBaselines(request)
            if Task.isCancelled {
                return weekBaselinesErrorJSON(.unavailable("cancelled"))
            }
            switch result {
            case .success(let reply):
                return CoreRead.json(reply)
            case .failure(let err):
                return weekBaselinesErrorJSON(err)
            }
        default:
            break
        }
        if op.hasPrefix("biohack."), let answer = await CoreBiohack.run(op, argsJSON) { return answer }
        if op == "core.seedSample" {
            return await CoreBiohack.decodeAndRun(argsJSON) { (input: SeedSampleArgs) in try await seedSample(input) }
        }
        if op == "tile.delta" {
            // A Today measure tile's change against the wearer's usual and its colour (`MeasureTileReading`).
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            let key = args["key"] as? String ?? ""
            let values = (args["values"] as? [NSNumber])?.map(\.doubleValue) ?? []
            struct Wire: Encodable { let delta: String?; let tone: String?; let summary: MeasureTileReading.Summary? }
            return CoreRead.json(Wire(delta: MeasureTileReading.delta(key: key, values: values),
                                      tone: MeasureTileReading.tone(key: key, values: values)?.rawValue,
                                      summary: MeasureTileReading.summary(key: key, values: values)))
        }
        let clock = ShadowSession.captureClock()
        if op == "momentum.day" {
            return CoreRead.json(["day": clock.logicalDayKey])
        }
        if op == "ble.strapChoice" {
            // Which strap a scan may take while the WHOOP entry names none (`StrapClaim`). Pure: the host
            // collects the advertisements and holds the timer, the rule lives in one place for both apps.
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            let heard = (args["heard"] as? [[String: Any]])?.map {
                HeardStrap(address: $0["address"] as? String ?? "", name: $0["name"] as? String,
                           rssi: ($0["rssi"] as? NSNumber)?.intValue ?? 0)
            } ?? []
            let choice = StrapClaim.choose(heard: heard.filter { !$0.address.isEmpty },
                                           claimed: args["claimed"] as? String)
            struct Wire: Encodable { let verdict: String; let address: String?; let choices: [HeardStrap] }
            return CoreRead.json(Wire(verdict: choice.verdict.rawValue, address: choice.address,
                                      choices: choice.choices))
        }
        if op == "core.setResources" {
            // Validate the protocol asset before any notification can reach the collector. Android has no
            // SwiftPM bundle; asking Bundle.module on the first bonded event otherwise terminates the app.
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            let configuration = ShadowSession.beginResourceInstall(sampleNowMs: (args["sampleClockNowMs"] as? NSNumber)?.int64Value)
            guard let dir = args["dir"] as? String else { return #"{"error":"resourceDirectoryMissing"}"# }
            // Foundation finds Application Support and UserDefaults' file under HOME, which an Android app process
            // lacks; the coach keeps its conversations and settings there.
            if let home = args["home"] as? String, !home.isEmpty {
                setenv("HOME", home, 1)
                setenv("XDG_DATA_HOME", home + "/share", 1)
                setenv("XDG_CONFIG_HOME", home + "/config", 1)
                // Foundation does not create the folder its UserDefaults file goes in, and drops every write
                // without one; and a store made before HOME was set would keep its old path.
                for dir in ["/share", "/config"] {
                    try? FileManager.default.createDirectory(atPath: home + dir, withIntermediateDirectories: true)
                }
                CoreDefaults.load(from: URL(fileURLWithPath: home + "/config/defaults.plist"))
            }
            if args["tzId"] != nil || args["tzOffsetSec"] != nil || args["transitions"] != nil {
                applyTimeZoneArgs(args)
            }
            let directory = URL(fileURLWithPath: dir)
            do {
                try installSchema(from: directory.appendingPathComponent("whoop_protocol.json"))
                FoodCatalog.resourceDirectory = directory
                FoodCatalog.nameLanguage = resolvedFoodLanguage(args)
                await FoodCatalog.shared.invalidateNameCache()
                // The wearer's language for the text the shared code writes; none keeps the English source.
                CoreLocalization.load((args["l10n"] as? String).map { URL(fileURLWithPath: $0) })
                ShadowSession.finishResourceInstall(configuration)
                return #"{"ok":true}"#
            } catch {
                return #"{"error":"protocolSchemaUnavailable"}"#
            }
        }
        if op == "core.setTimeZone" {
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            applyTimeZoneArgs(args)
            // What happened before a journey stays on the day of the place where it happened. A store that opens later notes it then.
            if HostTimeZone.isConfigured, let store = ShadowSession.storeAndPath?.store { await ZoneHistory.follow(in: store) }
            struct Wire: Encodable { let ok: Bool; let tzId: String; let offsetSec: Int }
            return CoreRead.json(Wire(ok: true, tzId: HostTimeZone.currentIdentifier,
                                      offsetSec: HostTimeZone.currentOffsetSec()))
        }
        if op == "shadow.devices" {
            // The active strap and every registered WHOOP (archived ones too), from Android's device registry;
            // without "registered" only the active strap moves.
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            ShadowSession.setDevices(activeDeviceId: args["active"] as? String ?? "",
                                     registeredWhoopIds: args["registered"] as? [String])
            return #"{"ok":true}"#
        }
        if op == "core.setLanguage" {
            // A language picked in Settings, applied without a restart.
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            FoodCatalog.nameLanguage = resolvedFoodLanguage(args)
            await FoodCatalog.shared.invalidateNameCache()
            CoreLocalization.load((args["l10n"] as? String).map { URL(fileURLWithPath: $0) })
            return #"{"ok":true}"#
        }
        switch op {
        case "capture.suggestions", "capture.quickLog", "capture.undo", "capture.nudgeTime", "capture.dayHandles":
            guard let reader = ShadowSession.reader else { return #"{"error":"noStore"}"# }
            return await CoreCapture.run(op, json: argsJSON, reader: reader)
        case "write.ingestBatch", "write.importHealthDay", "write.sleepMutation", "write.custody":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreWrite.run(op, json: argsJSON, store: store)
        case "clock.answer": return await CoreDataOps.clockAnswer(argsJSON, store: ShadowSession.storeAndPath?.0)
        case "history.aboutNothing": return CoreDataOps.aboutNothing(argsJSON)
        case "strapAlarm": return CoreStrapAlarm.run(argsJSON)
        case "history.importFrames", "live.storeReadings", "live.storeFrames":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreDataOps.run(op, json: argsJSON, store: store)
        case "sleep.writeSessions", "sleep.deleteSession", "sleep.writeDismissals", "sleep.deleteDismissal",
             "sleep.delete", "sleep.undoDelete":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreSleepActions.mutate(op, json: argsJSON, store: store)
        case "sleep.confirmWake", "sleep.clearWakeConfirm", "sleep.mergeSplit", "sleep.unmergeSplit", "sleep.listOverrides":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreSleepActions.run(op, json: argsJSON, store: store)
        default: break
        }
        if op == "workout.decoupling" { return CoreRead.workoutDecoupling(argsJSON) }
        let parsedArgs = try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]
        if op.hasPrefix("read.sleep"), pureReadOps.contains(op), parsedArgs == nil {
            return #"{"error":"invalid arguments"}"#
        }
        let args = parsedArgs ?? [:]
        if op == "math.hrMax" {
            // The HRmax every Android surface shows and scores with: the pass's own resolver. With a session open it reads
            // the store off the main actor, as `read.dayEffort` does (on Android the main actor is the UI thread); with
            // none, the main-actor variant reads only the in-memory host mirror, no SQLite.
            let o = (args["hrMaxOverride"] as? NSNumber)?.intValue ?? 0, a = (args["age"] as? NSNumber)?.intValue ?? 0
            let r: MaxHeartRate.Resolved
            if let store = ShadowSession.storeAndPath?.store {
                do { r = try CoreAnalysis.passHRmax(overrideBpm: o, age: a, storedLevel: store.getThrowing(MaxHeartRate.measuredLevelKey)) }
                catch { return #"{"error":"storeFailed"}"# }
            } else { r = await CoreAnalysis.passHRmax(overrideBpm: o, age: a) }
            struct Wire: Encodable { let bpm: Int; let source: String }
            return CoreRead.json(Wire(bpm: r.wholeBpm, source: r.source.rawValue))
        }
        if op.hasPrefix("math."), let answer = CoreMath.run(op, args) { return answer }
        // The Roadmap page needs no store and no session: it reads two files from the repository.
        if op.hasPrefix("project."), let answer = await CoreProject.run(op, args, clock: ShadowSession.sessionClock) { return answer }
        if op.hasPrefix("donation."), let answer = await CoreDonation.run(op, args, clock: ShadowSession.sessionClock) { return answer }
        func string(_ k: String) -> String { args[k] as? String ?? "" }
        func int(_ k: String, _ fallback: Int) -> Int { (args[k] as? NSNumber)?.intValue ?? fallback }
        func ok(_ done: Bool) -> String { done ? #"{"ok":true}"# : #"{"ok":false}"# }
        switch op {
        case "device.deleteData":
            // "Delete this device's data" and "Forget": the core's copy goes first, as `DeviceRegistry.forget`
            // does on Apple, so a failure leaves both stores holding the device.
            let id = string("id")
            guard !id.isEmpty else { return #"{"error":"invalid"}"# }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            do { try await store.deleteAllData(deviceId: id); return #"{"ok":true}"# }
            catch { return #"{"error":"deleteFailed"}"# }
        case "sleep.editBase":
            // A night as it stood before its first hand edit (window and stages), so every later edit is cut from
            // the original and setting the old times back restores it. Written once unless `overwrite`; `clear` removes it; `value` absent reads it.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let key = "sleep.editBase.v1:\(string("deviceId")):\(int("startTs", 0))"
            if args["clear"] as? Bool == true { store.setCoreHostState(nil, forKey: key); return ok(true) }
            if let value = args["value"] as? String {
                // Kept once, unless the row was never edited (then the row as stored is the original).
                if args["overwrite"] as? Bool == true || store.coreHostStateString(forKey: key) == nil {
                    store.setCoreHostState(value, forKey: key)
                }
                return ok(true)
            }
            return CoreRead.json(["value": store.coreHostStateString(forKey: key)])
        case "diagnostics.nightFunnels":
            guard let window = try? JSONDecoder().decode(CoreNightFunnels.Window.self, from: Data(argsJSON.utf8)) else {
                return #"{"error":"invalidWindow"}"#
            }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            do { return CoreRead.json(try await CoreNightFunnels.read(window, store: store)) }
            catch { return #"{"error":"nightFunnelsFailed"}"# }
        case "nap.evaluate":
            // Android's nap review card (CORE-ONLY-PLAN, decision 6): the core's NapDetector over the strap's
            // gravity and heart rate in [from, to], with the wearer's settings.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let id = string("deviceId"), from = int("from", 0), to = int("to", 0)
            let gravity = (try? await store.gravitySamples(deviceId: id, from: from, to: to, limit: 200_000)) ?? []
            let hr = (try? await store.hrSamples(deviceId: id, from: from, to: to, limit: 200_000)) ?? []
            let config = NapDetector.Config(
                enabled: args["enabled"] as? Bool ?? false, minNapMinutes: int("minNapMinutes", 20),
                maxNapMinutes: int("maxNapMinutes", 90),
                stillThresholdG: (args["stillThresholdG"] as? NSNumber)?.doubleValue ?? 0.08,
                hrSettleMarginBpm: int("hrSettleMarginBpm", 8),
                smoothWindowSeconds: (args["smoothWindowSeconds"] as? NSNumber)?.doubleValue ?? 120)
            let resting = (args["restingHr"] as? NSNumber)?.intValue
            let d = NapDetector.evaluate(gravity: gravity, hr: hr, restingHr: resting, config: config)
            struct Wire: Encodable {
                let verdict: String; let gravityRows: Int
                let start: Int?; let end: Int?; let meanHr: Int?; let confidence: Double?
                /// The share of its minutes with a reading, and why `meanHr` is missing.
                let heartRatePercent: Int?; let meanHrMissing: MissingFigure?
            }
            let missing = d.candidate.flatMap { $0.meanHr == nil ? MeasuredEnough.whyNoAverage(percent: $0.heartRatePercent) : nil }
            return CoreRead.json(Wire(verdict: d.verdict.rawValue, gravityRows: gravity.count,
                                      start: d.candidate?.start, end: d.candidate?.end,
                                      meanHr: d.candidate?.meanHr, confidence: d.candidate?.confidence,
                                      heartRatePercent: d.candidate?.heartRatePercent, meanHrMissing: missing))
        case "import.file":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreImport.run(kind: string("kind"), path: string("path"), deviceId: string("deviceId"), store: store)
        // The app's reads of the live core store, on the core's own SQLite (`CoreStoreFile`); no session needed.
        case "storeFile.snapshot": return CoreStoreFile.snapshot(args)
        case "storeFile.verify": return CoreStoreFile.verify(args)
        case "storeFile.foodRows": return CoreStoreFile.foodRows(args)
        case let hydratedOp where CoreHydratedStore.ops.contains(hydratedOp):
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreHydratedStore.run(hydratedOp, args: args, store: store)
        case "store.adoptRoom":
            // Android without Room (CORE-ONLY-PLAN): a live install's Room file, copied into the core once. The
            // tombstone tables merge into the defaults lists the shared code reads.
            let path = string("path")
            guard path.hasPrefix("/") else { return #"{"error":"invalid"}"# }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            do {
                let report = try await store.adoptRoomStore(atPath: path)
                CoreBackup.applyTombstones(report, replacing: false)
                struct Wire: Encodable { let ok: Bool; let roomVersion: Int?; let copied: [String: Int]; let skipped: [String: String] }
                return CoreRead.json(Wire(ok: true, roomVersion: report.roomVersion, copied: report.copiedRows,
                                          skipped: report.skipped))
            } catch RoomStoreAdoption.AdoptionError.notRoom {
                return #"{"error":"notRoom"}"#
            } catch {
                return CoreRead.json(["error": "adoptFailed", "detail": error.localizedDescription])
            }
        case "device.reKey":
            let from = string("from"), to = string("to")
            guard !from.isEmpty, !to.isEmpty else { return #"{"error":"invalid"}"# }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            do { try await store.reKeyDeviceData(from: from, to: to); return #"{"ok":true}"# }
            catch { return #"{"error":"reKeyFailed"}"# }
        case "device.setActive":
            let id = string("id")
            guard !id.isEmpty else { return #"{"error":"invalid"}"# }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let now = (args["now"] as? NSNumber)?.intValue
            do {
                let promoted = try await CoreStorePort(store: store).promote(id, pin: nil, now: now).promoted
                return promoted ? #"{"ok":true}"# : #"{"error":"notFound"}"#
            } catch {
                return #"{"error":"setActiveFailed"}"#
            }
        case "device.whoopMergeOffer":
            // One WHOOP entry: whether extra WHOOP entries can be folded in, and which strap stays
            // connected. The rule is `WhoopRowFold.keeper`, the same one the Apple Devices screen asks.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            struct Wire: Encodable { let needed: Bool; let keeperId: String?; let keeperName: String?; let identityFrom: String? }
            do {
                let offer = try store.deviceRegistry.whoopFoldOffer()
                return CoreRead.json(Wire(needed: offer.needed, keeperId: offer.keeperId,
                                          keeperName: offer.keeperName, identityFrom: offer.identityFrom))
            } catch { return #"{"error":"offerFailed"}"# }
        case "device.whoopMergeBind":
            // Step 1 of the merge: the canonical row adopts the keeper's strap BEFORE any row moves, so
            // the live link can be re-targeted and nothing is written under an id being emptied.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let identity = args["identityFrom"] as? String
            do {
                try await Task.detached { try store.bindWhoopFold(identityFrom: identity) }.value
                return #"{"ok":true}"#
            } catch { return #"{"error":"bindFailed"}"# }
        case "device.whoopMergeStep":
            // One chunk of the merge. A chunk at a time rather than one call with a progress closure,
            // which cannot cross this bridge; `done` says when to stop asking. Interrupting between
            // steps is safe, the next step continues.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let identity = args["identityFrom"] as? String
            let chunk = max(1, int("chunk", WhoopRowFold.defaultChunkSize))
            struct Wire: Encodable { let moved: Int; let done: Bool }
            do {
                let step = try await Task.detached(priority: .utility) {
                    try store.foldWhoopStep(identityFrom: identity, chunkSize: chunk)
                }.value
                return CoreRead.json(Wire(moved: step.moved, done: step.done))
            } catch { return #"{"error":"mergeFailed"}"# }
        case "device.whoopTakeOver":
            // One WHOOP entry at pairing: the strap that replaces the previous one takes over the
            // canonical row instead of becoming a second card.
            let peripheralId = string("peripheralId")
            guard !peripheralId.isEmpty else { return #"{"error":"invalid"}"# }
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            struct Wire: Encodable { let took: Bool; let retarget: Bool }
            do {
                let outcome = try store.takeOverWhoopEntry(peripheralId: peripheralId,
                                                           model: string("model"),
                                                           nickname: args["nickname"] as? String,
                                                           makeActive: args["makeActive"] as? Bool ?? false)
                return CoreRead.json(Wire(took: outcome.took, retarget: outcome.needsRetarget))
            } catch { return #"{"error":"takeOverFailed"}"# }
        case "prefs.read": return CorePrefs.readJSON()
        case "prefs.write": return ok(CorePrefs.write(key: string("key"), value: args["value"]))
        case "analysis.background":
            // The app went to the background or came to the front; in front, a post-offload pass put off in the
            // background runs now, as Apple settles its debt on the next foreground.
            if let owed = CoreAnalysis.Background.set(background: args["background"] as? Bool ?? true) {
                ShadowSession.send(.analyze(owed.profile, owed.settings, days: owed.days))
            }
            return #"{"ok":true}"#
        case "analysis.passLog":
            // The daily pass's own strap-log lines since the last call, for the Android strap log.
            return CoreRead.json(["lines": CoreAnalysis.PassLog.drain()])
        default: break
        }
        guard let reader = ShadowSession.reader else { return #"{"error":"noStore"}"# }
        let store = reader.store
        if let answer = await CoreRecordOps.run(op, args: args, reader: reader, store: store) { return answer }
        if op.hasPrefix("input.") || op.hasPrefix("lanes.") { return await CoreUserInputs.run(op, json: argsJSON, store: store) }
        if op.hasPrefix("undo.") { return await CoreUndoOps.run(op, json: argsJSON, store: store) }
        if op.hasPrefix("ecg.") { return await CoreEcg.run(op, args: args, store: store) }
        if op.hasPrefix("food.plan") { return await CoreDietPlan.run(op, args: args, store: store, reader: reader) }
        if op.hasPrefix("food.") { return await CoreFood.run(op, args: args, store: store) }
        if let answer = await CoreScoreOps.run(op, args: args, reader: reader, store: store, snapshot: clock) { return answer }
        switch op {
        case "diagnostics.skinTempBackfill":
            // #1853: the Test Centre's on-demand fill of NULL skin-temperature absolutes, as Apple runs it.
            let result = await SkinTempBackfillWalker(store: store).runBackfill()
            return CoreRead.json(["line": result.summary, "filled": "\(result.filledCount)"])
        case "stress.day":
            return CoreRead.json(await CoreStress.day(reader: reader,
                                                      personalBaseline: args["personal"] as? Bool ?? false,
                                                      day: args["day"] as? String, now: clock.instant))
        case "stress.fingerprint":
            return CoreRead.json(["fingerprint": await CoreStress.fingerprint(reader: reader, now: clock.instant)])
        case "read.sleepEpochs":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            let startOpt = (args["start"] as? NSNumber)?.intValue
            let feats = (args["features"] as? NSNumber)?.intValue == 1 || (args["features"] as? Bool) == true
            guard let request = try? JSONDecoder().decode(SleepReadRequest.self, from: Data(argsJSON.utf8))
            else { return CoreRead.json(["error": "invalid nightRef"]) }
            do {
                return CoreRead.json(try await CoreRead.sleepEpochs(day: day, startTs: startOpt,
                    includeFeatures: feats, nightRef: request.nightRef, reader: reader))
            } catch {
                return CoreRead.json(["error": "sleep data unavailable"])
            }
        case "read.sleepAbCompare":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            let methods = args["methods"] as? [String] ?? []
            return CoreRead.json(await CoreRead.sleepAbCompare(day: day, methods: methods, reader: reader))
        case "restMode.latest", "restMode.sync", "restMode.close":
            guard argsJSON.utf8.count <= 512, args["priorClosedMs"] == nil,
                  let owner = SleepOverrideDevice(reader.activeDeviceId),
                  string("deviceToken") == owner.token else { return #"{"error":"invalidArguments"}"# }
            let record: SleepOverrideDevice.RestWindow?
            do {
                _ = try SleepActionJSON.validatedWakeEpochMs(argsJSON)
                record = op == "restMode.sync" ? try JournalRead.restWindow(argsJSON, owner: owner) : nil
            } catch { return #"{"error":"invalidArguments"}"# }
            do {
                if op == "restMode.latest" {
                    return try JournalRead.latestRestWindow(store: store, owner: owner, now: clock.instant).map(CoreRead.json) ?? "{}"
                }
                try JournalRead.updateRestWindow(store: store, owner: owner, record: record, now: ShadowSession.commitInstant())
                return ok(true)
            } catch { return #"{"error":"storeFailed"}"# }
        case "journal.insertIfAbsent":
            struct Request: Decodable {
                let source, day, question: String
                let answeredYes: Bool
                let expectedOwner, journalCatalog: String?
            }
            guard let r = try? JSONDecoder().decode(Request.self, from: Data(argsJSON.utf8)),
                  r.source == JournalRead.nativeSource, ChargeProvenanceKeys.isoEpochDay(r.day) != nil,
                  !JournalRead.normalize(r.question).isEmpty else { return #"{"error":"invalidArguments"}"# }
            guard r.expectedOwner == nil || r.expectedOwner == reader.activeDeviceId else { return #"{"error":"ownerChanged"}"# }
            let aliases: [String: String]
            if let raw = r.journalCatalog {
                guard let items = try? JSONDecoder().decode([JournalCatalogItem].self, from: Data(raw.utf8))
                else { return #"{"error":"invalidArguments"}"# }
                aliases = JournalCatalogStore.aliasMap(items)
            } else { aliases = [:] }
            do {
                return CoreRead.json(["inserted": try await store.insertDefaultIfAbsent(
                    deviceId: r.source, day: r.day, question: r.question, answeredYes: r.answeredYes,
                    importedSources: reader.sourceIDs(for: .imported).map(\.value), aliases: aliases)])
            } catch { return #"{"error":"journalWriteFailed"}"# }
        case "analysis.witness": return CoreRead.json(ShadowSession.analysisWitness)
        case "journal.day", "journal.impactDays":
            let fallbackDay = clock.logicalDayKey
            let singleDay = string("day").isEmpty ? fallbackDay : string("day")
            let fromDay = string("from").isEmpty ? singleDay : string("from")
            let toDay = string("to").isEmpty ? fromDay : string("to")
            let entries: [JournalEntry]
            do {
                let read = op == "journal.impactDays" ? JournalRead.impactEntries : JournalRead.entriesThrowing
                entries = try await read(reader, fromDay, toDay, [:], [:])
            } catch { return #"{"error":"journalReadFailed"}"# }
            struct Wire: Encodable { let day: String; let from: String; let to: String; let entries: [JournalEntry] }
            return CoreRead.json(Wire(day: singleDay, from: fromDay, to: toDay, entries: entries))
        case "analysis.rescoreAfterEdit":
            let day = string("day").isEmpty ? clock.logicalDayKey : string("day")
            let days = int("days", 21)
            let effectiveDays = CoreAnalysis.rescoreEditDays(day: day, minimumDays: days)
            let profile = CoreAnalysis.loadLastProfile(from: store)
            let settings = CoreAnalysis.editSettings(from: store)
            let done = await ShadowSession.enqueueAnalysisAsync(
                owner: reader.activeDeviceId,
                profile: profile,
                settings: settings,
                days: effectiveDays
            )
            struct Wire: Encodable { let ok: Bool; let day: String }
            return CoreRead.json(Wire(ok: done, day: day))
        case "db.integrityCheck":
            guard let (_, dbPath) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            var walCheckpointed = false
            do {
                try await store.checkpointWAL()
                walCheckpointed = true
            } catch {
                walCheckpointed = false
            }
            let complaint: String? = (dbPath == ":memory:" || dbPath.isEmpty)
                ? nil
                : DatabaseIntegrity.quickCheckFailure(atPath: dbPath)
            let integrity = complaint ?? "ok"
            struct Wire: Encodable { let ok: Bool; let integrity: String; let walCheckpointed: Bool }
            return CoreRead.json(Wire(ok: complaint == nil, integrity: integrity, walCheckpointed: walCheckpointed))
        case "storage.compactColdHours":
            let olderThanDays = int("olderThanDays", 14)
            let maxHoursPerRun = int("maxHoursPerRun", 48)
            let nowSec = (args["nowSec"] as? NSNumber)?.int64Value ?? clock.epochSeconds
            do {
                let report = try await store.compactColdHours(
                    olderThanDays: olderThanDays,
                    maxHoursPerRun: maxHoursPerRun,
                    nowSec: nowSec
                )
                struct Wire: Encodable {
                    let ok: Bool
                    let hoursCompacted: Int
                    let hotRowsDeleted: Int
                    let compressedBytes: Int
                }
                return CoreRead.json(Wire(
                    ok: true,
                    hoursCompacted: report.hoursCompacted,
                    hotRowsDeleted: report.hotRowsDeleted,
                    compressedBytes: report.compressedBytes
                ))
            } catch {
                struct ErrWire: Encodable { let ok: Bool; let error: String }
                return CoreRead.json(ErrWire(ok: false, error: error.localizedDescription))
            }
        case "body.snapshot":
            // Windows past a century would push the day keys out of `Int` and trap; clamp them at the boundary.
            let window = { (k: String, fallback: Int) in min(max(int(k, fallback), 0), 36_500) }
            return CoreRead.json(await CoreBody.snapshot(reader: reader, days: window("days", 120),
                comparisonDays: window("comparisonDays", 42), equation: NavyEquation(rawValue: string("equation"))))
        case "body.rows":
            let values = ((args["values"] as? [String: Any]) ?? [:]).compactMapValues { ($0 as? NSNumber)?.doubleValue }
            let epoch = (args["takenAt"] as? NSNumber)?.doubleValue ?? clock.instant.timeIntervalSince1970
            return CoreRead.json(CoreBody.rows(values: values, deviceId: string("deviceId"),
                                               takenAt: Date(timeIntervalSince1970: epoch), note: args["note"] as? String))
        case "body.logWeight":
            guard let kg = (args["kg"] as? NSNumber)?.doubleValue else { return #"{"error":"invalid"}"# }
            let epoch = (args["takenAt"] as? NSNumber)?.doubleValue ?? ShadowSession.commitInstant().timeIntervalSince1970
            return ok(await CoreBody.logWeight(store: store, kg: kg, at: Date(timeIntervalSince1970: epoch), note: args["note"] as? String))
        case "body.deleteWeight":
            return ok(await CoreBody.deleteWeight(store: store, id: string("id")))
        case "energy.plan":
            let settings = CoreEnergyPlan.settings(args)
            return CoreRead.json(await CoreEnergyPlan.plan(reader: reader, settings: settings,
                activity: ActivityLevel(rawValue: string("activity")) ?? .light,
                targetKgPerWeek: (args["targetKgPerWeek"] as? NSNumber)?.doubleValue ?? 0, now: clock.instant))
        case "charge.usualRange":
            // A Charge driver's usual range (`DriverUsualRange`): the middle half of the nights before, the night placed
            // on a 0 to 100 track. `null` under seven nights, where the row keeps its single usual value.
            let before = ((args["before"] as? [Any]) ?? []).compactMap { ($0 as? NSNumber)?.doubleValue }
            guard let value = (args["value"] as? NSNumber)?.doubleValue,
                  let q = DriverUsualRange.middleHalf(before) else { return "null" }
            let placed = DriverUsualRange.place(value, low: q.low, high: q.high)
            return CoreRead.json(["low": q.low, "high": q.high, "position": placed.position,
                                  "bandLow": placed.band.lowerBound, "bandHigh": placed.band.upperBound])
        case "metric.detailInsights":
            // A measure's detail page (`MetricDetailInsights`): statistics, change and correlations over the window
            // the page shows. Series arrive as [[day, value], ...].
            func points(_ name: String) -> [(day: String, value: Double)] {
                ((args[name] as? [[Any]]) ?? []).compactMap { pair in
                    guard pair.count == 2, let day = pair[0] as? String, let value = (pair[1] as? NSNumber)?.doubleValue
                    else { return nil }
                    return (day, value)
                }
            }
            return CoreRead.json(await CoreMetricDetail.insights(reader: reader, catalogKey: string("key"),
                catalogSource: string("source"), series: points("series"), windowed: points("windowed"),
                isAll: (args["isAll"] as? Bool) ?? false, revision: int("revision", 0)))
        case "read.resolvedSeries":
            // `Repository.resolvedSeries`: one metric across every compatible source, first candidate wins per day.
            let r = await MetricResolver.resolve(store: reader.store, key: string("key"), preferredSource: string("source"),
                                                 actualWhoopSource: string("whoopSource"), from: string("from"), to: string("to"),
                                                 suppressedSleepWakeDays: Set(args["suppressedWakeDays"] as? [String] ?? []))
            return CoreRead.json(CoreRead.ResolvedSeries(r))
        case "read.metricSeries":
            // One source's stored series verbatim, as `WhoopStore.metricSeries` holds it. These stored reads answer
            // `null` when the store throws, so Android reads Room instead of showing an empty list (`stored`).
            return await stored { try await reader.store.metricSeries(deviceId: string("deviceId"), key: string("key"),
                                                                      from: string("from"), to: string("to")) }
        case "read.metricKeys":
            return await stored { try await reader.store.metricKeys(deviceId: string("deviceId")) }
        case "read.metricCount":
            return await stored {
                let count = try await reader.store.metricSeriesKeyCount(deviceId: string("deviceId"), key: string("key"))
                return ["count": count]
            }
        case "read.appleDaily":
            return await stored { try await reader.store.appleDaily(deviceId: string("deviceId"), from: string("from"), to: string("to")) }
        case "read.dailyMetrics":
            return await stored { try await reader.store.dailyMetrics(deviceId: string("deviceId"), from: string("from"), to: string("to")) }
        case "read.labMarkers":
            // The Lab Book's readings for one category, as Apple's `LabBookView` reads them.
            return await stored { try await reader.store.labMarkers(deviceId: string("deviceId"), category: string("category")) }
        case "read.sleepSessions":
            // `StoreReader.unionSleepSessions` and its computed twin: every block of the union with near-identical
            // nights collapsed, naps kept, as `Repository` reads them for the Sleep screens.
            let from = int("from", 0), to = int("to", Int(clamping: clock.epochSeconds)), limit = int("limit", 4000)
            let sessions = int("computed", 0) == 1
                ? await reader.unionComputedSleepSessions(from: from, to: to, limit: limit)
                : await reader.unionSleepSessions(from: from, to: to, limit: limit)
            return CoreRead.json(["sessions": sessions])
        case "read.habitualMidsleep":
            // `Repository.habitualMidsleepSec`: the learned habitual midsleep, nil during the cold start (#547).
            let value = await reader.habitualMidsleepSec(from: int("from", 0), to: int("to", Int(clamping: clock.epochSeconds)),
                                                         offsetSec: int("offsetSec", clock.offsetSeconds))
            return CoreRead.json(CoreRead.OptionalValue(value: value))
        case "export.route":
            return await CoreRouteExport.run(args, reader: reader)
        case "read.workouts":
            return CoreRead.json(await CoreRead.workouts(days: (args["days"] as? Int) ?? 4000,
                                                         dismissed: args["dismissedWorkouts"] as? [String] ?? [], reader: reader))
        case "energy.burns":
            let burns = await CoreEnergyDetail.burns(reader: reader, settings: CoreEnergyPlan.settings(args),
                                                     from: string("from"), to: string("to"), now: clock.instant)
            // Label the open bar with the same instant the shared summaries just used.
            struct Window: Encodable {
                let today: String
                let cutoffSec: Int64
                let burns: [CoreEnergyDetail.DailyBurn]
            }
            return CoreRead.json(Window(today: GooseDay(of: clock.instant).iso, cutoffSec: clock.epochSeconds, burns: burns))
        case "energy.detail":
            return CoreRead.json(await CoreEnergyDetail.read(reader: reader, settings: CoreEnergyPlan.settings(args),
                                                             day: string("day"), comparison: string("comparison"), now: clock.instant))
        case "energy.switchFormula":
            // Append-only, as `EnergyPlanStore.switchFormula` does on Apple: the switch applies from today.
            guard let formula = BasalFormula(rawValue: string("formula")) else { return #"{"error":"invalid"}"# }
            let next = BmrFormulaLog.decode(string("log")).appending(formula, effectiveFrom: clock.civilDayKey)
            return CoreRead.json(["log": next.encodedJSON()])
        case "energy.recordIntake":
            guard let kcal = (args["kcal"] as? NSNumber)?.doubleValue else { return #"{"error":"invalid"}"# }
            return ok(await CoreEnergyPlan.recordIntake(store: store, kcal: kcal))
        case "health.planExports", "health.commitExports", "health.invalidateExports":
            return await CoreHealthExport.run(op, args: args, store: store, versionFloor: Int(clamping: clock.epochSeconds))
        case "healthConnect.workoutHeartRate":
            // Health Connect sessions' heart rate, filed by the minute beside each session, then their Effort from
            // the shared fill (`WorkoutHeartRateFills.fillHealthConnect`), as iOS fills Apple Health's workouts.
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? 0
            var starts: [Int] = []
            for w in args["workouts"] as? [[String: Any]] ?? [] {
                guard let start = (w["startTs"] as? NSNumber)?.intValue, let sport = w["sport"] as? String else { continue }
                starts.append(start)
                let samples = (w["samples"] as? [[NSNumber]] ?? []).compactMap { p in
                    p.count == 2 ? (ts: p[0].intValue, bpm: p[1].doubleValue) : nil
                }
                try? await WorkoutHeartRateFills.fileHealthConnectMinutes(store: store, startTs: start, sport: sport, samples: samples)
            }
            guard let lo = starts.min(), let hi = starts.max() else { return #"{"filled":0}"# }
            let outcome = (try? await WorkoutHeartRateFills.fillHealthConnect(reader: reader, from: lo, to: hi, maxHR: maxHR)) ?? .untouched
            return #"{"filled":\#(outcome.filled)}"#
        case "cycle.read":
            // The cycle page from the reading the iPhone runs (`CycleReading.swift`): phase, snapshot, pattern, log.
            return CoreRead.json(await CoreCycle.read(reader: reader, showFertile: (args["showFertile"] as? Bool) ?? true,
                learning: (args["learning"] as? Bool) ?? false,
                dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? []))
        case "cycle.phase":
            guard let phase = await CoreCycle.phase(reader: reader) else { return "null" }
            return CoreRead.json(phase)
        case "cycle.saveLog":
            // Today's notes, and a new period start when flow begins with none in the last ten days.
            let decoder = JSONDecoder()
            func day(_ k: String) -> CoreCycle.LogDay? {
                (args[k] as? [String: Any]).flatMap { try? JSONSerialization.data(withJSONObject: $0) }
                    .flatMap { try? decoder.decode(CoreCycle.LogDay.self, from: $0) }
            }
            guard let log = day("log"), let previous = day("previous") else { return #"{"error":"invalid"}"# }
            let started = await CoreCycle.save(store: store, day: string("day"), log: log, previous: previous,
                                               starts: args["starts"] as? [String] ?? [])
            return CoreRead.json(["ok": true, "startLogged": started])
        case "rhythm.snapshot":
            return CoreRead.json(await CoreRhythmAge.snapshot(reader: reader))
        case "steps.setSource":
            // Where daily steps come from (`StepsSource`): the choice, and the AgeLess weeks, the only stored values
            // that read steps, rebuilt by the next pass as on the iPhone.
            guard let source = StepsSource(rawValue: string("source")) else { return #"{"error":"invalid"}"# }
            UserDefaults.standard.set(source.rawValue, forKey: StepsSource.defaultsKey)
            try? await DailyAnalysis.deleteHealthspanWeeks(store: store, deviceId: reader.activeDeviceId)
            return ok(true)
        case "ageless.snapshot":
            var age = await CoreAgeLess.snapshot(reader: reader, age: int("age", 0), sex: string("sex"), now: clock.instant)
            if args["sample"] as? Bool == true {
                age.sampleEstimate = sampleHealthspanEstimate(reader: reader, day: string("day"))
            }
            return CoreRead.json(age)
        case "timeline.admit":
            // The new design's Today notices through the one admission rule Apple uses (`TimelineFeed.admit`): a
            // topic speaks at most once a week unless it got clearly worse. The log stays opaque to the host.
            let candidates = (args["candidates"] as? [[String: Any]] ?? []).compactMap { c -> TimelineFeed.Candidate? in
                guard let key = c["key"] as? String, let topic = TimelineFeed.Topic(rawValue: c["topic"] as? String ?? "") else { return nil }
                return TimelineFeed.Candidate(key: key, topic: topic, severity: (c["severity"] as? NSNumber)?.doubleValue ?? 2,
                                              isEvent: (c["isEvent"] as? Bool) ?? false)
            }
            let log = string("log").data(using: .utf8).flatMap { try? JSONDecoder().decode([TimelineFeed.Shown].self, from: $0) } ?? []
            let lessOften = Set(args["lessOften"] as? [String] ?? [])
            let now = Date(timeIntervalSince1970: (args["now"] as? NSNumber)?.doubleValue ?? clock.instant.timeIntervalSince1970)
            let result = TimelineFeed.admit(candidates, log: log, day: string("day"), now: now) { topic in
                lessOften.contains(topic.rawValue) ? 2 * TimelineFeed.cooldownDays : TimelineFeed.cooldownDays
            }
            let encoded = (try? JSONEncoder().encode(result.log)).flatMap { String(data: $0, encoding: .utf8) } ?? "[]"
            struct Admitted: Encodable { let key: String; let at: Double }
            struct Out: Encodable { let admitted: [Admitted]; let log: String }
            return CoreRead.json(Out(admitted: result.admitted.map { Admitted(key: $0.candidate.key, at: $0.at.timeIntervalSince1970) },
                                     log: encoded))
        case "activity.list":
            return CoreRead.json(await CoreActivity.list(reader: reader, args: args, snapshot: clock))
        case "activity.answer":
            do { return ok(try await CoreActivity.answer(reader: reader, args: args, snapshot: clock)) }
            catch ActivityConfirmationError.workoutKeyConflict { return #"{"error":"workoutKeyConflict"}"# }
            catch let refusal as WorkoutWriteRefusal { return CoreRead.json(refusal) }
            catch { return #"{"error":"storeFailed"}"# }
        case "activity.undo":
            return ok(await CoreActivity.undo(reader: reader, args: args))
        default:
            return #"{"error":"unknownOp"}"#
        }
    }

    private struct ProgramRequest: Decodable {
        let dbPath: String
        let nowEpochSec: Int64
        let zone: GooseZoneRecord
        let revision: UInt64
        let start: String
        let scheduleId: String?
    }

    private struct SleepDraftRequest: Decodable {
        let ref: NightRef
        let draft: SleepEditIntent
        let now: Int
        let zoneIdentifier: String
    }

    private struct SleepCommitRequest: Decodable {
        let ref: NightRef
        let intent: SleepEditIntent
        let expectedGeneration: Int64
        let now: Int
        let zoneIdentifier: String
        let actionId: String
    }

    private static func editor(_ op: String, _ data: Data) async -> String {
        let invalid = #"{"error":"invalid"}"#
        let stale = #"{"error":"stale","detail":"The source has changed."}"#
        do {
            try Task.checkCancellation()
            if op == "biohack.programEditor" {
                let request = try JSONDecoder().decode(ProgramRequest.self, from: data)
                let path = request.dbPath.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !path.isEmpty, path == request.dbPath, path != ":memory:",
                      !path.utf8.contains(0), (-64800...64800).contains(request.zone.offsetSec),
                      (0..<253_402_300_799).contains(request.nowEpochSec) else { return invalid }
                let start: ProgramEditorStart
                switch (request.start, request.scheduleId) {
                case ("list", nil): start = .list
                case ("new", nil): start = .new
                case ("edit", let id?) where !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty:
                    start = .edit(id: id)
                default: return invalid
                }
                let journal = try CoreBiohack.openReadOnlyStore(dbPath: path, zone: request.zone.pkZone,
                                                               nowEpochSec: request.nowEpochSec)
                defer { CoreBiohack.closeBeforeAnswering(journal) }
                let query = ProgramEditQuery(journal: journal, nowEpochSec: request.nowEpochSec,
                                             zone: request.zone, revision: request.revision, start: start)
                return CoreRead.json(try await GooseCore.programEditor(query))
            }

            // Bind the handle and the generation before reading the draft. A closing session can
            // retain its store while draining, but can no longer supply a store port.
            let revision = ShadowSession.sessionClock.sessionRevision
            guard let generation = Int64(exactly: revision), ShadowSession.storePort != nil,
                  let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            guard ShadowSession.sessionClock.sessionRevision == revision else { return stale }
            switch op {
            case "sleep.editor":
                let request = try JSONDecoder().decode(SleepDraftRequest.self, from: data)
                let editor = SleepEditor(store: store, now: request.now, zoneIdentifier: request.zoneIdentifier)
                let read = try await editor.sleepEditor(request.ref, draft: request.draft)
                guard ShadowSession.sessionClock.sessionRevision == revision else { return stale }
                let encoded = try JSONEncoder().encode(read)
                guard var reply = try JSONSerialization.jsonObject(with: encoded) as? [String: Any] else {
                    return #"{"error":"decode"}"#
                }
                reply["generation"] = generation
                return String(decoding: try JSONSerialization.data(withJSONObject: reply), as: UTF8.self)
            case "sleep.commit":
                let request = try JSONDecoder().decode(SleepCommitRequest.self, from: data)
                guard request.expectedGeneration == generation,
                      ShadowSession.sessionClock.sessionRevision == revision else { return stale }
                let editor = SleepEditor(store: store, now: request.now, zoneIdentifier: request.zoneIdentifier)
                let receipt = try await editor.commitSleepEdit(request.ref, intent: request.intent,
                    expectedGeneration: request.expectedGeneration, actualGeneration: generation, actionId: request.actionId)
                return CoreRead.json(receipt)
            default:
                return #"{"error":"unknownOp"}"#
            }
        } catch ScheduleEditorError.staleRevision, SleepEditorError.stale {
            return stale
        } catch ScheduleEditorError.notFound {
            return #"{"error":"refused","detail":"The schedule is no longer available."}"#
        } catch let refusal as SleepWriteRefusal {
            return CoreRead.json(["error": "refused", "detail": refusal.reason])
        } catch is DecodingError {
            return invalid
        } catch is CancellationError {
            return #"{"error":"unavailable"}"#
        } catch {
            return op == "sleep.commit" ? #"{"error":"unknownCommit"}"# : #"{"error":"storage"}"#
        }
    }

    private static func applyTimeZoneArgs(_ args: [String: Any]) {
        let tzId = args["tzId"] as? String
        let tzOffsetSec = (args["tzOffsetSec"] as? NSNumber)?.intValue
        let transitions: [[Int64]]? = (args["transitions"] as? [[Any]])?.compactMap { pair in
            guard pair.count >= 2,
                  let epoch = (pair[0] as? NSNumber)?.int64Value,
                  let offset = (pair[1] as? NSNumber)?.int64Value else { return nil }
            return [epoch, offset]
        }
        HostTimeZone.configure(tzId: tzId, tzOffsetSec: tzOffsetSec, transitions: transitions)
    }

    /// A stored read for the host: the value as JSON, or `null` when the store throws, so the caller can tell a
    /// failed read from an empty one.
    private static func stored<T: Encodable>(_ read: () async throws -> T) async -> String {
        guard let value = try? await read() else { return "null" }
        return CoreRead.json(value)
    }

    private static func weekBaselinesErrorJSON(_ error: CoreStoreError) -> String {
        struct WireError: Encodable {
            let error: String
            let cause: String
        }
        return CoreRead.json(WireError(error: error.wireCode, cause: error.cause))
    }
}
