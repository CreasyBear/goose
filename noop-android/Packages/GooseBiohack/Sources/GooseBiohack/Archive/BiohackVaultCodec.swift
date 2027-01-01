import Foundation

/// Android `BiohackBackupException`: a vault file that is empty, malformed, of an unknown version, or fails its SHA-256.
public struct BiohackBackupError: Error, Hashable, Sendable, CustomStringConvertible {
    public let message: String
    public init(_ message: String) { self.message = message }
    public var description: String { message }
}

/// Android `BiohackRestoreSummary`: what is in a vault, and what came of adding it.
public struct BiohackRestoreSummary: Sendable, Hashable {
    public var schemaVersion: Int
    public var exportedAtMs: Int64
    public var stackCount = 0, doseCount = 0, protocolCount = 0, observationCount = 0, evidenceCount = 0, metabolicCount = 0
    public var sailingCount = 0, biomarkerPanelCount = 0, scheduleCount = 0, customCompoundCount = 0, compoundOverrideCount = 0
    public var doseNoteCount = 0, foodSuppressionCount = 0, presetCount = 0, inventoryCount = 0
    public var stackRecipeCount = 0, programCount = 0, inventoryLotCount = 0, customBehaviourCount = 0
    /// Presets the file has with no unit. They are left out, because an amount without one cannot be read, and are not in `presetCount`.
    public var presetsWithoutUnitCount: Int = 0
    /// Doses that the phone which made the file could not read. They are in it as they are, and not in `doseCount`.
    public var unreadableDoseCount = 0
    /// What was not on this phone and is now: the doses, and everything else.
    public var addedDoses = 0, addedOthers = 0
    /// Entries that both have and that are not the same. The phone's stays.
    public var stayed = 0
    /// Doses of the file that the user deleted on this phone. They stay deleted.
    public var deletedHere = 0
    /// Doses of the file that were not added, because the journal has one in their place that it cannot read. That one stays as it is.
    public var dosesKeptUnread = 0
    /// Vials whose last day the file does not say, because it is from before version 7. It was worked out from the moment they expire, and
    /// a day can be off by one when nobody knows where the vial was mixed. `said` says how many.
    public var vialsWithWorkedOutLastDay: Int = 0

    public var totalRecords: Int {
        stackCount + doseCount + protocolCount + evidenceCount + metabolicCount + sailingCount + biomarkerPanelCount + scheduleCount +
            customCompoundCount + compoundOverrideCount + doseNoteCount + foodSuppressionCount + presetCount + inventoryCount +
            stackRecipeCount + programCount + inventoryLotCount + customBehaviourCount
    }
}

/// Persisted `goose_twin_state` row carried optionally inside the vault payload.
struct TwinStateRecord: Equatable, Sendable {
    var stateKey: String
    var schemaVersion: Int
    var payloadJson: String
    var updatedEpochSec: Int64
}

extension ParsedBiohackVault {
    /// Gives each vial that has only the moment it expires its last day (`InventoryLot.clockOfMixing`), and says how many there were. A
    /// file from before version 7 has no other date of a vial.
    mutating func datingVials(phone: PkZone) -> Int {
        var count = 0
        for (index, vial) in inventoryLots.enumerated() where vial.lastDayIso == nil {
            guard let expires = vial.expiresAtEpochSec else { continue }
            inventoryLots[index] = vial.withLastDay(zone: InventoryLot.clockOfMixing(
                vial.reconstitutedAtEpochSec ?? expires, own: doses.filter { $0.lotId == vial.id }, others: doses, phone: phone))
            count += 1
        }
        return count
    }
}

/// Android `ParsedBiohackVault`.
struct ParsedBiohackVault {
    var schemaVersion: Int
    var exportedAtMs: Int64
    var stack: [StackCompound] = []
    var doses: [DoseEvent] = []
    var protocols: [TrialRecord] = []
    var observationCount = 0
    var evidenceLedger: [EvidenceEntry] = []
    var metabolicLogs: [MetabolicDayLog] = []
    var sailingSessions: [StoredSailingSession] = []
    var biomarkerPanels: [BiomarkerPanel] = []
    var schedules: [DoseSchedule] = []
    var customCompounds: [PkCompoundSpec] = []
    var compoundOverrides: [PkCompoundOverride] = []
    var doseNotes: [DoseSessionNote] = []
    var foodSuppressions: [PkFoodSuppression] = []
    var presets: [PkPreset] = []
    var inventory: [PkInventoryItem] = []
    var captures: [DoseCaptureRecord] = []
    var rawDoses: [String: String] = [:]
    var recoveries: [String: String] = [:]
    var twinStates: [TwinStateRecord] = []
    var stackRecipes: [StackRecipeRecord] = []
    var programs: [ProgramRecord] = []
    var inventoryLots: [InventoryLot] = []
    var customBehaviours: [CustomBehaviourRecord] = []

    var summary: BiohackRestoreSummary {
        BiohackRestoreSummary(schemaVersion: schemaVersion, exportedAtMs: exportedAtMs, stackCount: stack.count, doseCount: doses.count,
                              protocolCount: protocols.count, observationCount: observationCount, evidenceCount: evidenceLedger.count,
                              metabolicCount: metabolicLogs.count, sailingCount: sailingSessions.count,
                              biomarkerPanelCount: biomarkerPanels.count, scheduleCount: schedules.count,
                              customCompoundCount: customCompounds.count, compoundOverrideCount: compoundOverrides.count,
                              doseNoteCount: doseNotes.count, foodSuppressionCount: foodSuppressions.count, presetCount: presets.count,
                              inventoryCount: inventory.count, stackRecipeCount: stackRecipes.count,
                              programCount: programs.count, inventoryLotCount: inventoryLots.count,
                              customBehaviourCount: customBehaviours.count)
    }
}

/// The deterministic offline vault (`BiohackJsonCodec.exportVaultJson` / `parseAndVerifyVaultJson`, `BiohackJsonCodec.kt:1070-1365`):
/// `goose-biohack-vault-v1..v6`, the payload's `JavaCanonicalJSON` form and its SHA-256.
public enum BiohackVaultCodec {
    public static let formatV1 = "goose-biohack-vault-v1"
    public static let formatV2 = "goose-biohack-vault-v2"
    public static let formatV3 = "goose-biohack-vault-v3"
    public static let formatV4 = "goose-biohack-vault-v4"
    public static let formatV5 = "goose-biohack-vault-v5"
    public static let format = "goose-biohack-vault-v6"
    public static let schemaVersion = 6

    /// The store's records as one vault document. `nowMs` is the host's clock (the core never reads time).
    static func exportVaultJson(nowMs: Int64, stack: [StackCompound], doses: [DoseEvent], protocols: [TrialRecord],
                                evidenceLedger: [EvidenceEntry], metabolicLogs: [MetabolicDayLog], sailingSessions: [StoredSailingSession],
                                biomarkerPanels: [BiomarkerPanel], schedules: [DoseSchedule], customCompounds: [PkCompoundSpec],
                                compoundOverrides: [PkCompoundOverride], doseNotes: [DoseSessionNote], foodSuppressions: [PkFoodSuppression],
                                presets: [PkPreset], inventory: [PkInventoryItem], capturePayloads: [OrgJsonObject],
                                rawDoses: [String: String], recoveries: [String: String],
                                twinStates: [TwinStateRecord] = [],
                                stackRecipes: [StackRecipeRecord] = [],
                                programs: [ProgramRecord] = [],
                                inventoryLots: [InventoryLot] = [],
                                customBehaviours: [CustomBehaviourRecord] = []) throws -> String {
        let less = String.kotlinLess
        let sortedProtocols = protocols.kotlinSortedBy { less($0.protocolSpec.trialId, $1.protocolSpec.trialId) }

        var observations: [OrgJson] = []
        for t in sortedProtocols {
            for (phase, list) in [("BASELINE", t.baselineObservations), ("ACTIVE", t.activeObservations), ("WASHOUT", t.washoutObservations)] {
                for obs in list.kotlinSortedBy({ less($0.date, $1.date) }) {
                    var o = OrgJsonObject()
                    o.put("trialId", t.protocolSpec.trialId)
                    o.put("phase", phase)
                    o.put("date", obs.date)
                    try o.put("metricValue", obs.metricValue)
                    if let taken = obs.doseTaken { o.put("doseTaken", taken) }
                    o.put("confounders", OrgJson.strings(obs.confounders.map(\.rawValue).sorted(by: less)))
                    observations.append(.object(o))
                }
            }
        }

        // Kotlin nests `JSONObject(encodeX(it))`: the encoded text re-parsed, so integral doubles come back as ints.
        func parsed<T>(_ items: [T], _ encode: (T) throws -> String) throws -> [OrgJson] {
            try items.map { .object(try OrgJson.parseObject(try encode($0))) }
        }
        var payload = OrgJsonObject()
        payload.put("stack", try parsed(stack.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeStack))
        payload.put("doses", try parsed(doses.kotlinSortedBy(doseOrder)) { try rawDoses[$0.id] ?? BiohackJsonCodec.encodeDose($0) })
        payload.put("protocols", try parsed(sortedProtocols, BiohackJsonCodec.encodeTrial))
        payload.put("observations", observations)
        payload.put("evidenceLedger", try parsed(evidenceLedger.kotlinSortedBy { less($0.evidenceId, $1.evidenceId) }, BiohackJsonCodec.encodeEvidence))
        payload.put("metabolicLogs", try parsed(metabolicLogs.kotlinSortedBy { less($0.date, $1.date) }, BiohackJsonCodec.encodeMetabolic))
        payload.put("sailingSessions", try parsed(sailingSessions.kotlinSortedBy { less($0.report.sessionId, $1.report.sessionId) },
                                                  BiohackJsonCodec.encodeSailing))
        payload.put("biomarkerPanels", try parsed(biomarkerPanels.kotlinSortedBy { $0.date != $1.date ? less($0.date, $1.date) : less($0.panelId, $1.panelId) },
                                                  BiohackJsonCodec.encodePanel))
        payload.put("schedules", try parsed(schedules.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeSchedule))
        payload.put("customCompounds", try parsed(customCompounds.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeCustomCompound))
        payload.put("compoundOverrides", try parsed(compoundOverrides.kotlinSortedBy { less($0.compoundId, $1.compoundId) },
                                                    BiohackJsonCodec.encodeCompoundOverride))
        payload.put("doseNotes", try parsed(doseNotes.kotlinSortedBy(noteOrder), BiohackJsonCodec.encodeDoseNote))
        payload.put("foodSuppressions", try parsed(foodSuppressions.kotlinSortedBy { less($0.externalRefId, $1.externalRefId) },
                                                   BiohackJsonCodec.encodeFoodSuppression))
        payload.put("presets", try parsed(presets.kotlinSortedBy { a, b in
            if a.compoundId != b.compoundId { return less(a.compoundId, b.compoundId) }
            if a.createdAtEpochSec != b.createdAtEpochSec { return a.createdAtEpochSec < b.createdAtEpochSec }
            return less(a.id, b.id)
        }, BiohackJsonCodec.encodePreset))
        payload.put("doseCaptures", capturePayloads.map(OrgJson.object))
        var recoveryObject = OrgJsonObject()
        for (k, v) in recoveries { recoveryObject.put(k, v) }
        payload.put("recoveries", recoveryObject)
        payload.put("inventory", try parsed(inventory.kotlinSortedBy { less($0.compoundId, $1.compoundId) }, BiohackJsonCodec.encodeInventory))
        if !twinStates.isEmpty {
            let encodedTwins: [OrgJson] = twinStates.kotlinSortedBy { less($0.stateKey, $1.stateKey) }.map { row in
                var o = OrgJsonObject()
                o.put("stateKey", row.stateKey)
                o.put("schemaVersion", row.schemaVersion)
                o.put("payloadJson", row.payloadJson)
                o.put("updatedEpochSec", row.updatedEpochSec)
                return .object(o)
            }
            payload.put("twinStates", encodedTwins)
        }
        if !stackRecipes.isEmpty {
            payload.put("stackRecipes", try parsed(stackRecipes.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeStackRecipe))
        }
        if !programs.isEmpty {
            payload.put("programs", try parsed(programs.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeProgram))
        }
        if !inventoryLots.isEmpty {
            payload.put("inventoryLots", try parsed(inventoryLots.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeInventoryLot))
        }
        if !customBehaviours.isEmpty {
            payload.put("customBehaviours", try parsed(customBehaviours.kotlinSortedBy { less($0.id, $1.id) }, BiohackJsonCodec.encodeCustomBehaviour))
        }

        let canonical = JavaCanonicalJSON.canonicalize(payload)
        return "{\n" +
            "  \"format\": \(JavaCanonicalJSON.quote(format)),\n" +
            "  \"schemaVersion\": \(schemaVersion),\n" +
            "  \"exportedAtMs\": \(nowMs),\n" +
            "  \"sha256\": \(JavaCanonicalJSON.quote(Sha256.hex(canonical))),\n" +
            "  \"payload\": \(canonical)\n" +
            "}\n"
    }

    /// Verifies vault format, version, SHA-256, and record decodability without exposing internal parsed state.
    public static func verifyVaultJson(_ json: String) throws {
        _ = try parseAndVerifyVaultJson(json)
    }

    /// Parses and verifies before anything is written: an unknown format or version, a missing field, a SHA-256 mismatch or a
    /// record that does not decode throws `BiohackBackupError`.
    static func parseAndVerifyVaultJson(_ json: String) throws -> ParsedBiohackVault {
        if json.isKotlinBlank { throw BiohackBackupError("Biohack vault JSON is empty") }
        let root: OrgJsonObject
        do { root = try OrgJson.parseObject(json) } catch { throw BiohackBackupError("Malformed Biohack vault JSON: \(error)") }

        let format = root.optString("format", "")
        if !format.isEmpty && ![formatV1, formatV2, formatV3, formatV4, formatV5, Self.format].contains(format) {
            throw BiohackBackupError("Unsupported Biohack vault format: '\(format)'")
        }
        if !root.has("schemaVersion") { throw BiohackBackupError("Biohack vault missing required field: schemaVersion") }
        let version: Int
        do { version = try root.getInt("schemaVersion") } catch { throw BiohackBackupError("Invalid Biohack vault schemaVersion") }
        if !(1...6).contains(version) { throw BiohackBackupError("Unsupported Biohack vault schemaVersion: \(version)") }
        let exportedAtMs: Int64
        do { exportedAtMs = try root.getLong("exportedAtMs") } catch { throw BiohackBackupError("Biohack vault missing or invalid exportedAtMs") }
        let expectedSha = root.optString("sha256", "").lowercasedUS
        if expectedSha.utf16.count != 64 || !expectedSha.utf8.allSatisfy({ (0x30...0x39).contains($0) || (0x61...0x66).contains($0) }) {
            throw BiohackBackupError("Biohack vault missing or malformed sha256 checksum")
        }
        guard let payload = root.optJSONObject("payload") else { throw BiohackBackupError("Biohack vault missing payload object") }
        let actualSha = JavaCanonicalJSON.sha256Hex(payload)
        if !constantTimeEquals(expectedSha, actualSha) {
            throw BiohackBackupError("Biohack vault checksum mismatch (expected \(expectedSha), got \(actualSha)): file may be tampered or corrupted")
        }

        do {
            return try decodePayload(payload, version: version, exportedAtMs: exportedAtMs)
        } catch let error as BiohackBackupError {
            throw error
        } catch {
            throw BiohackBackupError("Malformed Biohack vault record payload: \(error)")
        }
    }

    private static func decodePayload(_ payload: OrgJsonObject, version: Int, exportedAtMs: Int64) throws -> ParsedBiohackVault {
        func objects(_ key: String) throws -> [OrgJsonObject] {
            guard let arr = payload.optJSONArray(key) else { return [] }
            return try arr.indices.map { try arr.getJSONObject($0) }
        }
        var v = ParsedBiohackVault(schemaVersion: version, exportedAtMs: exportedAtMs)
        v.stack = try objects("stack").map { try BiohackJsonCodec.decodeStack(try $0.toString()) }
        let rawDoses = try objects("doses").map { (try $0.getString("id"), try $0.toString()) }
        v.doses = try rawDoses.map { try BiohackJsonCodec.decodeDose($0.1) }
        if version >= 5 {
            let arr = try payload.getJSONArray("doseCaptures")
            v.captures = try arr.indices.map { try DoseCaptureRecord.decode(try arr.getJSONObject($0)) }
        }
        try pkRequire(Set(rawDoses.map(\.0)).count == v.doses.count, "Duplicate dose ID")
        try pkRequire(Set(v.captures.map(\.original.id)).count == v.captures.count, "Duplicate capture ID")
        // A dose that cannot be read is in the journal too (`SqliteBiohackStore.unreadableDosesKey`).
        let unreadable = try objects("twinStates").filter { $0.optString("stateKey", "") == SqliteBiohackStore.unreadableDosesKey }.flatMap {
            (try? JSONDecoder().decode([[String: String]].self, from: Data($0.optString("payloadJson", "").utf8))) ?? []
        }.compactMap { UndoLog.Record(cells: $0).text("id") }
        let liveIds = Set(rawDoses.map(\.0) + unreadable)
        try pkRequire(v.captures.allSatisfy { liveIds.contains($0.original.id) == ($0.retirement == nil) }, "Capture and journal disagree")
        var originals: [String: DoseStack?] = [:]
        for c in v.captures { originals[c.original.id] = c.original.stack }
        try pkRequire(v.doses.allSatisfy { (originals[$0.id] ?? nil) == $0.stack }, "Stack and journal disagree")
        for group in Set(originals.values.compactMap { $0 }) {
            try pkRequire(group.memberIds.allSatisfy { (originals[$0] ?? nil) == group }, "A stack member is missing from the backup.")
        }
        v.protocols = try objects("protocols").map { try BiohackJsonCodec.decodeTrial(try $0.toString()) }
        if let obs = payload.optJSONArray("observations") ?? payload.optJSONArray("dailyLogs") {
            v.observationCount = obs.count
        } else {
            v.observationCount = v.protocols.reduce(0) { $0 + $1.baselineObservations.count + $1.activeObservations.count + $1.washoutObservations.count }
        }
        v.evidenceLedger = try objects("evidenceLedger").map { try BiohackJsonCodec.decodeEvidence(try $0.toString()) }
        v.metabolicLogs = try objects("metabolicLogs").map { try BiohackJsonCodec.decodeMetabolic(try $0.toString()) }
        v.sailingSessions = try objects("sailingSessions").map { try BiohackJsonCodec.decodeSailing(try $0.toString()) }
        v.biomarkerPanels = try objects("biomarkerPanels").map { try BiohackJsonCodec.decodePanel(try $0.toString()) }
        v.customCompounds = try objects("customCompounds").map { try BiohackJsonCodec.decodeCustomCompound(try $0.toString()) }
        let customs = v.customCompounds
        v.schedules = try objects("schedules").map {
            try BiohackStoreValidation.validateSchedule(try BiohackJsonCodec.decodeSchedule(try $0.toString()), customCompounds: customs)
        }
        v.compoundOverrides = try objects("compoundOverrides").map {
            try BiohackStoreValidation.validateAndNormalizeOverride(try BiohackJsonCodec.decodeCompoundOverride(try $0.toString()), customCompounds: customs)
        }
        v.doseNotes = try objects("doseNotes").map { try BiohackJsonCodec.decodeDoseNote(try $0.toString()) }
        v.foodSuppressions = try objects("foodSuppressions").map { try BiohackJsonCodec.decodeFoodSuppression(try $0.toString()) }
        v.presets = try objects("presets").map { try BiohackJsonCodec.decodePreset(try $0.toString()) }
        v.inventory = try objects("inventory").map { try BiohackJsonCodec.decodeInventory(try $0.toString()) }
        v.rawDoses = Dictionary(rawDoses, uniquingKeysWith: { _, last in last })
        if let rows = payload.optJSONObject("recoveries") {
            for key in rows.keys { v.recoveries[key] = try rows.getString(key) }
        }
        if let twins = payload.optJSONArray("twinStates") {
            v.twinStates = try twins.indices.map { idx in
                let obj = try twins.getJSONObject(idx)
                return TwinStateRecord(
                    stateKey: try obj.getString("stateKey"),
                    schemaVersion: max(1, try obj.getInt("schemaVersion")),
                    payloadJson: try obj.getString("payloadJson"),
                    updatedEpochSec: try obj.getLong("updatedEpochSec")
                )
            }
        }
        v.stackRecipes = try objects("stackRecipes").map { try BiohackJsonCodec.decodeStackRecipe(try $0.toString()) }
        v.programs = try objects("programs").map { try BiohackJsonCodec.decodeProgram(try $0.toString()) }
        v.inventoryLots = try objects("inventoryLots").map { try BiohackJsonCodec.decodeInventoryLot(try $0.toString()) }
        v.customBehaviours = try objects("customBehaviours").map { try BiohackJsonCodec.decodeCustomBehaviour(try $0.toString()) }
        return v
    }

    private static func constantTimeEquals(_ a: String, _ b: String) -> Bool {
        let x = Array(a.utf16), y = Array(b.utf16)
        if x.count != y.count { return false }
        var diff: UInt16 = 0
        for i in x.indices { diff |= x[i] ^ y[i] }
        return diff == 0
    }
}
