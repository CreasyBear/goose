import Foundation
import GRDB
import StrandAnalytics
import StrandCore
import StrandTraining
import WhoopProtocol
import WhoopStore

/// One door for the Android screens into the shared code (Android parity plan 1.2): an operation name and its
/// arguments as a JSON object in, a JSON answer out, so a new screen adds an operation here instead of a JNI
/// function. Runs against the store the shadow session opened; `{"error": …}` when there is none.
public enum CoreCall {
    /// Read-only RPCs that must never mutate `CoreDefaults` or SQLite state.
    public static let pureReadOps: Set<String> = [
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
        "analysis.witness",
        "analysis.passLog",
        "analysis.background",
        "math.hrMax",
        "restMode.latest",
        "energy.burns",
        "store.hrSamples",
        "store.hrBuckets",
        "store.hrWindowStats",
        "store.timedSamples",
        "store.rrIntervals",
        "store.sensorSamples",
        "store.stepQuery",
        "store.meta",
    ]

    private static func resolvedFoodLanguage(_ args: [String: Any]) -> String {
        let raw = (args["language"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() ?? ""
        let base = raw.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? ""
        return base == "de" ? "de" : "en"
    }

    public static func run(_ op: String, _ argsJSON: String) async -> String {
        // Whatever the shared code wrote to UserDefaults during the call reaches the disk (`CoreDefaults`).
        defer {
            if !pureReadOps.contains(op) { CoreDefaults.save() }
        }
        return await perform(op, argsJSON)
    }

    private static func perform(_ op: String, _ argsJSON: String) async -> String {
        if op == "training.plates" {
            // The plate calculator's loading per side (`PlateCalculator`); null below the bar weight.
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            let plates = (args["platesKg"] as? [NSNumber])?.map(\.doubleValue) ?? []
            guard let total = (args["totalKg"] as? NSNumber)?.doubleValue, let bar = (args["barKg"] as? NSNumber)?.doubleValue,
                  let loading = PlateCalculator.loading(totalKg: total, barKg: bar, availablePairsKg: plates) else { return "null" }
            struct Wire: Encodable { let platesPerSideKg: [Double]; let achievableTotalKg: Double; let remainderKg: Double }
            return CoreRead.json(Wire(platesPerSideKg: loading.platesPerSideKg,
                                      achievableTotalKg: loading.achievableTotalKg, remainderKg: loading.remainderKg))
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
        if op == "momentum.day" {
            return CoreRead.json(["day": LogicalDay.key(Date())])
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
                BundledExerciseCatalog.resourceDirectory = directory
                FoodCatalog.resourceDirectory = directory
                FoodCatalog.nameLanguage = resolvedFoodLanguage(args)
                await FoodCatalog.shared.invalidateNameCache()
                // The wearer's language for the text the shared code writes; none keeps the English source.
                CoreLocalization.load((args["l10n"] as? String).map { URL(fileURLWithPath: $0) })
                return #"{"ok":true}"#
            } catch {
                return #"{"error":"protocolSchemaUnavailable"}"#
            }
        }
        if op == "core.setTimeZone" {
            let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
            applyTimeZoneArgs(args)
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
            let r = if let store = ShadowSession.storeAndPath?.store {
                CoreAnalysis.passHRmax(overrideBpm: o, age: a,
                                       storedLevel: store.coreHostStateString(forKey: MaxHeartRate.measuredLevelKey))
            } else { await CoreAnalysis.passHRmax(overrideBpm: o, age: a) }
            struct Wire: Encodable { let bpm: Int; let source: String }
            return CoreRead.json(Wire(bpm: r.wholeBpm, source: r.source.rawValue))
        }
        if op.hasPrefix("math."), let answer = CoreMath.run(op, args) { return answer }
        if op.hasPrefix("workout.voice."), let answer = CoreWorkoutVoice.run(op, args) { return answer }
        // The Roadmap page needs no store and no session: it reads two files from the repository.
        if op.hasPrefix("project."), let answer = await CoreProject.run(op, args) { return answer }
        if op.hasPrefix("donation."), let answer = await CoreDonation.run(op, args) { return answer }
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
        case "sleep.restage":
            // A night the wearer added or edited, staged from the strap's raw streams with the wearer's stager,
            // as the Apple apps do (`EditedSleepHeal.restage`); null when the window has too little raw data.
            // W5.3: default method is `.v3`, and `method: "nap2"` runs two-class binary nap staging.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let rawMethod = string("method")
            if rawMethod == "nap2" {
                do {
                    let stages = try await EditedSleepHeal.restageNap(
                        store: store, deviceId: string("deviceId"), start: int("start", 0), end: int("end", 0))
                    return CoreRead.json(["stages": stages])
                } catch {
                    return #"{"error":"restageFailed"}"#
                }
            }
            let method = SleepStager.Method(rawValue: rawMethod) ?? .v3
            let stages = await EditedSleepHeal.restage(
                store: store, deviceId: string("deviceId"), start: int("start", 0), end: int("end", 0),
                staging: .init(method: method, motionAwareWake: args["motionAwareWake"] as? Bool ?? false))
            return CoreRead.json(["stages": stages])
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
            }
            return CoreRead.json(Wire(verdict: d.verdict.rawValue, gravityRows: gravity.count,
                                      start: d.candidate?.start, end: d.candidate?.end,
                                      meanHr: d.candidate?.meanHr, confidence: d.candidate?.confidence))
        case "import.file":
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            return await CoreImport.run(kind: string("kind"), path: string("path"), deviceId: string("deviceId"), store: store)
        case "sql.query": return await CoreSql.query(args)
        case "sql.exec": return await CoreSql.exec(args)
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
        case "device.whoopMergeOffer":
            // One WHOOP entry: whether extra WHOOP entries can be folded in, and which strap stays
            // connected. The rule is `WhoopRowFold.keeper`, the same one the Apple Devices screen asks.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            struct Wire: Encodable { let needed: Bool; let keeperId: String?; let keeperName: String?; let identityFrom: String? }
            do {
                let offer = try DeviceRegistryStore(dbQueue: store.registryWriter).whoopFoldOffer()
                return CoreRead.json(Wire(needed: offer.needed, keeperId: offer.keeperId,
                                          keeperName: offer.keeperName, identityFrom: offer.identityFrom))
            } catch { return #"{"error":"offerFailed"}"# }
        case "device.whoopMergeBind":
            // Step 1 of the merge: the canonical row adopts the keeper's strap BEFORE any row moves, so
            // the live link can be re-targeted and nothing is written under an id being emptied.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let identity = args["identityFrom"] as? String
            let writer = store.registryWriter
            do {
                try await Task.detached { try WhoopRowFold.bind(writer: writer, identityFrom: identity) }.value
                return #"{"ok":true}"#
            } catch { return #"{"error":"bindFailed"}"# }
        case "device.whoopMergeStep":
            // One chunk of the merge. A chunk at a time rather than one call with a progress closure,
            // which cannot cross this bridge; `done` says when to stop asking. Interrupting between
            // steps is safe, the next step continues.
            guard let (store, _) = ShadowSession.storeAndPath else { return #"{"error":"noStore"}"# }
            let identity = args["identityFrom"] as? String
            let chunk = max(1, int("chunk", WhoopRowFold.defaultChunkSize))
            let writer = store.registryWriter
            struct Wire: Encodable { let moved: Int; let done: Bool }
            do {
                let step = try await Task.detached(priority: .utility) {
                    try WhoopRowFold.foldStep(writer: writer, identityFrom: identity, chunkSize: chunk)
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
                let outcome = try WhoopRowFold.takeOver(writer: store.registryWriter, peripheralId: peripheralId,
                                                        model: string("model"), nickname: args["nickname"] as? String,
                                                        makeActive: args["makeActive"] as? Bool ?? false)
                return CoreRead.json(Wire(took: outcome.took, retarget: outcome.needsRetarget))
            } catch { return #"{"error":"takeOverFailed"}"# }
        case "media.configure":
            guard let root = args["root"] as? String, root.hasPrefix("/") else { return #"{"error":"mediaRootMissing"}"# }
            return CoreRead.json(await CoreExerciseMedia.shared.configure(root: URL(fileURLWithPath: root), disabled: args["disabled"] as? Bool ?? false))
        case "media.info": return CoreRead.json(await CoreExerciseMedia.shared.info())
        case "media.install":
            return CoreRead.json(await CoreExerciseMedia.shared.install(archive: URL(fileURLWithPath: string("archive"))))
        case "media.cancel": await CoreExerciseMedia.shared.cancel(); return ok(true)
        case "media.disabled": await CoreExerciseMedia.shared.setDisabled(args["disabled"] as? Bool ?? false); return ok(true)
        case "media.delete": return ok(await CoreExerciseMedia.shared.delete())
        case "prefs.read": return CorePrefs.readJSON()
        case "prefs.write": return ok(CorePrefs.write(key: string("key"), value: args["value"]))
        case "provider.defaults": return CoreRead.json(CoreExerciseProvider.Defaults())
        case "provider.invalidate": await CoreExerciseProvider.shared.invalidate(); return ok(true)
        case "hevy.verify":
            do { try await CoreHevyClient(key: string("key")).verify(); return ok(true) }
            catch let error as HevyImportError { return CoreRead.json(["error": error.rawValue]) }
            catch { return #"{"error":"network"}"# }
        case "hevy.syncStatus": return CoreRead.json(await CoreHevy.shared.read())
        case "hevy.cancelSync": return CoreRead.json(await CoreHevy.shared.cancel(id: string("id")))
        case "hevy.stopSync":
            await CoreHevy.shared.cancelAndWait()
            await CoreHevyRoutines.shared.invalidate()
            return ok(true)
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
        if op.hasPrefix("input.") || op.hasPrefix("lanes.") { return await CoreUserInputs.run(op, json: argsJSON, store: store) }
        // The coach and the goal screens built on its stores run over the persisted goals (`CoreGoalHost`).
        if op.hasPrefix("coach.") || op.hasPrefix("goals.onboarding") || op.hasPrefix("goals.editor") {
            return await CoreGoalHost.with(store) {
                if op.hasPrefix("coach.drafts.goal") { return CoreRead.json(await CoreGoalReview.run(op, args)) }
                if op.hasPrefix("coach.drafts") { return CoreRead.json(await CoreCoachDrafts.run(op, args, store: reader.store)) }
                if op.hasPrefix("goals.onboarding") {
                    return CoreRead.json(await CoreGoalOnboarding.run(op, args, weightKg: (args["weightKg"] as? NSNumber)?.doubleValue ?? 0))
                }
                if op.hasPrefix("goals.editor") {
                    return CoreRead.json(await CoreGoalEditor.run(op, args, weightKg: (args["weightKg"] as? NSNumber)?.doubleValue ?? 0))
                }
                return await CoreCoach.run(op, args: args, reader: reader)
            }
        }
        if op.hasPrefix("ecg.") { return await CoreEcg.run(op, args: args, store: store) }
        if op.hasPrefix("food.plan") { return await CoreDietPlan.run(op, args: args, store: store, reader: reader) }
        if op.hasPrefix("food.") { return await CoreFood.run(op, args: args, store: store) }
        switch op {
        case "hevy.startSync": return CoreRead.json(await CoreHevy.shared.start(store: store, key: string("key"), routinesOnly: args["routinesOnly"] as? Bool ?? false))
        case "hevy.info":
            do { return CoreRead.json(["storedWorkouts": try await store.hevyWorkoutCount()]) }
            catch { return #"{"error":"storeUnavailable"}"# }
        case "hevy.resetSync":
            await CoreHevy.shared.cancelAndWait()
            await CoreHevyRoutines.shared.invalidate()
            do { try await store.resetHevySyncState(); return ok(true) }
            catch { return #"{"error":"storeUnavailable"}"# }
        case "hevy.routines":
            do { return CoreRead.json(try await CoreHevyRoutines.shared.preview(store: store, restSeconds: int("restSeconds", 120))) }
            catch { return #"{"error":"routinesUnavailable"}"# }
        case "hevy.importRoutines":
            return ok((try? await CoreHevyRoutines.shared.accept(store: store, token: string("token"), ids: args["ids"] as? [String] ?? [])) ?? false)
        case "hevy.forget":
            await CoreHevy.shared.cancelAndWait()
            await CoreHevyRoutines.shared.invalidate()
            do { try await store.deleteAllHevyData(); return ok(true) }
            catch { return #"{"error":"storeUnavailable"}"# }
        case "training.sessionReminders":
            return CoreRead.json(await SessionRatingReminders.candidates(reader: reader,
                prompt: SessionRatingPrompt(rawValue: string("prompt")) ?? .whenUseful,
                maxHR: (args["maxHR"] as? NSNumber)?.doubleValue,
                dismissed: args["dismissedWorkouts"] as? [String] ?? [],
                forDelivery: args["forDelivery"] as? Bool ?? false))
        case "training.exerciseMedia":
            let exercise = (try? await store.trainingExercises())?.first { $0.id == string("id") }
            guard let mediaId = exercise?.mediaId,
                  let path = await CoreExerciseMedia.shared.resolve(mediaId: mediaId, still: args["still"] as? Bool ?? false)
            else { return #"{"available":false}"# }
            return CoreRead.json(CoreExerciseMedia.Resolved(path: path))
        case "provider.preview":
            do { return CoreRead.json(try await CoreExerciseProvider.shared.preview(store: store,
                endpoint: string("endpoint"), key: args["key"] as? String, header: args["header"] as? String)) }
            catch is CancellationError { return #"{"error":"cancelled"}"# }
            catch let error as ExerciseDBProviderError { return CoreRead.json(["error": error.rawValue]) }
            catch { return #"{"error":"invalidResponse"}"# }
        case "provider.accept":
            return ok((try? await CoreExerciseProvider.shared.accept(store: store, requested: string("token"),
                ids: args["ids"] as? [String] ?? [])) ?? false)
        case "goals.snapshot", "goals.setup":
            let settings = CoreGoalEnergy.settings(args)
            do {
                return op == "goals.snapshot"
                    ? CoreRead.json(try await CoreGoals.snapshot(reader: reader, settings: settings))
                    : CoreRead.json(try await CoreGoals.setup(reader: reader, settings: settings))
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "goals.lines":
            do {
                return CoreRead.json(try await CoreGoals.lines(reader: reader, settings: CoreGoalEnergy.settings(args),
                    workoutId: args["workoutId"] as? String, day: args["day"] as? String,
                    draft: args["draft"] as? Bool ?? false))
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "goals.addPeriod":
            return CoreRead.json(await CoreGoals.addPeriodGoal(store: store, metric: string("metric"),
                period: string("period"), target: (args["target"] as? NSNumber)?.doubleValue ?? 0,
                threshold: (args["threshold"] as? NSNumber)?.doubleValue, habitKey: args["habitKey"] as? String,
                habitWantsYes: args["habitWantsYes"] as? Bool ?? true))
        case "goals.changePeriod":
            return CoreRead.json(await CoreGoals.changePeriodGoal(store: store, id: string("id"), action: string("action"),
                target: (args["target"] as? NSNumber)?.doubleValue, reason: args["reason"] as? String))
        case "goals.saveDaily":
            return CoreRead.json(await CoreGoals.saveDaily(store: store, slot: string("slot"),
                value: (args["value"] as? NSNumber)?.doubleValue ?? 0, runs: string("runs"),
                endsOn: args["endsOn"] as? String, weekdays: (args["weekdays"] as? [NSNumber])?.map(\.intValue) ?? Array(1...7),
                showsAsRing: args["showsAsRing"] as? Bool ?? true))
        case "goals.turnOffDaily":
            return CoreRead.json(await CoreGoals.turnOffDaily(store: store, slot: string("slot")))
        case "goals.catalog", "goals.ltDraft", "goals.ltCreate":
            let settings = CoreGoalEnergy.settings(args)
            let weight = (args["profileWeightKg"] as? NSNumber)?.doubleValue ?? 0
            let state = (args["state"] as? String).flatMap {
                try? JSONDecoder().decode(CoreLongTermGoals.State.self, from: Data($0.utf8))
            } ?? CoreLongTermGoals.State()
            do {
                switch op {
                case "goals.catalog":
                    return CoreRead.json(try await CoreLongTermGoals.catalog(reader: reader, settings: settings,
                                                                             profileWeightKg: weight))
                case "goals.ltDraft":
                    return CoreRead.json(try await CoreLongTermGoals.draft(reader: reader, settings: settings,
                        profileWeightKg: weight, state: state, action: string("action")))
                default:
                    return CoreRead.json(await CoreLongTermGoals.create(reader: reader, settings: settings,
                        profileWeightKg: weight, state: state, replacing: args["replacing"] as? String,
                        keepBoth: args["keepBoth"] as? Bool ?? false, riskReason: args["riskReason"] as? String))
                }
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "goals.changeLongTerm":
            return CoreRead.json(await CoreLongTermGoals.change(store: store, id: string("id"), action: string("action"),
                                                                reason: args["reason"] as? String,
                                                                value: (args["value"] as? NSNumber)?.doubleValue))
        case "diagnostics.skinTempBackfill":
            // #1853: the Test Centre's on-demand fill of NULL skin-temperature absolutes, as Apple runs it.
            let result = await SkinTempBackfillWalker(store: store).runBackfill()
            return CoreRead.json(["line": result.summary, "filled": "\(result.filledCount)"])
        case "stress.day":
            return CoreRead.json(await CoreStress.day(reader: reader,
                                                      personalBaseline: args["personal"] as? Bool ?? false,
                                                      day: args["day"] as? String))
        case "stress.fingerprint":
            return CoreRead.json(["fingerprint": await CoreStress.fingerprint(reader: reader)])
        case "read.day":
            let day = string("day").isEmpty ? LogicalDay.key(Date()) : string("day")
            guard let result = await CoreRead.day(day, reader: reader) else { return "null" }
            return CoreRead.json(result)
        case "charge.drivers":
            let day = string("day").isEmpty ? LogicalDay.key(Date()) : string("day")
            return CoreRead.json(await CoreRead.chargeDrivers(day, reader: reader))
        case "read.chargeProvenance":
            let day = string("day").isEmpty ? LogicalDay.key(Date()) : string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            return CoreRead.json(await CoreRead.chargeProvenance(day, reader: reader))
        case "read.chargeProvenanceRange":
            let fallbackDay = LogicalDay.key(Date())
            let fromDay = string("from").isEmpty ? fallbackDay : string("from")
            let toDay = string("to").isEmpty ? fromDay : string("to")
            guard let first = ChargeProvenanceKeys.isoEpochDay(fromDay),
                  let last = ChargeProvenanceKeys.isoEpochDay(toDay), first <= last else {
                return CoreRead.json(["error": "invalid day range"])
            }
            return CoreRead.json(await CoreRead.chargeProvenanceRange(from: fromDay, to: toDay, reader: reader))
        case "read.sleepProvenance":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            return CoreRead.json(await CoreRead.sleepProvenance(day, reader: reader))
        case "read.sleepProvenanceRange":
            let fromDay = string("from")
            let toDay = string("to")
            guard let first = ChargeProvenanceKeys.isoEpochDay(fromDay),
                  let last = ChargeProvenanceKeys.isoEpochDay(toDay), first <= last else {
                return CoreRead.json(["error": "invalid day range"])
            }
            return CoreRead.json(await CoreRead.sleepProvenanceRange(from: fromDay, to: toDay, reader: reader))
        case "read.sleepEpochs":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            let startOpt = (args["start"] as? NSNumber)?.intValue
            let feats = (args["features"] as? NSNumber)?.intValue == 1 || (args["features"] as? Bool) == true
            do {
                return CoreRead.json(try await CoreRead.sleepEpochs(day: day, startTs: startOpt,
                                                                   includeFeatures: feats, reader: reader))
            } catch {
                return CoreRead.json(["error": "sleep data unavailable"])
            }
        case "read.sleepRegularity":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            return CoreRead.json(await CoreRead.sleepRegularity(day: day, windowDays: int("window", 7), reader: reader))
        case "read.sleepAbCompare":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            let methods = args["methods"] as? [String] ?? []
            return CoreRead.json(await CoreRead.sleepAbCompare(day: day, methods: methods, reader: reader))
        case "read.sleepNapCandidates":
            let day = string("day")
            guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return CoreRead.json(["error": "invalid day"]) }
            let dismissed = args["dismissed"] as? [String] ?? []
            let cfg = NapDetector.Config(
                enabled: true,
                minNapMinutes: int("minNapMinutes", 20),
                maxNapMinutes: int("maxNapMinutes", 90),
                stillThresholdG: (args["stillThresholdG"] as? NSNumber)?.doubleValue ?? 0.08,
                hrSettleMarginBpm: int("hrSettleMarginBpm", 8),
                smoothWindowSeconds: (args["smoothWindowSeconds"] as? NSNumber)?.doubleValue ?? 120
            )
            return CoreRead.json(await CoreRead.sleepNapCandidates(day: day, dismissedIds: dismissed, config: cfg, reader: reader))
        case "restMode.latest", "restMode.sync", "restMode.close":
            guard argsJSON.utf8.count <= 512, let owner = SleepOverrideDevice(reader.activeDeviceId),
                  string("deviceToken") == owner.token else { return #"{"error":"invalidArguments"}"# }
            let record: SleepOverrideDevice.RestWindow?
            do {
                _ = try SleepActionJSON.validatedWakeEpochMs(argsJSON)
                record = op == "restMode.sync" ? try JournalRead.restWindow(argsJSON, owner: owner) : nil
            } catch { return #"{"error":"invalidArguments"}"# }
            do {
                if op == "restMode.latest" {
                    return try JournalRead.latestRestWindow(store: store, owner: owner, now: Date()).map(CoreRead.json) ?? "{}"
                }
                try JournalRead.updateRestWindow(store: store, owner: owner, record: record, now: Date())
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
                    importedSources: reader.importedReadIds, aliases: aliases)])
            } catch { return #"{"error":"journalWriteFailed"}"# }
        case "analysis.witness": return CoreRead.json(ShadowSession.analysisWitness)
        case "journal.day":
            let fallbackDay = LogicalDay.key(Date())
            let singleDay = string("day").isEmpty ? fallbackDay : string("day")
            let fromDay = string("from").isEmpty ? singleDay : string("from")
            let toDay = string("to").isEmpty ? fromDay : string("to")
            let entries: [JournalEntry]
            do {
                entries = try await JournalRead.entriesThrowing(reader: reader, from: fromDay, to: toDay,
                                                               aliases: [:], aliasOrder: [:])
            } catch { return #"{"error":"journalReadFailed"}"# }
            struct Wire: Encodable { let day: String; let from: String; let to: String; let entries: [JournalEntry] }
            return CoreRead.json(Wire(day: singleDay, from: fromDay, to: toDay, entries: entries))
        case "journal.write":
            let day = string("day")
            let question = string("question")
            let state = string("state").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !day.isEmpty, !question.isEmpty else { return #"{"error":"invalid"}"# }
            let notes = args["notes"] as? String
            let numericValue = (args["numericValue"] as? NSNumber)?.doubleValue
            do {
                switch state {
                case "yes", "no":
                    let entry = JournalEntry(day: day, question: question, answeredYes: state == "yes",
                                             notes: notes, numericValue: numericValue)
                    _ = try await store.upsertJournal([entry], deviceId: JournalRead.nativeSource)
                case "skip", "clear":
                    _ = try await store.deleteJournal(deviceId: JournalRead.nativeSource,
                                                      day: day, question: question)
                default:
                    return #"{"error":"invalidState"}"#
                }
                struct Wire: Encodable { let ok: Bool; let day: String; let question: String; let state: String }
                return CoreRead.json(Wire(ok: true, day: day, question: question, state: state))
            } catch {
                return #"{"error":"journalWriteFailed"}"#
            }
        case "analysis.rescoreAfterEdit":
            let day = string("day").isEmpty ? LogicalDay.key(Date()) : string("day")
            let days = int("days", 21)
            let effectiveDays = CoreAnalysis.rescoreEditDays(day: day, minimumDays: days)
            let profile = CoreAnalysis.loadLastProfile(from: store)
            var settings = CoreAnalysis.Settings.standard
            settings.rawMutation = false
            settings.afterOffload = false
            settings.backstop = false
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
            let nowSec = (args["nowSec"] as? NSNumber)?.int64Value ?? Int64(Date().timeIntervalSince1970)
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
        case "goals.motivation":
            return CoreRead.json(await CoreGoals.changeMotivation(store: store, seen: args["seen"] as? [String] ?? [],
                                                                  enabled: args["enabled"] as? Bool))
        case "goals.notices":
            let host = CoreGoalNotices.Host(kinds: args["kinds"] as? [String] ?? [], quiet: args["quiet"] as? Bool ?? false,
                eveningMinute: int("eveningMinute", 19 * 60), workoutInProgress: args["workoutInProgress"] as? Bool ?? false,
                appIsActive: args["appIsActive"] as? Bool ?? false, state: args["noticeState"] as? String)
            do {
                return CoreRead.json(try await CoreGoalNotices.evaluate(reader: reader, settings: CoreGoalEnergy.settings(args),
                                                                        host: host))
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "goals.journey":
            do {
                return CoreRead.json(try await CoreLongTermGoals.journey(reader: reader, settings: CoreGoalEnergy.settings(args),
                                                                         id: string("id")))
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "goals.longTermPage":
            do {
                return CoreRead.json(try await CoreLongTermGoals.page(reader: reader, settings: CoreGoalEnergy.settings(args),
                                                                      id: string("id")))
            } catch {
                return #"{"error":"goalState"}"#
            }
        case "body.snapshot":
            return CoreRead.json(await CoreBody.snapshot(reader: reader, days: int("days", 120),
                comparisonDays: int("comparisonDays", 42), equation: NavyEquation(rawValue: string("equation"))))
        case "body.rows":
            let values = ((args["values"] as? [String: Any]) ?? [:]).compactMapValues { ($0 as? NSNumber)?.doubleValue }
            let epoch = (args["takenAt"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970
            return CoreRead.json(CoreBody.rows(values: values, deviceId: string("deviceId"),
                                               takenAt: Date(timeIntervalSince1970: epoch), note: args["note"] as? String))
        case "body.logWeight":
            guard let kg = (args["kg"] as? NSNumber)?.doubleValue else { return #"{"error":"invalid"}"# }
            let epoch = (args["takenAt"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970
            return ok(await CoreBody.logWeight(store: store, kg: kg, at: Date(timeIntervalSince1970: epoch), note: args["note"] as? String))
        case "body.deleteWeight":
            return ok(await CoreBody.deleteWeight(store: store, id: string("id")))
        case "energy.plan":
            let settings = CoreGoalEnergy.settings(args)
            return CoreRead.json(await CoreEnergyPlan.plan(reader: reader, settings: settings,
                activity: ActivityLevel(rawValue: string("activity")) ?? .light,
                targetKgPerWeek: (args["targetKgPerWeek"] as? NSNumber)?.doubleValue ?? 0))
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
        case "read.workoutEffort":
            return CoreRead.json(await CoreRead.workoutEffort(
                start: int("start", 0),
                end: int("end", 0),
                source: string("source"),
                deviceId: string("deviceId"),
                sport: string("sport"),
                hrMaxOverride: int("hrMaxOverride", 0),
                age: int("age", StrainScorer.defaultAge),
                restingHr: (args["restingHr"] as? NSNumber)?.intValue,
                isAuthoritativeCessation: (args["isAuthoritativeCessation"] as? Bool) ?? false,
                resumedAtTs: (args["resumedAtTs"] as? NSNumber)?.intValue,
                hasContinuousContact: (args["hasContinuousContact"] as? Bool) ?? true,
                reader: reader))
        case "read.dayEffort":
            let targetDay = string("day").isEmpty ? LogicalDay.key(Date()) : string("day")
            return CoreRead.json(await CoreRead.dayEffort(
                day: targetDay,
                hrMaxOverride: int("hrMaxOverride", 0),
                age: int("age", StrainScorer.defaultAge),
                restingHr: (args["restingHr"] as? NSNumber)?.intValue,
                dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? [],
                curve: (args["curve"] as? Bool) ?? false,
                reader: reader))
        case "read.hasAnyDay":
            // The first-run question, as one boolean: "is there any day at all" (`CoreRead.hasAnyDay`).
            return CoreRead.json(["any": await CoreRead.hasAnyDay(reader: reader)])
        case "read.dailyRows":
            return CoreRead.json(await CoreRead.dailyRows(from: string("from"), to: string("to"), reader: reader))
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
            let from = int("from", 0), to = int("to", Int(Date().timeIntervalSince1970)), limit = int("limit", 4000)
            let sessions = int("computed", 0) == 1
                ? await reader.unionComputedSleepSessions(from: from, to: to, limit: limit)
                : await reader.unionSleepSessions(from: from, to: to, limit: limit)
            return CoreRead.json(["sessions": sessions])
        case "read.habitualMidsleep":
            // `Repository.habitualMidsleepSec`: the learned habitual midsleep, nil during the cold start (#547).
            let value = await reader.habitualMidsleepSec(from: int("from", 0), to: int("to", Int(Date().timeIntervalSince1970)),
                                                         offsetSec: int("offsetSec", HostTimeZone.currentOffsetSec()))
            return CoreRead.json(CoreRead.OptionalValue(value: value))
        case "export.route":
            return await CoreRouteExport.run(args, reader: reader)
        case "read.workouts":
            return CoreRead.json(await CoreRead.workouts(days: (args["days"] as? Int) ?? 4000,
                                                         dismissed: args["dismissedWorkouts"] as? [String] ?? [], reader: reader))
        case "sleep.debt":
            return CoreRead.json(await CoreSleepDebt.read(reader: reader, historyFrom: args["from"] as? String))
        case "energy.burns":
            let burns = await CoreEnergyDetail.burns(reader: reader, settings: CoreGoalEnergy.settings(args),
                                                     from: string("from"), to: string("to"))
            return CoreRead.json(["burns": burns])
        case "energy.detail":
            return CoreRead.json(await CoreEnergyDetail.read(reader: reader, settings: CoreGoalEnergy.settings(args),
                                                             day: string("day"), comparison: string("comparison")))
        case "energy.switchFormula":
            // Append-only, as `EnergyPlanStore.switchFormula` does on Apple: the switch applies from today.
            guard let formula = BasalFormula(rawValue: string("formula")) else { return #"{"error":"invalid"}"# }
            let next = BmrFormulaLog.decode(string("log")).appending(formula, effectiveFrom: StoreReader.localDayKey(Date()))
            return CoreRead.json(["log": next.encodedJSON()])
        case "energy.recordIntake":
            guard let kcal = (args["kcal"] as? NSNumber)?.doubleValue else { return #"{"error":"invalid"}"# }
            return ok(await CoreEnergyPlan.recordIntake(store: store, kcal: kcal))
        case "health.planExports", "health.commitExports", "health.invalidateExports":
            return await CoreHealthExport.run(op, args: args, store: store)
        case "healthConnect.workoutHeartRate":
            // Health Connect sessions' heart rate, filed by the minute beside each session, then their Effort from
            // the shared fill (`WorkoutHeartRateFills.fillHealthConnect`), as iOS fills Apple Health's workouts.
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR())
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
            return CoreRead.json(await CoreAgeLess.snapshot(reader: reader, age: int("age", 0), sex: string("sex")))
        case "momentum.feed":
            let settings = CoreGoalEnergy.settings(args)
            do {
                return CoreRead.json(try await CoreMomentum.feed(reader: reader, settings: settings,
                    hrvEpoch: (args["hrvEpoch"] as? NSNumber)?.doubleValue ?? 0,
                    recoveryEpoch: (args["recoveryEpoch"] as? NSNumber)?.doubleValue ?? 0,
                    snoozedRaw: string("snoozed"), lastKind: string("lastKind"),
                    lastAt: (args["lastAt"] as? NSNumber)?.doubleValue ?? 0,
                    healthAlertCopy: (args["healthAlert"] as? String).flatMap { $0.isEmpty ? nil : $0 },
                    strapHoursRemaining: (args["strapHoursRemaining"] as? NSNumber)?.doubleValue,
                    cyclePhase: args["cyclePhase"] as? String,
                    cycleDayLow: (args["cycleDayLow"] as? NSNumber)?.intValue,
                    cycleDayHigh: (args["cycleDayHigh"] as? NSNumber)?.intValue))
            } catch {
                return #"{"error":"goalState"}"#
            }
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
            let now = Date(timeIntervalSince1970: (args["now"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970)
            let result = TimelineFeed.admit(candidates, log: log, day: string("day"), now: now) { topic in
                lessOften.contains(topic.rawValue) ? 2 * TimelineFeed.cooldownDays : TimelineFeed.cooldownDays
            }
            let encoded = (try? JSONEncoder().encode(result.log)).flatMap { String(data: $0, encoding: .utf8) } ?? "[]"
            struct Admitted: Encodable { let key: String; let at: Double }
            struct Out: Encodable { let admitted: [Admitted]; let log: String }
            return CoreRead.json(Out(admitted: result.admitted.map { Admitted(key: $0.candidate.key, at: $0.at.timeIntervalSince1970) },
                                     log: encoded))
        case "momentum.snooze":
            return CoreRead.json(["snoozed": await CoreMomentum.snooze(kind: string("kind"), snoozedRaw: string("snoozed"))])
        case "goals.toggleAction":
            return CoreRead.json(await CoreGoals.toggleAction(store: store, actionId: string("actionId"), day: string("day")))
        case "training.snapshot":
            let start = TrainingWeekStart(rawValue: args["weekStartsOn"] as? String ?? "") ?? .monday
            let dismissed = args["dismissedWorkouts"] as? [String] ?? []
            return CoreRead.json(await CoreTraining.snapshot(reader: reader, days: int("days", 4_000),
                                                             weekStartsOn: start, dismissedWorkoutSpans: dismissed))
        case "training.saveRoutine": return ok(await CoreTraining.saveRoutine(store: store, json: string("routine")))
        case "training.createRoutine":
            return ok(await CoreTraining.createRoutine(store: store, id: args["id"] as? String, title: string("title"),
                                                       exerciseIds: args["exerciseIds"] as? [String] ?? [],
                                                       weekdays: args["weekdays"] as? [Int]))
        case "training.duplicateRoutine":
            return ok(await CoreTraining.duplicateRoutine(store: store, id: string("id"), title: string("title")))
        // Plans (Apple: the Training page's plan list, the plan page, the builder and the ready-made
        // plans). The deciding and the counting stay in the core; Kotlin asks and draws.
        case "plans.snapshot":
            return CoreRead.json(await CorePlans.snapshot(store: store, today: string("day")))
        case "plans.review":
            let asked = (args["minutes"] as? NSNumber)?.intValue
            guard let review = await CorePlans.review(store: store, planId: string("id"),
                                                      askedMinutes: asked)
            else { return #"{"error":"noPlan"}"# }
            return CoreRead.json(review)
        case "plans.save":
            guard let id = await CorePlans.save(store: store, args: args) else { return ok(false) }
            return CoreRead.json(["id": id])
        case "plans.activate":
            return ok(await CorePlans.activate(store: store, id: string("id"), day: string("day")))
        case "plans.deactivate":
            return ok(await CorePlans.deactivate(store: store, id: string("id"), day: string("day")))
        case "plans.delete":
            return ok(await CorePlans.delete(store: store, id: string("id")))
        case "plans.duplicate":
            guard let id = await CorePlans.duplicate(store: store, id: string("id"),
                                                     title: string("title")) else { return ok(false) }
            return CoreRead.json(["id": id])
        case "plans.build":
            guard let preview = await CorePlans.build(store: store, args: args, today: string("day"))
            else { return #"{"error":"noPlan"}"# }
            return CoreRead.json(preview)
        case "plans.useTemplate":
            guard let id = await CorePlans.useTemplate(
                store: store, id: string("id"),
                weightStepKg: (args["weightStepKg"] as? NSNumber)?.doubleValue ?? 2.5)
            else { return ok(false) }
            return CoreRead.json(["id": id])
        case "plans.blockRuns":
            return CoreRead.json(await CorePlans.blockRuns(store: store, planId: string("id"),
                                                           today: string("day")))
        case "plans.routine":
            guard let detail = await CorePlans.routine(store: store, id: string("id"))
            else { return #"{"error":"noRoutine"}"# }
            return CoreRead.json(detail)
        case "plans.createRoutine":
            guard let id = await CorePlans.createRoutine(store: store, title: string("title"),
                                                        planId: args["planId"] as? String)
            else { return ok(false) }
            return CoreRead.json(["id": id])
        case "plans.editRoutine":
            return ok(await CorePlans.editRoutine(store: store, args: args))
        case "plans.routineFromWorkout":
            return ok(await CorePlans.routineFromWorkout(store: store, workoutId: string("workoutId"),
                                                         title: string("title"),
                                                         planId: args["planId"] as? String))
        case "activity.list":
            return CoreRead.json(await CoreActivity.list(reader: reader, args: args))
        case "activity.answer":
            do { return ok(try await CoreActivity.answer(reader: reader, args: args)) }
            catch ActivityConfirmationError.workoutKeyConflict { return #"{"error":"workoutKeyConflict"}"# }
            catch { return #"{"error":"storeFailed"}"# }
        case "activity.undo":
            return ok(await CoreActivity.undo(reader: reader, args: args))
        case "today.status":
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR())
            return CoreRead.json(await CoreTodayStatus.read(reader: reader, maxHR: maxHR, sex: string("sex"),
                                                            dismissedWorkoutSpans: args["dismissedWorkouts"] as? [String] ?? []))
        case "today.setActivity":
            return ok(CoreTodayStatus.setActivity(state: string("state"), duration: string("duration"),
                                                  customUntil: (args["until"] as? NSNumber)?.intValue))
        case "training.load":
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR())
            return CoreRead.json(await CoreTrainingLoad.read(reader: reader, maxHR: maxHR, sex: string("sex"),
                                                             dismissedWorkoutSpans: args["dismissedWorkouts"] as? [String] ?? [],
                                                             exerciseVO2max: args["exerciseVO2max"] as? Bool ?? false))
        case "training.decidePair":
            return ok(await CoreTrainingLoad.decidePair(store: store, ids: args["ids"] as? [String] ?? [],
                                                        merge: args["merge"] as? Bool ?? false))
        case "training.history":
            return CoreRead.json(await CoreTrainingHistory.read(reader: reader, span: string("span"),
                jumpDay: args["jumpDay"] as? String, lifts: args["lifts"] as? [String] ?? [],
                maxHR: (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR()),
                sex: string("sex"), dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.strength":
            return CoreRead.json(await CoreTrainingReports.strength(reader: reader, days: int("days", 120),
                weekOffset: int("weekOffset", 0), exerciseId: args["exerciseId"] as? String,
                firstWeekday: int("firstWeekday", 2), dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.cardio":
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR())
            let edges = (args["zoneBpmEdges"] as? [NSNumber])?.map(\.doubleValue)
            let zones = edges.map { HRZones.zones(bpmEdges: $0, maxHR: maxHR) } ?? HRZones.zones(maxHR: maxHR)
            return CoreRead.json(await CoreTrainingReports.cardio(reader: reader, maxHR: maxHR, sex: string("sex"),
                days: int("days", 120), weekOffset: int("weekOffset", 0), sport: args["sport"] as? String,
                zoneSet: zones, dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.sessionDetail":
            let maxHR = (args["maxHR"] as? NSNumber)?.doubleValue ?? Double(StrainScorer.defaultMaxHR())
            let edges = (args["zoneBpmEdges"] as? [NSNumber])?.map(\.doubleValue)
            let zones = edges.map { HRZones.zones(bpmEdges: $0, maxHR: maxHR) } ?? HRZones.zones(maxHR: maxHR)
            return CoreRead.json(await CoreTrainingSession.read(reader: reader, id: string("id"), zoneSet: zones,
                dismissed: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.sessionRating":
            return ok(await CoreTrainingSession.rate(reader: reader, id: string("id"),
                rpe: (args["rpe"] as? NSNumber)?.doubleValue, remove: args["remove"] as? Bool ?? false,
                dismissed: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.strengthSession":
            return CoreRead.json(await CoreTrainingReports.session(reader: reader, id: string("id")))
        case "training.saveStrengthDetails":
            return CoreRead.json(["result": await CoreTrainingReports.saveDetails(reader: reader,
                sessionId: string("sessionId"), drafts: args["drafts"] as? [[String: Any]] ?? [],
                dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? [])])
        case "training.mapStrengthExercise":
            return ok(await CoreTrainingReports.saveMapping(store: store, title: string("title"),
                primary: string("primary"), secondary: args["secondary"] as? [String] ?? []))
        case "training.muscleFeedback":
            return ok(await CoreTrainingReports.recordFeedback(store: store, muscle: string("muscle"),
                feeling: int("feeling", -1)))
        case "training.library":
            guard let library = try? await CoreTrainingLibrary.catalog(store: store, availableEquipment: Set(args["availableEquipment"] as? [String] ?? [])) else { return #"{"error":"libraryUnavailable"}"# }
            return CoreRead.json(library)
        case "training.exerciseDetail":
            return CoreRead.json(await CoreTrainingLibrary.detail(reader: reader, id: string("id"),
                dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.createExercise":
            let id = await CoreTrainingLibrary.create(store: store, title: string("title"), mode: string("mode"),
                primary: string("primary"), equipment: string("equipment"), instruction: string("instruction"),
                unilateral: args["unilateral"] as? Bool ?? false)
            return id.map { CoreRead.json(["id": $0]) } ?? #"{"error":"exerciseNotSaved"}"#
        case "training.importCatalog":
            let count = await CoreTrainingLibrary.importCatalog(store: store, json: string("archive"))
            return count.map { CoreRead.json(["count": $0]) } ?? #"{"error":"catalogNotImported"}"#
        case "training.importLifting":
            guard string("data").utf8.count <= (LiftingHistoryImport.maximumBytes + 2) / 3 * 4,
                  let zone = TimeZone(identifier: string("timeZone")),
                  let data = Data(base64Encoded: string("data")), data.count <= LiftingHistoryImport.maximumBytes else {
                return #"{"error":"invalidImport"}"#
            }
            do {
                let imported = try await LiftingHistoryImport.run(data: data, store: store, zone: zone)
                struct ImportResult: Encodable {
                    let sessions: Int, skipped: Int
                    let workouts: [WorkoutRow]
                }
                return CoreRead.json(ImportResult(sessions: imported.sessionCount, skipped: imported.skipped,
                    workouts: LiftingHistoryImport.workoutRows(imported)))
            } catch LiftingHistoryImport.ImportError.noWorkouts {
                return #"{"error":"noWorkouts"}"#
            } catch { return #"{"error":"importFailed"}"# }
        case "training.starters": return CoreRead.json(await CoreTraining.starters(store: store))
        case "training.addStarter": return ok(await CoreTraining.addStarter(store: store, index: int("index", -1)))
        case "training.setSchedule":
            return ok(await CoreTraining.setSchedule(store: store, days: args["days"] as? [String: [String]] ?? [:]))
        case "training.deleteRoutine": return ok(await CoreTraining.deleteRoutine(store: store, id: string("id")))
        case "training.saveSchedule": return ok(await CoreTraining.saveSchedule(store: store, json: string("schedule")))
        case "training.saveExercise": return ok(await CoreTraining.saveExercise(store: store, json: string("exercise")))
        case "training.saveDraft": return ok(await CoreTraining.saveDraft(store: store, json: string("draft")))
        case "training.discardDraft": return ok(await CoreTraining.discardDraft(store: store, id: string("id")))
        case "training.finishWorkout": return ok(await CoreTraining.finishWorkout(store: store, json: string("workout")))
        case "training.startDraft":
            let ids = args["routineIds"] as? [String] ?? []
            let dismissed = args["dismissedWorkouts"] as? [String] ?? []
            return CoreRead.json(await CoreTraining.startDraft(reader: reader, routineIds: ids,
                                                               dismissedWorkoutSpans: dismissed))
        case "training.previousSets":
            return CoreRead.json(await CoreTraining.previousSets(store: store, reader: reader,
                                                                 dismissedWorkoutSpans: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.draftFigures":
            return CoreRead.json(await CoreTraining.draftFigures(store: store))
        case "training.strapStep":
            return CoreRead.json(await CoreTraining.strapStep(store: store))
        case "training.changeDraft":
            return CoreRead.json(await CoreTraining.changeDraft(store: store, args: args, reader: reader,
                                                                dismissedWorkoutSpans: args["dismissedWorkouts"] as? [String] ?? []))
        case "training.finishDraft":
            let rpe = (args["sessionRPE"] as? NSNumber)?.doubleValue
            let finished = await CoreTraining.finishDraft(store: store, sessionRPE: rpe)
            struct Wire: Encodable { let saved: Bool; let reason: String }
            return CoreRead.json(Wire(saved: finished.workout != nil, reason: finished.outcome.rawValue))
        default:
            return #"{"error":"unknownOp"}"#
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
}
