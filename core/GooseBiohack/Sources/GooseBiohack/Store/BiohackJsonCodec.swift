import Foundation

/// Swift port of `BiohackStore.kt` `BiohackJsonCodec`: the payload JSON of every `goose_biohack.sqlite` row, with the same
/// keys, key order, optional-key rules, decode defaults and `org.json` number/escape formats (see `OrgJson`). Unknown keys
/// are ignored on decode; callers that must keep them work on the raw payload (`correctedDosePayload`, `deletedRaw`).
/// Every decoded record goes through its validating init (D34 B4).
public enum BiohackJsonCodec {

    // MARK: Enum parsing

    static func parseEnumOrDefault<E: RawRepresentable & CaseIterable>(_ raw: String?, _ fallback: E) -> E where E.RawValue == String {
        guard let raw, !raw.isKotlinBlank else { return fallback }
        let trimmed = raw.kotlinTrimmed
        return E.allCases.first { $0.rawValue.equalsIgnoreCase(trimmed) } ?? fallback
    }

    static func parseRouteOrigin(_ raw: String?) -> DoseRouteOrigin {
        guard let raw, !raw.isKotlinBlank else { return .omitted }
        let trimmed = raw.kotlinTrimmed
        if let match = Route.allCases.first(where: { $0.rawValue.equalsIgnoreCase(trimmed) }) {
            return .recorded(match)
        }
        return .unrecognized(raw)
    }

    static func parseEnumStrict<E: RawRepresentable & CaseIterable>(_ raw: String, _ field: String) throws -> E where E.RawValue == String {
        let trimmed = raw.kotlinTrimmed
        try pkRequire(!trimmed.isEmpty, "\(field) must not be blank")
        guard let v = E.allCases.first(where: { $0.rawValue.equalsIgnoreCase(trimmed) }) else {
            throw PkInvalidArgument("Unrecognized \(field): '\(raw)'")
        }
        return v
    }

    /// Kotlin `Enum.valueOf(name)`: exact, case-sensitive.
    static func valueOf<E: RawRepresentable>(_ raw: String) throws -> E where E.RawValue == String {
        guard let v = E(rawValue: raw) else { throw PkInvalidArgument("No enum constant \(E.self).\(raw)") }
        return v
    }

    static func parseDoseUnitStrict(_ raw: String) throws -> DoseUnit {
        try pkRequire(!raw.isKotlinBlank, "DoseUnit must not be blank")
        guard let unit = DoseUnit(code: raw) else { throw PkInvalidArgument("Unrecognized DoseUnit: '\(raw)'") }
        return unit
    }

    /// The unit stored beside an amount. A blank one is from before units were stored, when every dose was in mg. One that is
    /// there and is not a unit is refused, never read as mg: that would make 250 µg into 250 mg.
    static func parseStoredDoseUnit(_ raw: String?) throws -> DoseUnit {
        guard let raw, !raw.isKotlinBlank else { return .mg }
        return try parseDoseUnitStrict(raw)
    }

    static func confounders(_ arr: [OrgJson]?) -> Set<ConfounderType> { Set(orderedConfounders(arr)) }

    /// Kotlin `buildSet { ... }` over the array: decoded order, first occurrence wins, unknown names dropped.
    static func orderedConfounders(_ arr: [OrgJson]?) -> [ConfounderType] {
        DailyTrialObservation.unique((arr ?? []).compactMap { ConfounderType(rawValue: $0.asString) })
    }

    // MARK: Stack

    package static func encodeStack(_ item: StackCompound) throws -> String {
        var o = OrgJsonObject()
        o.put("id", item.id)
        if let row = item.rowId { o.put("rowId", row) }
        o.put("name", item.name)
        try o.put("defaultDoseMg", item.defaultDoseMg)
        try o.put("halfLifeHours", item.halfLifeHours)
        o.put("timingLabel", item.timingLabel)
        o.put("active", item.active)
        return try o.toString()
    }

    package static func decodeStack(_ json: String) throws -> StackCompound {
        let o = try OrgJson.parseObject(json)
        var item = StackCompound(id: try o.getString("id"), name: try o.getString("name"), defaultDoseMg: try o.getDouble("defaultDoseMg"),
                                 halfLifeHours: try o.getDouble("halfLifeHours"), timingLabel: o.optString("timingLabel", ""),
                                 active: o.optBoolean("active", true))
        item.rowId = nonBlank(o.optString("rowId", ""))
        return item
    }

    // MARK: Dose

    static func encodeDoseObject(_ d: DoseEvent) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", d.id)
        o.put("compoundId", d.compoundId)
        o.put("compoundName", d.compoundName)
        if let stack = d.stack {
            var s = OrgJsonObject()
            s.put("name", stack.recipe.name)
            s.put("signature", stack.recipe.signature)
            s.put("version", stack.version)
            s.put("members", OrgJson.strings(stack.memberIds))
            o.put("doseStack", s)
        }
        try o.put("doseMg", d.doseMg)
        o.put("takenAtEpochSec", d.takenAtEpochSec)
        try o.put("halfLifeHours", d.halfLifeHours)
        if d.journalQuantity == nil {
            try o.put("doseAmount", d.doseAmount)
            o.put("doseUnit", d.doseUnit.rawValue)
            switch d.routeOrigin {
            case .recorded(let r): o.put("route", r.rawValue)
            case .unrecognized(let raw): o.put("route", raw)
            case .omitted: break
            }
            o.put("formulation", d.formulation.rawValue)
            o.put("fedState", d.fedState.rawValue)
        } else {
            // An amount in the user's own words has no number here. What a reader could not suppose is written all the same.
            if d.doseUnit != .mg { o.put("doseUnit", d.doseUnit.rawValue) }
            switch d.routeOrigin {
            case .recorded(let r): o.put("route", r.rawValue)
            case .unrecognized(let raw): o.put("route", raw)
            case .omitted: break
            }
            if d.formulation != .immediateRelease { o.put("formulation", d.formulation.rawValue) }
            if d.fedState != .auto { o.put("fedState", d.fedState.rawValue) }
        }
        if let s = d.scheduleId { o.put("scheduleId", s) }
        o.put("doseUnknown", d.doseUnknown)
        if !d.note.isEmpty { o.put("note", d.note) }
        if let h = d.overrideHalfLifeHours { try o.put("overrideHalfLifeHours", h) }
        o.put("sourceKind", d.sourceKind.rawValue)
        if let r = d.externalRefId { o.put("externalRefId", r) }
        o.put("userModified", d.userModified)
        if let off = d.utcOffsetSeconds { o.put("utcOffsetSeconds", off) }
        if let q = d.journalQuantity {
            var j = OrgJsonObject()
            j.put("amount", q.amount)
            j.put("unit", q.unit)
            o.put("journalQuantity", j)
        }
        if let s = d.injectionSite { o.put("injectionSite", s.rawValue) }
        if let src = d.injectionSiteSource { o.put("injectionSiteSource", src) }
        if let p = d.programId { o.put("programId", p) }
        if let l = d.lotId { o.put("lotId", l) }
        if let pr = d.presetId { o.put("presetId", pr) }
        if let sc = d.stackCaptureId { o.put("stackCaptureId", sc) }
        if let si = d.scheduleStepIndex { o.put("scheduleStepIndex", si) }
        if let tid = d.trialId { o.put("trialId", tid) }
        // For Android, which has the same dose. It is never stored, because the store writes no dose that has it.
        if let rest = d.unreadable {
            var u = OrgJsonObject()
            if let amount = rest.amount, amount.isFinite { try u.put("amount", amount) }
            if let unit = rest.unit { u.put("unit", unit) }
            o.put("unreadable", u)
        }
        return o
    }

    package static func encodeDose(_ d: DoseEvent) throws -> String { try encodeDoseObject(d).toString() }

    package static func decodeDose(_ json: String) throws -> DoseEvent {
        if let fast = try decodeDoseFast(json) { return fast }
        return try decodeDose(try OrgJson.parseObject(json))
    }

    /// Single-pass UTF-8 scanner for flat `DoseEvent` payloads; returns `nil` so callers fall back to `OrgJson` on
    /// nested objects (`doseStack`, `journalQuantity`), `\u` escapes, coerced literals, or unusual tokens.
    static func decodeDoseFast(_ json: String) throws -> DoseEvent? {
        var copy = json
        return try copy.withUTF8 { buf -> DoseEvent? in
            let n = buf.count
            var i = 0
            func skipWs() {
                while i < n {
                    let b = buf[i]
                    if b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D { i += 1 } else { break }
                }
            }
            func matchNull() -> Bool {
                if i + 4 <= n && buf[i] == 0x6E && buf[i + 1] == 0x75 && buf[i + 2] == 0x6C && buf[i + 3] == 0x6C {
                    let after = i + 4
                    if after == n || buf[after] == 0x2C || buf[after] == 0x7D || buf[after] == 0x20 || buf[after] == 0x09 || buf[after] == 0x0A || buf[after] == 0x0D {
                        i = after
                        return true
                    }
                }
                return false
            }
            func readString() -> String? {
                guard i < n, buf[i] == 0x22 else { return nil }
                i += 1
                let start = i
                var hasEscape = false
                while i < n {
                    let b = buf[i]
                    if b == 0x22 {
                        let end = i
                        i += 1
                        if !hasEscape { return String(decoding: buf[start..<end], as: UTF8.self) }
                        var out: [UInt8] = []
                        out.reserveCapacity(end - start)
                        var j = start
                        while j < end {
                            let c = buf[j]
                            if c != 0x5C {
                                out.append(c)
                                j += 1
                            } else {
                                j += 1
                                guard j < end else { return nil }
                                switch buf[j] {
                                case 0x22: out.append(0x22)
                                case 0x5C: out.append(0x5C)
                                case 0x2F: out.append(0x2F)
                                case 0x62: out.append(0x08)
                                case 0x66: out.append(0x0C)
                                case 0x6E: out.append(0x0A)
                                case 0x72: out.append(0x0D)
                                case 0x74: out.append(0x09)
                                default: return nil
                                }
                                j += 1
                            }
                        }
                        return String(decoding: out, as: UTF8.self)
                    }
                    if b == 0x5C {
                        hasEscape = true
                        i += 2
                    } else if b < 0x20 {
                        return nil
                    } else {
                        i += 1
                    }
                }
                return nil
            }
            func readBareToken() -> String? {
                let start = i
                if i < n, buf[i] == 0x2B { return nil }
                while i < n {
                    let b = buf[i]
                    if b == 0x2C || b == 0x7D || b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D { break }
                    if b == 0x7B || b == 0x5B || b == 0x22 { return nil }
                    i += 1
                }
                guard i > start else { return nil }
                return String(decoding: buf[start..<i], as: UTF8.self)
            }
            func readBool() -> Bool? {
                guard let tok = readBareToken() else { return nil }
                if tok == "true" { return true }
                if tok == "false" { return false }
                return nil
            }
            func readFiniteDouble() -> Double? {
                guard let tok = readBareToken(), let v = Double(tok), v.isFinite else { return nil }
                return v
            }
            func readInt64() -> Int64? {
                guard let tok = readBareToken() else { return nil }
                return Int64(tok)
            }
            func readInt() -> Int? {
                guard let tok = readBareToken() else { return nil }
                return Int(tok)
            }

            skipWs()
            guard i < n, buf[i] == 0x7B else { return nil }
            i += 1
            skipWs()
            if i < n, buf[i] == 0x7D { return nil }

            var id: String?
            var compoundId: String?
            var compoundName: String?
            var doseMg: Double?
            var takenAtEpochSec: Int64?
            var halfLifeHours: Double?
            var doseAmount: Double?
            var doseUnitRaw: String?
            var routeRaw: String?
            var formulationRaw: String?
            var fedStateRaw: String?
            var scheduleId: String?
            var doseUnknown = false
            var note = ""
            var overrideHalfLifeHours: Double?
            var sourceKindRaw: String?
            var externalRefId: String?
            var userModified = false
            var utcOffsetSeconds: Int?
            var injectionSiteRaw: String?
            var injectionSiteSource: String?
            var programId: String?
            var lotId: String?
            var presetId: String?
            var stackCaptureId: String?
            var scheduleStepIndex: Int?
            var trialId: String?

            while true {
                skipWs()
                guard let key = readString() else { return nil }
                skipWs()
                guard i < n, buf[i] == 0x3A else { return nil }
                i += 1
                skipWs()
                guard i < n else { return nil }
                switch key {
                case "id":
                    guard let s = readString() else { return nil }; id = s
                case "compoundId":
                    guard let s = readString() else { return nil }; compoundId = s
                case "compoundName":
                    guard let s = readString() else { return nil }; compoundName = s
                case "doseMg":
                    guard let v = readFiniteDouble() else { return nil }; doseMg = v
                case "takenAtEpochSec":
                    guard let v = readInt64() else { return nil }; takenAtEpochSec = v
                case "halfLifeHours":
                    guard let v = readFiniteDouble() else { return nil }; halfLifeHours = v
                case "doseAmount":
                    if matchNull() { doseAmount = nil } else { guard let v = readFiniteDouble() else { return nil }; doseAmount = v }
                case "doseUnit":
                    if matchNull() { doseUnitRaw = nil } else { guard let s = readString() else { return nil }; doseUnitRaw = s }
                case "route":
                    if matchNull() { routeRaw = nil } else { guard let s = readString() else { return nil }; routeRaw = s }
                case "formulation":
                    guard let s = readString() else { return nil }; formulationRaw = s
                case "fedState":
                    guard let s = readString() else { return nil }; fedStateRaw = s
                case "scheduleId":
                    if matchNull() { scheduleId = nil } else { guard let s = readString() else { return nil }; scheduleId = s }
                case "doseUnknown":
                    guard let b = readBool() else { return nil }; doseUnknown = b
                case "note":
                    guard let s = readString() else { return nil }; note = s
                case "overrideHalfLifeHours":
                    if matchNull() { overrideHalfLifeHours = nil } else {
                        guard let v = readFiniteDouble() else { return nil }
                        overrideHalfLifeHours = v > 0.0 ? v : nil
                    }
                case "sourceKind":
                    guard let s = readString() else { return nil }; sourceKindRaw = s
                case "externalRefId":
                    if matchNull() { externalRefId = nil } else { guard let s = readString() else { return nil }; externalRefId = s }
                case "userModified":
                    guard let b = readBool() else { return nil }; userModified = b
                case "utcOffsetSeconds":
                    if matchNull() { utcOffsetSeconds = nil } else { guard let v = readInt() else { return nil }; utcOffsetSeconds = v }
                case "injectionSite":
                    if matchNull() { injectionSiteRaw = nil } else { guard let s = readString() else { return nil }; injectionSiteRaw = nonBlank(s) }
                case "injectionSiteSource":
                    if matchNull() { injectionSiteSource = nil } else { guard let s = readString() else { return nil }; injectionSiteSource = s }
                case "programId":
                    if matchNull() { programId = nil } else { guard let s = readString() else { return nil }; programId = s }
                case "lotId":
                    if matchNull() { lotId = nil } else { guard let s = readString() else { return nil }; lotId = s }
                case "presetId":
                    if matchNull() { presetId = nil } else { guard let s = readString() else { return nil }; presetId = s }
                case "stackCaptureId":
                    if matchNull() { stackCaptureId = nil } else { guard let s = readString() else { return nil }; stackCaptureId = s }
                case "scheduleStepIndex":
                    if matchNull() { scheduleStepIndex = nil } else { guard let v = readInt() else { return nil }; scheduleStepIndex = v }
                case "trialId":
                    if matchNull() { trialId = nil } else { guard let s = readString() else { return nil }; trialId = s }
                case "doseStack", "journalQuantity":
                    if !matchNull() { return nil }
                default:
                    if buf[i] == 0x22 {
                        guard readString() != nil else { return nil }
                    } else if buf[i] == 0x7B || buf[i] == 0x5B {
                        return nil
                    } else if !matchNull() {
                        guard let tok = readBareToken(),
                              tok == "true" || tok == "false" || (Double(tok)?.isFinite == true)
                        else { return nil }
                    }
                }
                skipWs()
                guard i < n else { return nil }
                if buf[i] == 0x2C {
                    i += 1
                    continue
                }
                if buf[i] == 0x7D {
                    i += 1
                    break
                }
                return nil
            }
            skipWs()
            guard i == n,
                  let resolvedId = id,
                  let resolvedCompoundId = compoundId,
                  let resolvedCompoundName = compoundName,
                  let resolvedDoseMg = doseMg,
                  let resolvedTakenAt = takenAtEpochSec,
                  let resolvedHalfLife = halfLifeHours
            else { return nil }

            // An amount without a unit, or with one nobody knows, goes to the full decoder.
            guard let unitRaw = doseUnitRaw ?? (doseAmount == nil ? DoseUnit.mg.rawValue : nil),
                  let resolvedUnit = try? BiohackJsonCodec.parseDoseUnitStrict(unitRaw) else { return nil }
            let resolvedSite = injectionSiteRaw.flatMap(InjectionSite.fromCode)
            let resolvedRouteOrigin = parseRouteOrigin(routeRaw)
            return try DoseEvent(
                resolvedId, resolvedCompoundId, resolvedCompoundName, resolvedDoseMg, resolvedTakenAt,
                resolvedHalfLife, doseAmount: doseAmount ?? resolvedDoseMg, doseUnit: resolvedUnit,
                route: resolvedRouteOrigin.recordedRouteOrOral,
                formulation: parseEnumOrDefault(formulationRaw, Formulation.immediateRelease),
                fedState: parseEnumOrDefault(fedStateRaw, FedState.auto),
                scheduleId: scheduleId, doseUnknown: doseUnknown, note: note,
                overrideHalfLifeHours: overrideHalfLifeHours,
                sourceKind: DoseSourceKind.fromCodeOrDefault(sourceKindRaw ?? "", default: .manual),
                externalRefId: externalRefId, userModified: userModified, journalQuantity: nil,
                utcOffsetSeconds: utcOffsetSeconds, stack: nil,
                injectionSite: resolvedSite, injectionSiteSource: injectionSiteSource,
                programId: programId, lotId: lotId, presetId: presetId,
                stackCaptureId: stackCaptureId, scheduleStepIndex: scheduleStepIndex,
                trialId: trialId, routeOrigin: resolvedRouteOrigin)
        }
    }

    static func decodeDose(_ o: OrgJsonObject) throws -> DoseEvent {
        let doseMg = try o.getDouble("doseMg")
        let unitRaw = o.has("doseUnit") && !o.isNull("doseUnit") ? nonBlank(o.optString("doseUnit", "")) : nil
        let doseUnit = try parseStoredDoseUnit(unitRaw)
        var doseAmount = o.has("doseAmount") && !o.isNull("doseAmount") ? try o.getDouble("doseAmount") : doseMg
        if unitRaw == nil, doseAmount != doseMg {
            // The amount lost its unit. `doseMg` still says what it was.
            try pkRequire(doseMg > 0, "This dose has an amount and no unit.")
            doseAmount = doseMg
        }
        let override: Double? = o.has("overrideHalfLifeHours") && !o.isNull("overrideHalfLifeHours")
            ? try o.getDouble("overrideHalfLifeHours").nilUnless { $0.isFinite && $0 > 0.0 } : nil
        let id = try o.getString("id")
        var stack: DoseStack?
        if let group = o.optJSONObject("doseStack") {
            let members = try group.getJSONArray("members")
            let decoded = try DoseStack(recipe: StackRecipe(name: try group.getString("name"), signature: try group.getString("signature")),
                                        version: try group.getInt("version"), memberIds: members.indices.map { try members.getString($0) })
            try pkRequire(decoded.memberIds.contains(id), "Failed requirement.")
            stack = decoded
        }
        let journal = try o.optJSONObject("journalQuantity").map { try JournalQuantity(amount: try $0.getString("amount"), unit: try $0.getString("unit")) }
        func optStr(_ key: String) -> String? { o.has(key) && !o.isNull(key) ? o.optString(key, "") : nil }
        let site = optStr("injectionSite").flatMap(InjectionSite.fromCode)
        let routeOrigin = parseRouteOrigin(optStr("route"))
        return try DoseEvent(
            id, try o.getString("compoundId"), try o.getString("compoundName"), doseMg, try o.getLong("takenAtEpochSec"),
            try o.getDouble("halfLifeHours"), doseAmount: doseAmount, doseUnit: doseUnit,
            route: routeOrigin.recordedRouteOrOral,
            formulation: parseEnumOrDefault(o.optString("formulation", ""), Formulation.immediateRelease),
            fedState: parseEnumOrDefault(o.optString("fedState", ""), FedState.auto),
            scheduleId: optStr("scheduleId"), doseUnknown: o.optBoolean("doseUnknown", false), note: o.optString("note", ""),
            overrideHalfLifeHours: override,
            sourceKind: DoseSourceKind.fromCodeOrDefault(o.optString("sourceKind", ""), default: .manual),
            externalRefId: optStr("externalRefId"), userModified: o.optBoolean("userModified", false), journalQuantity: journal,
            utcOffsetSeconds: o.isNull("utcOffsetSeconds") ? nil : try o.getInt("utcOffsetSeconds"), stack: stack,
            injectionSite: site, injectionSiteSource: optStr("injectionSiteSource"),
            programId: optStr("programId"), lotId: optStr("lotId"), presetId: optStr("presetId"),
            stackCaptureId: optStr("stackCaptureId"),
            scheduleStepIndex: o.has("scheduleStepIndex") && !o.isNull("scheduleStepIndex") ? try o.getInt("scheduleStepIndex") : nil,
            trialId: optStr("trialId"), routeOrigin: routeOrigin)
    }

    private static func nonBlank(_ s: String) -> String? { s.isKotlinBlank ? nil : s }

    // MARK: Dose notes and suppressions

    static func encodeDoseNoteObject(_ n: DoseSessionNote) -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", n.id)
        o.put("doseId", n.doseId)
        o.put("recordedAtEpochSec", n.recordedAtEpochSec)
        if let m = n.mood { o.put("mood", m.rawValue) }
        if let i = n.intensity { o.put("intensity", i) }
        o.put("tags", OrgJson.strings(n.tags))
        if !n.text.isEmpty { o.put("text", n.text) }
        return o
    }

    package static func encodeDoseNote(_ n: DoseSessionNote) throws -> String { try encodeDoseNoteObject(n).toString() }

    package static func decodeDoseNote(_ json: String) throws -> DoseSessionNote { try decodeDoseNote(try OrgJson.parseObject(json)) }

    static func decodeDoseNote(_ o: OrgJsonObject) throws -> DoseSessionNote {
        let mood = o.has("mood") && !o.isNull("mood") ? DoseNoteMood.fromCodeOrNull(o.optString("mood", "")) : nil
        let intensity: Int? = o.has("intensity") && !o.isNull("intensity") ? try o.getInt("intensity").nilUnless { (1...5).contains($0) } : nil
        return try DoseSessionNote(id: try o.getString("id"), doseId: try o.getString("doseId"),
                                   recordedAtEpochSec: try o.getLong("recordedAtEpochSec"), mood: mood, intensity: intensity,
                                   tags: tags(o.optJSONArray("tags")), text: o.optString("text", ""))
    }

    static func tags(_ arr: [OrgJson]?) -> [String] {
        guard let arr else { return [] }
        return arr.indices.map { arr.optString($0, "").kotlinTrimmed }.filter { !$0.isEmpty }
    }

    static func encodeFoodSuppressionObject(_ s: PkFoodSuppression) -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("externalRefId", s.externalRefId)
        o.put("reason", s.reason)
        o.put("suppressedAtEpochSec", s.suppressedAtEpochSec)
        return o
    }

    package static func encodeFoodSuppression(_ s: PkFoodSuppression) throws -> String { try encodeFoodSuppressionObject(s).toString() }

    package static func decodeFoodSuppression(_ json: String) throws -> PkFoodSuppression {
        try decodeFoodSuppression(try OrgJson.parseObject(json))
    }

    static func decodeFoodSuppression(_ o: OrgJsonObject) throws -> PkFoodSuppression {
        try PkFoodSuppression(externalRefId: try o.getString("externalRefId"), reason: try o.getString("reason"),
                              suppressedAtEpochSec: try o.getLong("suppressedAtEpochSec"))
    }

    // MARK: Schedules

    static func encodeTitrationStep(_ step: TitrationStep) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("stepIndex", step.stepIndex)
        try o.put("doseAmount", step.doseQuantity.amount)
        o.put("doseUnit", step.doseQuantity.unit.rawValue)
        try o.put("intervalHours", step.intervalHours)
        o.put("durationDays", step.durationDays)
        if !step.label.isEmpty { o.put("label", step.label) }
        if let r = step.route { o.put("route", r.rawValue) }
        if let f = step.formulation { o.put("formulation", f.rawValue) }
        if let m = step.targetLocalMin { o.put("targetLocalMin", m) }
        if step.stepKind != .active { o.put("stepKind", step.stepKind.rawValue) }
        return o
    }

    /// D34 B1/B4: a decoded step is validated (Kotlin `TitrationStep.init`), including the 32-bit `durationDays` bound.
    static func decodeTitrationStep(_ o: OrgJsonObject) throws -> TitrationStep {
        let route = o.has("route") && !o.isNull("route") ? Route.fromCodeOrDefault(o.optString("route", "")) : nil
        let formulation: Formulation? = o.has("formulation") && !o.isNull("formulation")
            ? parseEnumOrDefault(o.optString("formulation", ""), Formulation.immediateRelease) : nil
        let targetLocalMin: Int? = o.has("targetLocalMin") && !o.isNull("targetLocalMin") ? try o.getInt("targetLocalMin") : nil
        let stepKind: ScheduleStepKind = o.has("stepKind") && !o.isNull("stepKind")
            ? parseEnumOrDefault(o.optString("stepKind", ""), ScheduleStepKind.active) : .active
        let step = TitrationStep(stepIndex: try o.getInt("stepIndex"),
                                 doseQuantity: DoseQuantity(try o.getDouble("doseAmount"), try parseDoseUnitStrict(try o.getString("doseUnit"))),
                                 intervalHours: try o.getDouble("intervalHours"), durationDays: try o.getInt("durationDays"),
                                 label: o.optString("label", ""), route: route, formulation: formulation,
                                 targetLocalMin: targetLocalMin, stepKind: stepKind)
        try step.validate()
        return step
    }

    static func sortedSteps(_ steps: [TitrationStep]) -> [TitrationStep] { steps.kotlinSortedBy { $0.stepIndex < $1.stepIndex } }

    static func encodeScheduleObject(_ s: DoseSchedule) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", s.id)
        o.put("compoundId", s.compoundId)
        o.put("startEpochSec", s.startEpochSec)
        o.put("active", s.active)
        o.put("route", s.route.rawValue)
        o.put("formulation", s.formulation.rawValue)
        if !s.note.isEmpty { o.put("note", s.note) }
        if let p = s.programId { o.put("programId", p) }
        if let r = s.stackRecipeId { o.put("stackRecipeId", r) }
        if let t = s.trialId { o.put("trialId", t) }
        if let end = s.endEpochSec { o.put("endEpochSec", end) }
        if let on = s.cycleOnDays { o.put("cycleOnDays", on) }
        if let off = s.cycleOffDays { o.put("cycleOffDays", off) }
        if let anchor = s.cycleAnchorDayIso { o.put("cycleAnchorDayIso", anchor) }
        if let day = s.startDayIso { o.put("startDayIso", day) }
        if s.stepAdvanceMode != .calendar { o.put("stepAdvanceMode", s.stepAdvanceMode.rawValue) }
        if s.rotateInjectionSites { o.put("rotateInjectionSites", true) }
        if let policy = s.sitePolicy { o.put("sitePolicy", policy.rawValue) }
        if let allowed = s.allowedSites, !allowed.isEmpty {
            o.put("allowedSites", OrgJson.strings(allowed.map(\.rawValue)))
        }
        o.put("steps", try sortedSteps(s.steps).map { .object(try encodeTitrationStep($0)) })
        return o
    }

    package static func encodeSchedule(_ s: DoseSchedule) throws -> String { try encodeScheduleObject(s).toString() }

    package static func decodeSchedule(_ json: String) throws -> DoseSchedule {
        let o = try OrgJson.parseObject(json)
        let arr = o.optJSONArray("steps") ?? []
        let steps = try arr.indices.map { try decodeTitrationStep(try arr.getJSONObject($0)) }
        func optStr(_ key: String) -> String? { o.has(key) && !o.isNull(key) ? nonBlank(o.optString(key, "")) : nil }
        return try BiohackStoreValidation.validateSchedule(
            DoseSchedule(id: try o.getString("id"), compoundId: try o.getString("compoundId"), startEpochSec: try o.getLong("startEpochSec"),
                         active: o.optBoolean("active", true), steps: steps,
                         route: parseEnumOrDefault(o.optString("route", ""), Route.oral),
                         formulation: parseEnumOrDefault(o.optString("formulation", ""), Formulation.immediateRelease),
                         note: o.optString("note", ""),
                         programId: optStr("programId"),
                         stackRecipeId: optStr("stackRecipeId"),
                         trialId: optStr("trialId"),
                         endEpochSec: try o.optLongOrNull("endEpochSec"),
                         cycleOnDays: o.has("cycleOnDays") && !o.isNull("cycleOnDays") ? try o.getInt("cycleOnDays") : nil,
                         cycleOffDays: o.has("cycleOffDays") && !o.isNull("cycleOffDays") ? try o.getInt("cycleOffDays") : nil,
                         cycleAnchorDayIso: optStr("cycleAnchorDayIso"),
                         stepAdvanceMode: parseEnumOrDefault(o.optString("stepAdvanceMode", ""), StepAdvanceMode.calendar),
                         rotateInjectionSites: o.optBoolean("rotateInjectionSites", false),
                         sitePolicy: o.has("sitePolicy") && !o.isNull("sitePolicy") ? InjectionSitePolicy(rawValue: o.optString("sitePolicy", "")) : nil,
                         allowedSites: o.optJSONArray("allowedSites").map { arr in
                             arr.indices.compactMap { InjectionSite.fromCode(arr.optString($0, "")) }
                         }.flatMap { $0.isEmpty ? nil : $0 },
                         startDayIso: optStr("startDayIso")))
    }

    /// A schedule as a phone's program form writes it, and what it leaves out. The write settles that against the stored one
    /// (`BiohackStoreValidation.withUnsaid`), so nothing goes because a form has no place for it. A null is an answer: the user
    /// cleared the field.
    package static func decodeScheduleFromForm(_ json: String) throws -> (schedule: DoseSchedule, unsaid: Set<ScheduleField>) {
        let o = try OrgJson.parseObject(json)
        let steps = o.optJSONArray("steps") ?? []
        func isSaid(_ field: ScheduleField) throws -> Bool {
            let key = switch field {
            case .stepRoute: "route"
            case .stepFormulation: "formulation"
            default: field.rawValue
            }
            return switch field {
            case .targetLocalMin, .stepRoute, .stepFormulation: try steps.indices.contains { try steps.getJSONObject($0).has(key) }
            default: o.has(key)
            }
        }
        return (try decodeSchedule(json), Set(try ScheduleField.allCases.filter { try !isSaid($0) }))
    }

    // MARK: Compound overrides

    package static func encodeCompoundOverride(_ ov: PkCompoundOverride) throws -> String {
        var o = OrgJsonObject()
        o.put("compoundId", ov.compoundId.kotlinTrimmed.lowercasedUS)
        try o.put("overrideHalfLifeHours", ov.overrideHalfLifeHours)
        if !ov.note.isEmpty { o.put("note", ov.note) }
        o.put("updatedAtEpochSec", ov.updatedAtEpochSec)
        return try o.toString()
    }

    package static func decodeCompoundOverride(_ json: String) throws -> PkCompoundOverride {
        let o = try OrgJson.parseObject(json)
        return try BiohackStoreValidation.validateAndNormalizeOverride(
            PkCompoundOverride(compoundId: try o.getString("compoundId"), overrideHalfLifeHours: try o.getDouble("overrideHalfLifeHours"),
                               note: o.optString("note", ""), updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0)))
    }

    // MARK: Custom compounds

    static func encodeCustomCompound(_ spec: PkCompoundSpec) throws -> String {
        var o = OrgJsonObject()
        o.put("id", spec.id)
        o.put("name", spec.name)
        o.put("category", spec.category.rawValue)
        o.put("defaultRoute", spec.defaultRoute.rawValue)
        o.put("defaultFormulation", spec.defaultFormulation.rawValue)
        o.put("unitFamily", spec.unitFamily.rawValue)
        try o.put("defaultDoseAmount", spec.defaultDose.amount)
        o.put("defaultDoseUnit", spec.defaultDose.unit.rawValue)
        o.put("model", try encodeKineticModel(spec.model))
        var p = OrgJsonObject()
        p.put("sourceTier", spec.provenance.sourceTier.rawValue)
        p.put("citation", spec.provenance.citation)
        if let r = spec.provenance.halfLifeRangeHours {
            try p.put("halfLifeRangeStart", r.lowerBound)
            try p.put("halfLifeRangeEnd", r.upperBound)
        }
        if let r = spec.provenance.tmaxRangeHours {
            try p.put("tmaxRangeStart", r.lowerBound)
            try p.put("tmaxRangeEnd", r.upperBound)
        }
        p.put("isProxyKinetic", spec.provenance.isProxyKinetic)
        o.put("provenance", p)
        o.put("qualitativeNotes", spec.qualitativeNotes)
        o.put("aliases", OrgJson.strings(spec.aliases.sorted(by: String.kotlinLess)))
        o.put("titrationCadence", try sortedSteps(spec.titrationCadence).map { .object(try encodeTitrationStep($0)) })
        if let v = spec.bedtimeCautionCanonicalMg { try o.put("bedtimeCautionCanonicalMg", v) }
        if let v = spec.bedtimeHighRiskCanonicalMg { try o.put("bedtimeHighRiskCanonicalMg", v) }
        if let v = spec.clearanceThresholdCanonical { try o.put("clearanceThresholdCanonical", v) }
        if !spec.routeOverrides.isEmpty {
            var ro = OrgJsonObject()
            for (route, rk) in spec.routeOverrides.sorted(by: { $0.key.rawValue < $1.key.rawValue }) {
                var rko = OrgJsonObject()
                rko.put("route", rk.route.rawValue)
                try rko.put("bioavailability", rk.bioavailability)
                try rko.put("tmaxHours", rk.tmaxHours)
                try rko.put("lagHours", rk.lagHours)
                rko.put("absorptionKind", rk.absorptionKind.rawValue)
                rko.put("appliesFedEffect", rk.appliesFedEffect)
                ro.put(route.rawValue, rko)
            }
            o.put("routeOverrides", ro)
        }
        return try o.toString()
    }

    /// The same for the other phone, with `"deleted": true` for one that is there only because logged doses name it, and with what Goose
    /// worked out of it (`PkCompoundSpec.estimates`). Neither is stored.
    package static func encodeListedCompound(_ spec: PkCompoundSpec, isDeleted: Bool) throws -> String {
        let json = try encodeCustomCompound(spec), estimates = spec.estimates
        guard isDeleted || !estimates.isEmpty else { return json }
        var o = try OrgJson.parseObject(json)
        if isDeleted { o.put("deleted", true) }
        if let note = spec.estimateNote {
            o.put("estimates", OrgJson.strings(estimates.map(\.rawValue)))
            o.put("estimateNote", note)
        }
        return try o.toString()
    }

    /// A schedule for a list. `firstDayNotKnown` is `BiohackStore.firstDaysNotKnown`, for the page to say. Nothing stores it.
    package static func encodeListedSchedule(_ schedule: DoseSchedule, firstDayNotKnown: Bool) throws -> String {
        let json = try encodeSchedule(schedule)
        guard firstDayNotKnown else { return json }
        var o = try OrgJson.parseObject(json)
        o.put("firstDayNotKnown", true)
        return try o.toString()
    }

    /// A count or a vial for a list, with what a page says beside its number. Nothing stores the note.
    package static func encodeListed(_ json: String, note: SupplyNote?) throws -> String {
        guard let note else { return json }
        var o = try OrgJson.parseObject(json)
        o.put("note", note.rawValue)
        return try o.toString()
    }

    /// D33 F1: Kotlin builds an empty range from a reversed pair; a Swift `ClosedRange` would trap, so it throws.
    private static func range(_ o: OrgJsonObject, _ start: String, _ end: String) throws -> ClosedRange<Double>? {
        guard o.has(start) && o.has(end) else { return nil }
        let s = try o.getDouble(start), e = try o.getDouble(end)
        try pkRequire(s <= e, "\(start) \(s) > \(end) \(e)")
        return s...e
    }

    package static func decodeCustomCompound(_ json: String) throws -> PkCompoundSpec {
        let o = try OrgJson.parseObject(json)
        let prov = try o.getJSONObject("provenance")
        let provenance = PkProvenance(
            sourceTier: parseEnumOrDefault(prov.optString("sourceTier", ""), PkProvenanceTier.userCustom),
            citation: try prov.getString("citation"),
            halfLifeRangeHours: try range(prov, "halfLifeRangeStart", "halfLifeRangeEnd"),
            tmaxRangeHours: try range(prov, "tmaxRangeStart", "tmaxRangeEnd"),
            isProxyKinetic: prov.optBoolean("isProxyKinetic", false))
        let aliasArr = o.optJSONArray("aliases") ?? []
        let aliases = Set(aliasArr.indices.map { aliasArr.optString($0, "").kotlinTrimmed }.filter { !$0.isEmpty })
        let cadenceArr = o.optJSONArray("titrationCadence") ?? []
        let cadence = try cadenceArr.indices.map { try decodeTitrationStep(try cadenceArr.getJSONObject($0)) }
        let unit = try parseDoseUnitStrict(try o.getString("defaultDoseUnit"))
        let unitFamily: UnitFamily = o.has("unitFamily") && !o.isNull("unitFamily")
            ? try parseEnumStrict(try o.getString("unitFamily"), "unitFamily") : unit.family
        func optional(_ key: String) throws -> Double? { o.has(key) && !o.isNull(key) ? try o.getDouble(key) : nil }
        var routeOverrides: [Route: RouteKinetics] = [:]
        if let ro = o.optJSONObject("routeOverrides") {
            for key in ro.keys {
                if let rko = ro.optJSONObject(key) {
                    let route = Route.fromCodeOrDefault(rko.optString("route", key))
                    let rk = RouteKinetics(
                        route: route,
                        bioavailability: try rko.getDouble("bioavailability"),
                        tmaxHours: try rko.getDouble("tmaxHours"),
                        lagHours: rko.optDouble("lagHours", 0.0),
                        absorptionKind: parseEnumOrDefault(rko.optString("absorptionKind", ""), AbsorptionKind.firstOrder),
                        appliesFedEffect: rko.has("appliesFedEffect") ? rko.optBoolean("appliesFedEffect", false) : (route == .oral))
                    routeOverrides[route] = rk
                }
            }
        }
        let spec = PkCompoundSpec(
            id: try o.getString("id"), name: try o.getString("name"),
            category: parseEnumOrDefault(o.optString("category", ""), PkCompoundCategory.custom),
            defaultRoute: parseEnumOrDefault(o.optString("defaultRoute", ""), Route.oral),
            defaultFormulation: parseEnumOrDefault(o.optString("defaultFormulation", ""), Formulation.immediateRelease),
            unitFamily: unitFamily, defaultDose: DoseQuantity(try o.getDouble("defaultDoseAmount"), unit),
            model: try decodeKineticModel(try o.getJSONObject("model")), provenance: provenance,
            qualitativeNotes: o.optString("qualitativeNotes", ""), aliases: aliases, titrationCadence: cadence,
            bedtimeCautionCanonicalMg: try optional("bedtimeCautionCanonicalMg"),
            bedtimeHighRiskCanonicalMg: try optional("bedtimeHighRiskCanonicalMg"),
            clearanceThresholdCanonical: try optional("clearanceThresholdCanonical"),
            routeOverrides: routeOverrides)
        return try BiohackStoreValidation.validateCustomCompound(spec)
    }

    static func encodeKineticModel(_ model: KineticModel) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("type", model.type)
        switch model {
        case .bateman1Comp(let m):
            try o.put("halfLifeHours", m.halfLifeHours)
            try o.put("timeToPeakHours", m.timeToPeakHours)
            try o.put("bioavailability", m.bioavailability)
            if let fe = m.fedEffect {
                var f = OrgJsonObject()
                try f.put("tmaxMultiplier", fe.tmaxMultiplier)
                try f.put("lagHours", fe.lagHours)
                if !fe.note.isEmpty { f.put("note", fe.note) }
                o.put("fedEffect", f)
            }
            if let t = m.typicalIntervalHours { try o.put("typicalIntervalHours", t) }
        case .bimodalRelease(let m):
            try o.put("halfLifeHours", m.halfLifeHours)
            try o.put("irTimeToPeakHours", m.irTimeToPeakHours)
            try o.put("bioavailability", m.bioavailability)
            try o.put("immediateFraction", m.immediateFraction)
            try o.put("erLagHours", m.erLagHours)
            try o.put("erDurationHours", m.erDurationHours)
        case .saturableEthanol(let m):
            try o.put("zeroOrderBetaGdLPerHour", m.zeroOrderBetaGdLPerHour)
            try o.put("holfordVmaxGramsPerHourAt70Kg", m.holfordVmaxGramsPerHourAt70Kg)
            try o.put("michaelisKmGdL", m.michaelisKmGdL)
            try o.put("clearThresholdGdL", m.clearThresholdGdL)
        case .tissueSaturation(let m):
            o.put("maintenanceDaysToSaturation", m.maintenanceDaysToSaturation)
            try o.put("loadingDoseGramsPerDay", m.loadingDoseGramsPerDay)
            o.put("loadingDaysToSaturation", m.loadingDaysToSaturation)
            o.put("washoutDays", m.washoutDays)
        case .homeostaticIntake(let m):
            if let w = m.absorptionWindowHours {
                try o.put("absorptionWindowStart", w.lowerBound)
                try o.put("absorptionWindowEnd", w.upperBound)
            }
            if let l = m.linkedTelemetry { o.put("linkedTelemetry", l) }
            o.put("refusalReason", m.refusalReason)
        case .tissueStore(let m):
            o.put("linkedBiomarkerKey", m.linkedBiomarkerKey)
            o.put("steadyStateWeeksStart", m.steadyStateWeeks.lowerBound)
            o.put("steadyStateWeeksEnd", m.steadyStateWeeks.upperBound)
            o.put("washoutDays", m.washoutDays)
            o.put("refusalReason", m.refusalReason)
        case .phaseEnvelope(let m):
            try o.put("onsetMinMin", m.onsetMinMin)
            try o.put("onsetMaxMin", m.onsetMaxMin)
            try o.put("comeupMinMin", m.comeupMinMin)
            try o.put("comeupMaxMin", m.comeupMaxMin)
            try o.put("peakMinMin", m.peakMinMin)
            try o.put("peakMaxMin", m.peakMaxMin)
            try o.put("offsetMinMin", m.offsetMinMin)
            try o.put("offsetMaxMin", m.offsetMaxMin)
            try o.put("totalMinMin", m.totalMinMin)
            try o.put("totalMaxMin", m.totalMaxMin)
            try o.put("afterEffectsMinMin", m.afterEffectsMinMin)
            try o.put("afterEffectsMaxMin", m.afterEffectsMaxMin)
        }
        return o
    }

    static func decodeKineticModel(_ o: OrgJsonObject) throws -> KineticModel {
        let model: KineticModel
        switch try o.getString("type") {
        case "BATEMAN_1COMP":
            let fed = try o.optJSONObject("fedEffect").map {
                FedEffectSpec(tmaxMultiplier: try $0.getDouble("tmaxMultiplier"), lagHours: $0.optDouble("lagHours", 0.0), note: $0.optString("note", ""))
            }
            let interval = o.has("typicalIntervalHours") && !o.isNull("typicalIntervalHours") ? try o.getDouble("typicalIntervalHours") : nil
            model = .bateman1Comp(.init(halfLifeHours: try o.getDouble("halfLifeHours"), timeToPeakHours: try o.getDouble("timeToPeakHours"),
                                        bioavailability: o.optDouble("bioavailability", 1.0), fedEffect: fed, typicalIntervalHours: interval))
        case "BIMODAL_RELEASE":
            model = .bimodalRelease(.init(halfLifeHours: try o.getDouble("halfLifeHours"), irTimeToPeakHours: try o.getDouble("irTimeToPeakHours"),
                                          bioavailability: try o.getDouble("bioavailability"), immediateFraction: try o.getDouble("immediateFraction"),
                                          erLagHours: try o.getDouble("erLagHours"), erDurationHours: try o.getDouble("erDurationHours")))
        case "SATURABLE_ETHANOL":
            model = .saturableEthanol(.init(zeroOrderBetaGdLPerHour: o.optDouble("zeroOrderBetaGdLPerHour", 0.015),
                                            holfordVmaxGramsPerHourAt70Kg: o.optDouble("holfordVmaxGramsPerHourAt70Kg", 8.5),
                                            michaelisKmGdL: o.optDouble("michaelisKmGdL", 0.009),
                                            clearThresholdGdL: o.optDouble("clearThresholdGdL", 0.005)))
        case "TISSUE_SATURATION":
            model = .tissueSaturation(.init(maintenanceDaysToSaturation: try o.getInt("maintenanceDaysToSaturation"),
                                            loadingDoseGramsPerDay: try o.getDouble("loadingDoseGramsPerDay"),
                                            loadingDaysToSaturation: try o.getInt("loadingDaysToSaturation"), washoutDays: try o.getInt("washoutDays")))
        case "HOMEOSTATIC_INTAKE":
            let linked = o.has("linkedTelemetry") && !o.isNull("linkedTelemetry") ? nonBlank(o.optString("linkedTelemetry", "")) : nil
            model = .homeostaticIntake(.init(absorptionWindowHours: try range(o, "absorptionWindowStart", "absorptionWindowEnd"),
                                             linkedTelemetry: linked,
                                             refusalReason: o.optString("refusalReason", KineticModel.HomeostaticIntake.defaultRefusalReason)))
        case "TISSUE_STORE":
            let start = try o.getInt("steadyStateWeeksStart"), end = try o.getInt("steadyStateWeeksEnd")
            try pkRequire(start <= end, "steadyStateWeeksStart \(start) > steadyStateWeeksEnd \(end)")  // D33 F1
            model = .tissueStore(.init(linkedBiomarkerKey: try o.getString("linkedBiomarkerKey"), steadyStateWeeks: start...end,
                                       washoutDays: try o.getInt("washoutDays"),
                                       refusalReason: o.optString("refusalReason", KineticModel.TissueStore.defaultRefusalReason)))
        case "PHASE_ENVELOPE":
            model = .phaseEnvelope(.init(onsetMinMin: try o.getDouble("onsetMinMin"), onsetMaxMin: try o.getDouble("onsetMaxMin"),
                                         comeupMinMin: try o.getDouble("comeupMinMin"), comeupMaxMin: try o.getDouble("comeupMaxMin"),
                                         peakMinMin: try o.getDouble("peakMinMin"), peakMaxMin: try o.getDouble("peakMaxMin"),
                                         offsetMinMin: try o.getDouble("offsetMinMin"), offsetMaxMin: try o.getDouble("offsetMaxMin"),
                                         totalMinMin: try o.getDouble("totalMinMin"), totalMaxMin: try o.getDouble("totalMaxMin"),
                                         afterEffectsMinMin: o.optDouble("afterEffectsMinMin", 0.0),
                                         afterEffectsMaxMin: o.optDouble("afterEffectsMaxMin", 0.0)))
        case let type:
            throw PkInvalidArgument("Unsupported KineticModel type: \(type)")
        }
        try model.validate()
        return model
    }

    // MARK: Metabolic

    package static func encodeMetabolic(_ log: MetabolicDayLog) throws -> String {
        var o = OrgJsonObject()
        o.put("date", log.date)
        if let v = log.lastMealEpochSec { o.put("lastMealEpochSec", v) }
        if let v = log.bedtimeEpochSec { o.put("bedtimeEpochSec", v) }
        try o.put("alcoholUnits", log.alcoholUnits)
        try o.put("electrolytesMg", log.electrolytesMg)
        if let v = log.rhrNadirOffsetHours { try o.put("rhrNadirOffsetHours", v) }
        o.put("confounders", OrgJson.strings(log.confounders.map(\.rawValue)))
        if !log.notes.isKotlinBlank { o.put("notes", log.notes) }
        return try o.toString()
    }

    package static func decodeMetabolic(_ json: String) throws -> MetabolicDayLog {
        let o = try OrgJson.parseObject(json)
        return MetabolicDayLog(date: try o.getString("date"),
                               lastMealEpochSec: o.has("lastMealEpochSec") ? try o.getLong("lastMealEpochSec") : nil,
                               bedtimeEpochSec: o.has("bedtimeEpochSec") ? try o.getLong("bedtimeEpochSec") : nil,
                               alcoholUnits: o.optDouble("alcoholUnits", 0.0), electrolytesMg: o.optDouble("electrolytesMg", 0.0),
                               rhrNadirOffsetHours: o.has("rhrNadirOffsetHours") ? try o.getDouble("rhrNadirOffsetHours") : nil,
                               confounders: orderedConfounders(o.optJSONArray("confounders")), notes: o.optString("notes", ""))
    }

    // MARK: Evidence and trials

    static func encodeBootstrap(_ r: BlockBootstrapResult) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("metric", r.metric.rawValue)
        try o.put("pointEstimate", r.pointEstimate)
        try o.put("ciLower95", r.ciLower95)
        try o.put("ciUpper95", r.ciUpper95)
        try o.put("baselineMeanResidual", r.baselineMeanResidual)
        try o.put("activeMeanResidual", r.activeMeanResidual)
        o.put("baselineCount", r.baselineCount)
        o.put("activeCount", r.activeCount)
        o.put("blockLengthDays", r.blockLengthDays)
        o.put("bootstrapIterations", r.bootstrapIterations)
        try o.put("practicalThreshold", r.practicalThreshold)
        return o
    }

    static func decodeBootstrap(_ o: OrgJsonObject) throws -> BlockBootstrapResult {
        BlockBootstrapResult(metric: try valueOf(try o.getString("metric")), pointEstimate: try o.getDouble("pointEstimate"),
                             ciLower95: try o.getDouble("ciLower95"), ciUpper95: try o.getDouble("ciUpper95"),
                             baselineMeanResidual: try o.getDouble("baselineMeanResidual"), activeMeanResidual: try o.getDouble("activeMeanResidual"),
                             baselineCount: try o.getInt("baselineCount"), activeCount: try o.getInt("activeCount"),
                             blockLengthDays: try o.getInt("blockLengthDays"), bootstrapIterations: try o.getInt("bootstrapIterations"),
                             practicalThreshold: try o.getDouble("practicalThreshold"))
    }

    /// The unit of a trial's dose. It is only written when it is not mg, which every trial had before.
    private static func trialUnit(_ o: OrgJsonObject) throws -> DoseUnit { o.has("doseUnit") ? try parseStoredDoseUnit(o.optString("doseUnit", "")) : .mg }

    static func encodeEvidenceObject(_ e: EvidenceEntry) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("evidenceId", e.evidenceId)
        o.put("trialId", e.trialId)
        o.put("hypothesisId", e.hypothesisId)
        o.put("compound", e.compound)
        try o.put("doseMg", e.doseMg)
        if e.doseUnit != .mg { o.put("doseUnit", e.doseUnit.rawValue) }
        o.put("primaryMetric", e.primaryMetric.rawValue)
        o.put("expectedDirection", e.expectedDirection.rawValue)
        o.put("verdict", e.verdict.rawValue)
        o.put("effect", try encodeBootstrap(e.effect))
        try o.put("adherencePct", e.adherencePct)
        try o.put("confounderOverlapPct", e.confounderOverlapPct)
        o.put("observedConfounders", OrgJson.strings(ConfounderType.allCases.filter(e.observedConfounders.contains).map(\.rawValue)))
        o.put("washoutCleanDays", e.washoutCleanDays)
        o.put("auditedAtEpochSec", e.auditedAtEpochSec)
        o.put("rationale", e.rationale)
        o.put("singleBlockWarning", e.singleBlockWarning)
        o.put("requiresCrossover", e.requiresCrossover)
        // Written only when there are any, so that an entry from before is the same text again.
        if e.leftOut > 0 { o.put("leftOut", e.leftOut) }
        return o
    }

    package static func encodeEvidence(_ e: EvidenceEntry) throws -> String { try encodeEvidenceObject(e).toString() }

    package static func decodeEvidence(_ json: String) throws -> EvidenceEntry { try decodeEvidence(try OrgJson.parseObject(json)) }

    static func decodeEvidence(_ o: OrgJsonObject) throws -> EvidenceEntry {
        let singleBlock = o.optBoolean("singleBlockWarning", false)
        return EvidenceEntry(
            evidenceId: try o.getString("evidenceId"), trialId: try o.getString("trialId"), hypothesisId: try o.getString("hypothesisId"),
            compound: try o.getString("compound"), doseMg: try o.getDouble("doseMg"), doseUnit: try trialUnit(o),
            primaryMetric: try valueOf(try o.getString("primaryMetric")),
            expectedDirection: try valueOf(try o.getString("expectedDirection")), verdict: try valueOf(try o.getString("verdict")),
            effect: try decodeBootstrap(try o.getJSONObject("effect")), adherencePct: try o.getDouble("adherencePct"),
            confounderOverlapPct: try o.getDouble("confounderOverlapPct"), observedConfounders: confounders(o.optJSONArray("observedConfounders")),
            washoutCleanDays: try o.getInt("washoutCleanDays"), auditedAtEpochSec: try o.getLong("auditedAtEpochSec"),
            rationale: o.optString("rationale", ""), singleBlockWarning: singleBlock,
            requiresCrossover: o.optBoolean("requiresCrossover", singleBlock), leftOut: o.optInt("leftOut", 0))
    }

    static func encodeObservations(_ list: [DailyTrialObservation]) throws -> [OrgJson] {
        try list.map { obs in
            var o = OrgJsonObject()
            o.put("date", obs.date)
            try o.put("metricValue", obs.metricValue)
            if let t = obs.doseTaken { o.put("doseTaken", t) }
            o.put("confounders", OrgJson.strings(obs.confounders.map(\.rawValue)))
            return .object(o)
        }
    }

    static func decodeObservations(_ arr: [OrgJson]?) throws -> [DailyTrialObservation] {
        guard let arr else { return [] }
        return try arr.indices.map { i in
            let o = try arr.getJSONObject(i)
            return DailyTrialObservation(date: try o.getString("date"), metricValue: try o.getDouble("metricValue"),
                                         doseTaken: o.has("doseTaken") ? try o.getBoolean("doseTaken") : nil,
                                         confounders: orderedConfounders(o.optJSONArray("confounders")))
        }
    }

    package static func encodeTrial(_ t: TrialRecord) throws -> String {
        let p = t.protocolSpec
        var po = OrgJsonObject()
        po.put("trialId", p.trialId)
        po.put("hypothesisId", p.hypothesisId)
        po.put("hypothesisStatement", p.hypothesisStatement)
        po.put("competingHypothesis", p.competingHypothesis)
        po.put("compound", p.compound)
        try po.put("doseMg", p.doseMg)
        if p.doseUnit != .mg { po.put("doseUnit", p.doseUnit.rawValue) }
        po.put("timingRule", p.timingRule)
        po.put("primaryMetric", p.primaryMetric.rawValue)
        po.put("expectedDirection", p.expectedDirection.rawValue)
        po.put("baselineDaysRequired", p.baselineDaysRequired)
        po.put("activeDaysRequired", p.activeDaysRequired)
        po.put("washoutDays", p.washoutDays)
        try po.put("minAdherencePct", p.minAdherencePct)
        try po.put("maxConfounderOverlapPct", p.maxConfounderOverlapPct)
        po.put("frozenAtEpochSec", p.frozenAtEpochSec)
        po.put("notes", p.notes)
        po.put("crossoverBlocks", p.crossoverBlocks)
        if let pid = p.programId { po.put("programId", pid) }
        if !p.scheduleIds.isEmpty { po.put("scheduleIds", OrgJson.strings(p.scheduleIds)) }
        if !p.compoundIds.isEmpty { po.put("compoundIds", OrgJson.strings(p.compoundIds)) }
        if !p.protocolPhases.isEmpty { po.put("protocolPhases", OrgJson.strings(p.protocolPhases)) }
        if p.titrationAware { po.put("titrationAware", true) }
        var o = OrgJsonObject()
        o.put("protocol", po)
        o.put("state", t.state.rawValue)
        o.put("baselineObservations", try encodeObservations(t.baselineObservations))
        o.put("activeObservations", try encodeObservations(t.activeObservations))
        o.put("washoutObservations", try encodeObservations(t.washoutObservations))
        o.put("washoutBreachCount", t.washoutBreachCount)
        if let e = t.evidence { o.put("evidence", try encodeEvidenceObject(e)) }
        o.put("transitions", t.transitions.map { tr in
            var x = OrgJsonObject()
            x.put("from", tr.from.rawValue)
            x.put("to", tr.to.rawValue)
            x.put("timestampSec", tr.timestampSec)
            x.put("note", tr.note)
            return .object(x)
        })
        return try o.toString()
    }

    package static func decodeTrial(_ json: String) throws -> TrialRecord {
        let o = try OrgJson.parseObject(json)
        let po = try o.getJSONObject("protocol")
        let spec = try FrozenTrialProtocol(
            trialId: try po.getString("trialId"), hypothesisId: try po.getString("hypothesisId"),
            hypothesisStatement: po.optString("hypothesisStatement", ""), competingHypothesis: po.optString("competingHypothesis", ""),
            compound: try po.getString("compound"), doseMg: try po.getDouble("doseMg"), timingRule: po.optString("timingRule", ""),
            primaryMetric: try valueOf(try po.getString("primaryMetric")), expectedDirection: try valueOf(try po.getString("expectedDirection")),
            baselineDaysRequired: try po.getInt("baselineDaysRequired"), activeDaysRequired: try po.getInt("activeDaysRequired"),
            washoutDays: try po.getInt("washoutDays"), minAdherencePct: try po.getDouble("minAdherencePct"),
            maxConfounderOverlapPct: try po.getDouble("maxConfounderOverlapPct"), frozenAtEpochSec: try po.getLong("frozenAtEpochSec"),
            notes: po.optString("notes", ""), crossoverBlocks: po.optInt("crossoverBlocks", 1),
            programId: po.has("programId") && !po.isNull("programId") ? nonBlank(po.optString("programId", "")) : nil,
            scheduleIds: (po.optJSONArray("scheduleIds") ?? []).compactMap { nonBlank($0.asString) },
            compoundIds: (po.optJSONArray("compoundIds") ?? []).compactMap { nonBlank($0.asString) },
            protocolPhases: (po.optJSONArray("protocolPhases") ?? []).compactMap { nonBlank($0.asString) },
            titrationAware: po.optBoolean("titrationAware", false), doseUnit: try trialUnit(po))
        let trArr = o.optJSONArray("transitions") ?? []
        let transitions = try trArr.indices.map { i -> ProtocolTransition in
            let tr = try trArr.getJSONObject(i)
            return ProtocolTransition(from: try valueOf(try tr.getString("from")), to: try valueOf(try tr.getString("to")),
                                      timestampSec: try tr.getLong("timestampSec"), note: tr.optString("note", ""))
        }
        return TrialRecord(protocolSpec: spec, state: try valueOf(try o.getString("state")),
                           baselineObservations: try decodeObservations(o.optJSONArray("baselineObservations")),
                           activeObservations: try decodeObservations(o.optJSONArray("activeObservations")),
                           washoutObservations: try decodeObservations(o.optJSONArray("washoutObservations")),
                           washoutBreachCount: o.optInt("washoutBreachCount", 0),
                           evidence: o.has("evidence") ? try decodeEvidence(try o.getJSONObject("evidence")) : nil,
                           transitions: transitions)
    }

    // MARK: Sailing

    package static func encodeSailing(_ s: StoredSailingSession) throws -> String {
        let r = s.report
        var o = OrgJsonObject()
        o.put("sessionId", r.sessionId)
        o.put("title", r.title)
        o.put("startedAtSec", r.startedAtSec)
        o.put("durationSec", r.durationSec)
        try o.put("avgHr", r.avgHr)
        try o.put("peakHr", r.peakHr)
        var zm = OrgJsonObject()
        for (k, v) in r.zoneMinutes.sorted(by: { $0.key < $1.key }) { try zm.put(String(k), v) }
        o.put("zoneMinutes", zm)
        try o.put("isometricZ1Z2BasePct", r.isometricZ1Z2BasePct)
        try o.put("anaerobicZ4Z5Pct", r.anaerobicZ4Z5Pct)
        o.put("tackBursts", try r.tackBursts.map { b in
            var x = OrgJsonObject()
            x.put("startSec", b.startSec)
            x.put("endSec", b.endSec)
            x.put("durationSec", b.durationSec)
            try x.put("peakHr", b.peakHr)
            try x.put("avgHr", b.avgHr)
            return .object(x)
        })
        if let v = r.peakBurstHr { try o.put("peakBurstHr", v) }
        try o.put("firstWindowBaselineHr", r.firstWindowBaselineHr)
        try o.put("finalWindowBaselineHr", r.finalWindowBaselineHr)
        try o.put("cardiacDriftPct", r.cardiacDriftPct)
        o.put("driftSeverity", r.driftSeverity.rawValue)
        try o.put("estimatedFluidLossLiters", r.estimatedFluidLossLiters)
        try o.put("estimatedSodiumLossMg", r.estimatedSodiumLossMg)
        try o.put("sessionLoadScore", r.sessionLoadScore)
        if let v = r.acuteLoad7d { try o.put("acuteLoad7d", v) }
        if let v = r.chronicLoad28d { try o.put("chronicLoad28d", v) }
        if let v = r.acwr { try o.put("acwr", v) }
        o.put("acwrBand", r.acwrBand.rawValue)
        if let v = r.distanceNm { try o.put("distanceNm", v) }
        if let v = r.avgSpeedKnots { try o.put("avgSpeedKnots", v) }
        if let v = r.maxSpeedKnots { try o.put("maxSpeedKnots", v) }
        o.put("hrProfilePreviewBpm", try OrgJson.doubles(s.hrProfilePreviewBpm))
        return try o.toString()
    }

    package static func decodeSailing(_ json: String) throws -> StoredSailingSession {
        let o = try OrgJson.parseObject(json)
        let zm = try o.getJSONObject("zoneMinutes")
        var zones: [Int: Double] = [:]
        for z in 1...5 { zones[z] = zm.optDouble(String(z), 0.0) }
        let bArr = o.optJSONArray("tackBursts") ?? []
        let bursts = try bArr.indices.map { i -> TackBurstEvent in
            let b = try bArr.getJSONObject(i)
            return TackBurstEvent(startSec: try b.getLong("startSec"), endSec: try b.getLong("endSec"), durationSec: try b.getLong("durationSec"),
                                  peakHr: try b.getDouble("peakHr"), avgHr: try b.getDouble("avgHr"))
        }
        let pArr = o.optJSONArray("hrProfilePreviewBpm") ?? []
        let preview = try pArr.indices.map { try pArr.getDouble($0) }
        func optional(_ key: String) throws -> Double? { o.has(key) ? try o.getDouble(key) : nil }
        let report = SailingSessionReport(
            sessionId: try o.getString("sessionId"), title: try o.getString("title"), startedAtSec: try o.getLong("startedAtSec"),
            durationSec: try o.getLong("durationSec"), avgHr: try o.getDouble("avgHr"), peakHr: try o.getDouble("peakHr"), zoneMinutes: zones,
            isometricZ1Z2BasePct: try o.getDouble("isometricZ1Z2BasePct"), anaerobicZ4Z5Pct: try o.getDouble("anaerobicZ4Z5Pct"),
            tackBursts: bursts, peakBurstHr: try optional("peakBurstHr"), firstWindowBaselineHr: try o.getDouble("firstWindowBaselineHr"),
            finalWindowBaselineHr: try o.getDouble("finalWindowBaselineHr"), cardiacDriftPct: try o.getDouble("cardiacDriftPct"),
            driftSeverity: try valueOf(try o.getString("driftSeverity")), estimatedFluidLossLiters: try o.getDouble("estimatedFluidLossLiters"),
            estimatedSodiumLossMg: try o.getDouble("estimatedSodiumLossMg"), sessionLoadScore: try o.getDouble("sessionLoadScore"),
            acuteLoad7d: try optional("acuteLoad7d"), chronicLoad28d: try optional("chronicLoad28d"), acwr: try optional("acwr"),
            acwrBand: try valueOf(try o.getString("acwrBand")), distanceNm: try optional("distanceNm"),
            avgSpeedKnots: try optional("avgSpeedKnots"), maxSpeedKnots: try optional("maxSpeedKnots"))
        return StoredSailingSession(report: report, hrProfilePreviewBpm: preview)
    }

    // MARK: Biomarkers

    public static func encodePanel(_ p: BiomarkerPanel) throws -> String {
        var o = OrgJsonObject()
        o.put("panelId", p.panelId)
        o.put("date", p.date)
        o.put("labName", p.labName)
        o.put("readings", try p.readings.map { r in
            var x = OrgJsonObject()
            x.put("markerKey", r.markerKey)
            x.put("displayName", r.displayName)
            if r.value.isFinite {
                try x.put("value", r.value)
            } else if r.valueText != nil {
                x.putRaw("value", .null)
            } else {
                throw OrgJsonError("Forbidden numeric value: \(r.value)")
            }
            x.put("unit", r.unit)
            x.put("date", r.date)
            x.put("labName", r.labName)
            x.put("qualifier", r.qualifier)
            if let vt = r.valueText { x.put("valueText", vt) }
            if let rt = r.referenceText { x.put("referenceText", rt) }
            return .object(x)
        })
        return try o.toString()
    }

    public static func decodePanel(_ json: String) throws -> BiomarkerPanel {
        let o = try OrgJson.parseObject(json)
        let arr = o.optJSONArray("readings") ?? []
        let readings = try arr.indices.map { i -> BiomarkerReading in
            let r = try arr.getJSONObject(i)
            let valueText = r.has("valueText") && !r.isNull("valueText") ? nonBlank(r.optString("valueText", "")) : nil
            let value: Double
            if r.isNull("value"), valueText != nil {
                value = .nan
            } else {
                value = try r.getDouble("value")
            }
            return BiomarkerReading(markerKey: try r.getString("markerKey"), displayName: try r.getString("displayName"),
                                    value: value, unit: r.optString("unit", ""), date: try r.getString("date"),
                                    labName: r.optString("labName", ""), qualifier: r.optString("qualifier", ""),
                                    valueText: valueText,
                                    referenceText: r.has("referenceText") && !r.isNull("referenceText") ? nonBlank(r.optString("referenceText", "")) : nil)
        }
        return BiomarkerPanel(panelId: try o.getString("panelId"), date: try o.getString("date"),
                              labName: o.optString("labName", "Local Lab Panel"), readings: readings)
    }

    // MARK: Presets and inventory

    package static func encodePreset(_ p: PkPreset) throws -> String {
        var o = OrgJsonObject()
        o.put("id", p.id)
        o.put("compoundId", p.compoundId)
        o.put("label", p.label)
        o.put("mode", p.mode.rawValue)
        if let v = p.unitStrengthMg { try o.put("unitStrengthMg", v) }
        if let v = p.vialMg { try o.put("vialMg", v) }
        if let v = p.diluentMl { try o.put("diluentMl", v) }
        try o.put("defaultCountOrDose", p.defaultCountOrDose)
        o.put("unit", p.unit.rawValue)
        o.put("createdAtEpochSec", p.createdAtEpochSec)
        if let r = p.route { o.put("route", r.rawValue) }
        if let f = p.formulation { o.put("formulation", f.rawValue) }
        if let rec = p.reconstitutedAtEpochSec { o.put("reconstitutedAtEpochSec", rec) }
        if let exp = p.expiresAtEpochSec { o.put("expiresAtEpochSec", exp) }
        if let conc = p.concentrationMgPerMl, p.vialMg == nil || p.diluentMl == nil { try o.put("concentrationMgPerMl", conc) }
        if let vid = p.activeVialId { o.put("activeVialId", vid) }
        return try o.toString()
    }

    /// Whether a preset says what its amount is measured in. One that does not is no preset, because `decodePreset` reads it as
    /// mg: 250 µg would be 250 mg. Whoever stores a preset asks this first.
    static func presetHasUnit(_ o: OrgJsonObject) -> Bool { o.has("unit") && !o.isNull("unit") && !o.optString("unit", "").isKotlinBlank }
    package static func presetHasUnit(_ json: String) throws -> Bool { presetHasUnit(try OrgJson.parseObject(json)) }

    package static func decodePreset(_ json: String) throws -> PkPreset {
        let o = try OrgJson.parseObject(json)
        func optional(_ key: String) throws -> Double? { o.has(key) && !o.isNull(key) ? try o.getDouble(key) : nil }
        func optStr(_ key: String) -> String? { o.has(key) && !o.isNull(key) ? nonBlank(o.optString(key, "")) : nil }
        // Kotlin `optString("mode", null)`: a missing key gives null, so the default mode.
        return try PkPreset(id: try o.getString("id"), compoundId: try o.getString("compoundId"), label: try o.getString("label"),
                            mode: PkPresetMode.fromCodeOrDefault(o.opt("mode")?.asString), unitStrengthMg: try optional("unitStrengthMg"),
                            vialMg: try optional("vialMg"), diluentMl: try optional("diluentMl"),
                            defaultCountOrDose: try o.getDouble("defaultCountOrDose"), unit: try parseStoredDoseUnit(optStr("unit")),
                            createdAtEpochSec: o.optLong("createdAtEpochSec", 0),
                            route: optStr("route").map { Route.fromCodeOrDefault($0) },
                            formulation: optStr("formulation").map { parseEnumOrDefault($0, Formulation.immediateRelease) },
                            reconstitutedAtEpochSec: try o.optLongOrNull("reconstitutedAtEpochSec"),
                            expiresAtEpochSec: try o.optLongOrNull("expiresAtEpochSec"),
                            concentrationMgPerMl: try optional("concentrationMgPerMl"),
                            activeVialId: optStr("activeVialId"))
    }

    static func encodeInventoryObject(_ item: PkInventoryItem) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("compoundId", item.compoundId)
        o.put("unitLabel", item.unitLabel)
        try o.put("remainingAmount", item.remainingAmount)
        try o.put("lowThreshold", item.lowThreshold)
        o.put("updatedAtEpochSec", item.updatedAtEpochSec)
        return o
    }

    package static func encodeInventory(_ item: PkInventoryItem) throws -> String { try encodeInventoryObject(item).toString() }

    package static func decodeInventory(_ json: String) throws -> PkInventoryItem { try decodeInventory(try OrgJson.parseObject(json)) }

    static func decodeInventory(_ o: OrgJsonObject) throws -> PkInventoryItem {
        try PkInventoryItem(compoundId: try o.getString("compoundId"), unitLabel: try o.getString("unitLabel"),
                            remainingAmount: try o.getDouble("remainingAmount"), lowThreshold: o.optDouble("lowThreshold", 0.0),
                            updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0))
    }

    // MARK: Schema v6 — Stack Recipes, Programs, Inventory Lots, Custom Behaviours

    static func encodeStackRecipeItems(_ items: [StackRecipeItem]) throws -> [OrgJson] {
        try items.map { item in
            var o = OrgJsonObject()
            o.put("compoundId", item.compoundId)
            try o.put("doseAmount", item.doseAmount)
            o.put("doseUnit", item.doseUnit.rawValue)
            o.put("route", item.route.rawValue)
            o.put("formulation", item.formulation.rawValue)
            if let p = item.presetId { o.put("presetId", p) }
            if let sp = item.sitePolicy { o.put("sitePolicy", sp.rawValue) }
            if item.timingOffsetMinutes != 0 { o.put("timingOffsetMinutes", item.timingOffsetMinutes) }
            return .object(o)
        }
    }

    static func decodeStackRecipeItems(_ arr: [OrgJson]) throws -> [StackRecipeItem] {
        try arr.indices.map { idx in
            let o = try arr.getJSONObject(idx)
            let presetId = o.has("presetId") && !o.isNull("presetId") ? nonBlank(o.optString("presetId", "")) : nil
            let sitePolicy: InjectionSitePolicy? = o.has("sitePolicy") && !o.isNull("sitePolicy")
                ? parseEnumOrDefault(o.optString("sitePolicy", ""), InjectionSitePolicy.abdomen4Quad) : nil
            return try StackRecipeItem(
                compoundId: try o.getString("compoundId"),
                doseAmount: try o.getDouble("doseAmount"),
                doseUnit: try parseDoseUnitStrict(try o.getString("doseUnit")),
                // Strict, as the unit is. An injection that is read as swallowed takes from no vial and asks for no site.
                route: try parseEnumStrict(o.optString("route", ""), "the route of \(try o.getString("compoundId")) in a recipe"),
                formulation: parseEnumOrDefault(o.optString("formulation", ""), Formulation.immediateRelease),
                presetId: presetId,
                sitePolicy: sitePolicy,
                timingOffsetMinutes: o.optInt("timingOffsetMinutes", 0))
        }
    }

    static func encodeStackRecipeObject(_ r: StackRecipeRecord) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", r.id)
        o.put("name", r.name)
        o.put("signature", r.signature)
        if !r.timingLabel.isEmpty { o.put("timingLabel", r.timingLabel) }
        if let m = r.defaultHourMin { o.put("defaultHourMin", m) }
        if !r.routeDefaults.isEmpty {
            var rd = OrgJsonObject()
            for (k, v) in r.routeDefaults.sorted(by: { $0.key < $1.key }) { rd.put(k, v) }
            o.put("routeDefaults", rd)
        }
        o.put("items", try encodeStackRecipeItems(r.items))
        o.put("active", r.active)
        o.put("pinned", r.pinned)
        o.put("createdAtEpochSec", r.createdAtEpochSec)
        o.put("updatedAtEpochSec", r.updatedAtEpochSec)
        return o
    }

    package static func encodeStackRecipe(_ r: StackRecipeRecord) throws -> String { try encodeStackRecipeObject(r).toString() }
    package static func decodeStackRecipe(_ json: String) throws -> StackRecipeRecord { try decodeStackRecipe(try OrgJson.parseObject(json)) }

    static func decodeStackRecipe(_ o: OrgJsonObject) throws -> StackRecipeRecord {
        let itemsArr = o.optJSONArray("items") ?? []
        var routeDefaults: [String: String] = [:]
        if let rd = o.optJSONObject("routeDefaults") {
            for k in rd.keys { routeDefaults[k] = rd.optString(k, "") }
        }
        let hourMin: Int? = o.has("defaultHourMin") && !o.isNull("defaultHourMin") ? try o.getInt("defaultHourMin") : nil
        return try StackRecipeRecord(
            id: try o.getString("id"),
            name: try o.getString("name"),
            signature: nonBlank(o.optString("signature", "")),
            timingLabel: o.optString("timingLabel", ""),
            defaultHourMin: hourMin,
            routeDefaults: routeDefaults,
            items: try decodeStackRecipeItems(itemsArr),
            active: o.optBoolean("active", true),
            pinned: o.optBoolean("pinned", false),
            createdAtEpochSec: o.optLong("createdAtEpochSec", 0),
            updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0))
    }

    static func encodeProgramObject(_ p: ProgramRecord) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", p.id)
        o.put("title", p.title)
        o.put("kind", p.kind.rawValue)
        if let s = p.stackRecipeId { o.put("stackRecipeId", s) }
        if let t = p.trialId { o.put("trialId", t) }
        o.put("startDayIso", p.startDayIso)
        if let e = p.endDayIso { o.put("endDayIso", e) }
        if let on = p.cycleOnDays { o.put("cycleOnDays", on) }
        if let off = p.cycleOffDays { o.put("cycleOffDays", off) }
        if p.cyclesDiffer { o.put("cyclesDiffer", true) }
        if !p.timezoneId.isKotlinBlank { o.put("timezoneId", p.timezoneId) }
        o.put("active", p.active)
        if !p.notes.isEmpty { o.put("notes", p.notes) }
        if p.stepAdvanceMode != .calendar { o.put("stepAdvanceMode", p.stepAdvanceMode.rawValue) }
        if p.rotateInjectionSites { o.put("rotateInjectionSites", true) }
        o.put("createdAtEpochSec", p.createdAtEpochSec)
        o.put("updatedAtEpochSec", p.updatedAtEpochSec)
        return o
    }

    package static func encodeProgram(_ p: ProgramRecord) throws -> String { try encodeProgramObject(p).toString() }
    package static func decodeProgram(_ json: String) throws -> ProgramRecord { try decodeProgram(try OrgJson.parseObject(json)) }

    static func decodeProgram(_ o: OrgJsonObject) throws -> ProgramRecord {
        func optStr(_ key: String) -> String? { o.has(key) && !o.isNull(key) ? nonBlank(o.optString(key, "")) : nil }
        var program = try ProgramRecord(
            id: try o.getString("id"),
            title: try o.getString("title"),
            kind: try parseEnumStrict(try o.getString("kind"), "ProgramKind"),
            stackRecipeId: optStr("stackRecipeId"),
            trialId: optStr("trialId"),
            startDayIso: try o.getString("startDayIso"),
            endDayIso: optStr("endDayIso"),
            cycleOnDays: o.has("cycleOnDays") && !o.isNull("cycleOnDays") ? try o.getInt("cycleOnDays") : nil,
            cycleOffDays: o.has("cycleOffDays") && !o.isNull("cycleOffDays") ? try o.getInt("cycleOffDays") : nil,
            timezoneId: o.optString("timezoneId", ""),
            active: o.optBoolean("active", true),
            notes: o.optString("notes", ""),
            stepAdvanceMode: parseEnumOrDefault(o.optString("stepAdvanceMode", ""), StepAdvanceMode.calendar),
            rotateInjectionSites: o.optBoolean("rotateInjectionSites", false),
            createdAtEpochSec: o.optLong("createdAtEpochSec", 0),
            updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0))
        program.cyclesDiffer = o.optBoolean("cyclesDiffer", false)
        return program
    }

    static func encodeInventoryLotObject(_ lot: InventoryLot) throws -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", lot.id)
        o.put("compoundId", lot.compoundId)
        if let p = lot.presetId { o.put("presetId", p) }
        o.put("label", lot.label)
        o.put("mode", lot.mode.rawValue)
        try o.put("initialAmount", lot.initialAmount)
        try o.put("remainingAmount", lot.remainingAmount)
        try o.put("lowThreshold", lot.lowThreshold)
        o.put("unitLabel", lot.unitLabel)
        if let v = lot.vialMg { try o.put("vialMg", v) }
        if let d = lot.diluentMl { try o.put("diluentMl", d) }
        if let r = lot.reconstitutedAtEpochSec { o.put("reconstitutedAtEpochSec", r) }
        if let e = lot.expiresAtEpochSec { o.put("expiresAtEpochSec", e) }
        o.put("isActiveDraw", lot.isActiveDraw)
        o.put("updatedAtEpochSec", lot.updatedAtEpochSec)
        // Optional, so a build from before schema 7 still reads the vial.
        if let c = lot.closedAtEpochSec { o.put("closedAtEpochSec", c) }
        if let d = lot.lastDayIso { o.put("lastDayIso", d) }
        if let d = lot.deletedAtEpochSec { o.put("deletedAtEpochSec", d) }
        return o
    }

    package static func encodeInventoryLot(_ lot: InventoryLot) throws -> String { try encodeInventoryLotObject(lot).toString() }
    package static func decodeInventoryLot(_ json: String) throws -> InventoryLot { try decodeInventoryLot(try OrgJson.parseObject(json)) }

    static func decodeInventoryLot(_ o: OrgJsonObject) throws -> InventoryLot {
        func optDbl(_ key: String) throws -> Double? { o.has(key) && !o.isNull(key) ? try o.getDouble(key) : nil }
        func optStr(_ key: String) -> String? { o.has(key) && !o.isNull(key) ? nonBlank(o.optString(key, "")) : nil }
        return try InventoryLot(
            id: try o.getString("id"),
            compoundId: try o.getString("compoundId"),
            presetId: optStr("presetId"),
            label: try o.getString("label"),
            mode: PkPresetMode.fromCodeOrDefault(o.opt("mode")?.asString),
            initialAmount: try o.getDouble("initialAmount"),
            remainingAmount: try o.getDouble("remainingAmount"),
            lowThreshold: o.optDouble("lowThreshold", 0.0),
            unitLabel: try o.getString("unitLabel"),
            vialMg: try optDbl("vialMg"),
            diluentMl: try optDbl("diluentMl"),
            reconstitutedAtEpochSec: try o.optLongOrNull("reconstitutedAtEpochSec"),
            expiresAtEpochSec: try o.optLongOrNull("expiresAtEpochSec"),
            isActiveDraw: o.optBoolean("isActiveDraw", true),
            updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0),
            closedAtEpochSec: try o.optLongOrNull("closedAtEpochSec"),
            lastDayIso: optStr("lastDayIso"),
            deletedAtEpochSec: try o.optLongOrNull("deletedAtEpochSec"))
    }

    static func encodeCustomBehaviourObject(_ b: CustomBehaviourRecord) -> OrgJsonObject {
        var o = OrgJsonObject()
        o.put("id", b.id)
        o.put("title", b.title)
        o.put("prompt", b.prompt)
        o.put("answerKind", b.answerKind.rawValue)
        if let c = b.linkedConfounder { o.put("linkedConfounder", c.rawValue) }
        o.put("active", b.active)
        o.put("createdAtEpochSec", b.createdAtEpochSec)
        o.put("updatedAtEpochSec", b.updatedAtEpochSec)
        if let g = b.group, !g.isKotlinBlank { o.put("group", g) }
        if let u = b.unit, !u.isKotlinBlank { o.put("unit", u) }
        if let idx = b.sortIndex { o.put("sortIndex", idx) }
        if !b.aliases.isEmpty { o.put("aliases", OrgJson.array(b.aliases.map { .string($0) })) }
        return o
    }

    package static func encodeCustomBehaviour(_ b: CustomBehaviourRecord) throws -> String { try encodeCustomBehaviourObject(b).toString() }
    package static func decodeCustomBehaviour(_ json: String) throws -> CustomBehaviourRecord { try decodeCustomBehaviour(try OrgJson.parseObject(json)) }

    static func decodeCustomBehaviour(_ o: OrgJsonObject) throws -> CustomBehaviourRecord {
        let conf: ConfounderType? = o.has("linkedConfounder") && !o.isNull("linkedConfounder")
            ? ConfounderType(rawValue: o.optString("linkedConfounder", "")) : nil
        let group = o.has("group") && !o.isNull("group") ? nonBlank(o.optString("group", "")) : nil
        let unit = o.has("unit") && !o.isNull("unit") ? nonBlank(o.optString("unit", "")) : nil
        let sortIndex = o.has("sortIndex") && !o.isNull("sortIndex") ? try o.getInt("sortIndex") : nil
        var aliases: [String] = []
        if let arr = o.optJSONArray("aliases") {
            aliases = try arr.indices.map { try arr.getString($0) }
        }
        return try CustomBehaviourRecord(
            id: try o.getString("id"),
            title: try o.getString("title"),
            prompt: try o.getString("prompt"),
            answerKind: parseEnumOrDefault(o.optString("answerKind", ""), BehaviourAnswerKind.toggle),
            linkedConfounder: conf,
            active: o.optBoolean("active", true),
            createdAtEpochSec: o.optLong("createdAtEpochSec", 0),
            updatedAtEpochSec: o.optLong("updatedAtEpochSec", 0),
            group: group,
            unit: unit,
            sortIndex: sortIndex,
            aliases: aliases)
    }
}

extension OrgJsonObject {
    func optLongOrNull(_ key: String) throws -> Int64? {
        has(key) && !isNull(key) ? try getLong(key) : nil
    }
}

extension Comparable {
    /// Kotlin `takeIf { predicate }`.
    func nilUnless(_ predicate: (Self) -> Bool) -> Self? { predicate(self) ? self : nil }
}

extension Array {
    /// Kotlin `sortedBy` / `sortedWith`: stable (Swift `sort` is not), so equal keys keep their order.
    func kotlinSortedBy(_ less: (Element, Element) -> Bool) -> [Element] {
        enumerated().sorted { a, b in
            if less(a.element, b.element) { return true }
            if less(b.element, a.element) { return false }
            return a.offset < b.offset
        }.map(\.element)
    }
}
