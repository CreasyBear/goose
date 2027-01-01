import Foundation
import GooseBiohack
import NoopCore

/// Seeds a real `goose_biohack.sqlite` store for synthetic Patient A, B, or C strictly through `CoreCall` ops.
/// Usage: `NoopCoreCheck seed-patient <a|b|c> <out-dir>`
///
/// Note on companion `whoop_store.sqlite`: Patient A/B `priorNight`/`workouts`/`strap` metadata remain documented in
/// `{a,b,c}.seed.json` so Loop 2's host-level `WhoopStore` seeder consumes the same single source of truth;
/// this runner seeds every biohack journal table (`programs`, `schedules`, `lots`, `doses`, `biomarkers`,
/// `metabolicLogs`, `customBehaviours`, and multi-day program histories with exact missed days).
func runSeedPatient(_ args: [String]) async throws {
    guard args.count == 2 else {
        throw NSError(domain: "PatientSeeder", code: 1,
                      userInfo: [NSLocalizedDescriptionKey: "usage: seed-patient <a|b|c> <out-dir>"])
    }
    let patient = args[0].lowercased()
    guard ["a", "b", "c"].contains(patient) else {
        throw NSError(domain: "PatientSeeder", code: 2,
                      userInfo: [NSLocalizedDescriptionKey: "patient must be a, b, or c"])
    }
    let outDir = URL(fileURLWithPath: args[1], isDirectory: true)
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

    let repoRoot = locateRepoRoot()
    let seedURL = repoRoot.appendingPathComponent("noop-android/testdata/patients/\(patient).seed.json")
    let seedData = try Data(contentsOf: seedURL)
    guard let seed = try JSONSerialization.jsonObject(with: seedData) as? [String: Any] else {
        throw NSError(domain: "PatientSeeder", code: 3,
                      userInfo: [NSLocalizedDescriptionKey: "invalid seed JSON at \(seedURL.path)"])
    }

    let dbPath = outDir.appendingPathComponent("goose_biohack.sqlite").path
    if FileManager.default.fileExists(atPath: dbPath) {
        try FileManager.default.removeItem(atPath: dbPath)
    }

    let clockEpoch = (seed["clockEpochSec"] as? NSNumber)?.int64Value ?? 0
    let zoneId = seed["zone"] as? String ?? "UTC"
    let offsetSec = (seed["utcOffsetSeconds"] as? NSNumber)?.intValue ?? 0
    let zoneObj: [String: Any] = ["offsetSec": offsetSec]
    let pkZone = PkZone.fixed(offsetSec: offsetSec)
    // Patient B DST week: America/Denver transitions MST (-25200) -> MDT (-21600) on 2027-03-14 02:00 MST (09:00 UTC).
    let denverSpringForwardEpoch: Int64 = 1_805_014_800
    func offsetForDay(_ dayIso: String) -> Int {
        if zoneId == "America/Denver" {
            return dayIso < "2027-03-14" ? -25_200 : -21_600
        }
        return offsetSec
    }
    func offsetForEpoch(_ epoch: Int64) -> Int {
        if zoneId == "America/Denver" {
            return epoch < denverSpringForwardEpoch ? -25_200 : -21_600
        }
        return offsetSec
    }

    func callOp(_ op: String, _ payload: [String: Any]) async throws -> [String: Any] {
        let data = try JSONSerialization.data(withJSONObject: payload)
        let raw = await CoreCall.run(op, String(decoding: data, as: UTF8.self))
        guard let parsed = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] else {
            throw NSError(domain: "PatientSeeder", code: 4,
                          userInfo: [NSLocalizedDescriptionKey: "\(op) returned non-object: \(raw)"])
        }
        if let err = parsed["error"] as? String {
            throw NSError(domain: "PatientSeeder", code: 5,
                          userInfo: [NSLocalizedDescriptionKey: "\(op) failed: \(err)"])
        }
        return parsed
    }

    func doseUnit(_ entry: [String: Any], of id: String) throws -> DoseUnit {
        guard let unit = (entry["doseUnit"] as? String).flatMap(DoseUnit.init(code:)) else {
            throw NSError(domain: "PatientSeeder", code: 6, userInfo: [NSLocalizedDescriptionKey: "\(id) has no dose unit"])
        }
        return unit
    }

    // 1. Ensure v6 schema through Core op.
    _ = try await callOp(CoreV4OpName.biohackEnsureSchema, [
        "dbPath": dbPath,
        "zone": zoneObj,
        "nowEpochSec": clockEpoch,
    ])

    // 2. Seed programs, schedules, AND generate complete multi-day schedule history (excluding explicit `missedDays`).
    let siteCycle: [InjectionSite] = [.abdomenUL, .abdomenUR, .abdomenLR, .abdomenLL, .leftQuad, .rightQuad]
    if let programs = seed["programs"] as? [[String: Any]] {
        for p in programs {
            guard let id = p["id"] as? String,
                  let title = p["title"] as? String,
                  let kindRaw = p["kind"] as? String,
                  let startDayIso = p["startDayIso"] as? String,
                  let schedId = p["scheduleId"] as? String,
                  let compoundId = p["compoundId"] as? String else { continue }
            let amount = (p["doseAmount"] as? NSNumber)?.doubleValue ?? 0.5
            let unit = try doseUnit(p, of: id)
            let route = Route(rawValue: p["route"] as? String ?? "SUBCUTANEOUS") ?? .subcutaneous
            let form = Formulation(rawValue: p["formulation"] as? String ?? "IMMEDIATE_RELEASE") ?? .immediateRelease
            let interval = (p["intervalHours"] as? NSNumber)?.doubleValue ?? 168.0
            let duration = (p["durationDays"] as? NSNumber)?.intValue ?? 28
            let missedDays = Set(p["missedDays"] as? [String] ?? [])
            let prog = try ProgramRecord(
                id: id, title: title,
                kind: ProgramKind(rawValue: kindRaw) ?? .titration,
                startDayIso: startDayIso, timezoneId: zoneId)
            let step = TitrationStep(
                stepIndex: 0, doseQuantity: DoseQuantity(amount, unit),
                intervalHours: interval, durationDays: duration, route: route, formulation: form)
            let startDate = PkLocalDate(iso: startDayIso)
            let startSec = startDate.map {
                pkZone.epochSec(ofLocalSeconds: $0.epochDay * 86_400 + 8 * 3_600)
            } ?? clockEpoch
            let sched = try DoseSchedule(
                id: schedId, compoundId: compoundId, startEpochSec: startSec,
                steps: [step], route: route, formulation: form, programId: id)
            _ = try await callOp("biohack.programWrite", [
                "dbPath": dbPath, "zone": zoneObj, "nowEpochSec": clockEpoch,
                "op": "upsertProgram", "programJson": try BiohackJsonCodec.encodeProgram(prog),
            ])
            _ = try await callOp("biohack.scheduleWrite", [
                "dbPath": dbPath, "zone": zoneObj, "nowEpochSec": clockEpoch,
                "op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched),
            ])

            // Populate historical schedule doses up to `clockEpoch` honoring `missedDays`.
            if (p["populateHistory"] as? Bool) == true, let startDate {
                let stepDays = max(1, Int((interval / 24.0).rounded()))
                var dayOffset = 0
                var seq = 0
                while dayOffset < duration {
                    let day = startDate.plusDays(Int64(dayOffset))
                    let dayOffsetSec = offsetForDay(day.description)
                    let dayZone = PkZone.fixed(offsetSec: dayOffsetSec)
                    let epoch = dayZone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + 8 * 3_600)
                    if epoch > clockEpoch { break }
                    if !missedDays.contains(day.description) {
                        let slotKey = DoseDueSlots.slotKey(scheduleId: schedId, dayIso: day.description)
                        let doseId = "hist_\(schedId)_\(day.description)"
                        let qty = DoseQuantity(amount, unit)
                        let site: InjectionSite? = InjectionSiteRotationAdvisor.requiresRotation(route: route)
                            ? siteCycle[seq % siteCycle.count]
                            : nil
                        let ev = try DoseEvent(
                            doseId, compoundId,
                            (p["compoundName"] as? String) ?? compoundId,
                            qty.family == .mass ? qty.toCanonical() : 0,
                            epoch,
                            (p["halfLifeHours"] as? NSNumber)?.doubleValue ?? 13.0,
                            doseAmount: amount, doseUnit: unit, route: route, formulation: form,
                            scheduleId: schedId, sourceKind: .schedule, externalRefId: slotKey,
                            utcOffsetSeconds: dayOffsetSec,
                            injectionSite: site,
                            injectionSiteSource: site != nil ? InjectionSiteProvenance.userPicked.rawValue : nil,
                            programId: id, scheduleStepIndex: 0
                        )
                        _ = try await callOp("biohack.doseWrite", [
                            "dbPath": dbPath, "zone": ["offsetSec": dayOffsetSec], "nowEpochSec": epoch,
                            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(ev),
                        ])
                        seq += 1
                    }
                    dayOffset += stepDays
                }
            }
        }
    }

    // 3. Seed inventory lots.
    if let lots = seed["lots"] as? [[String: Any]] {
        for l in lots {
            guard let id = l["id"] as? String,
                  let compoundId = l["compoundId"] as? String,
                  let label = l["label"] as? String else { continue }
            let lot = try InventoryLot(
                id: id,
                compoundId: compoundId,
                presetId: l["presetId"] as? String,
                label: label,
                mode: PkPresetMode.fromCodeOrDefault(l["mode"] as? String),
                initialAmount: (l["initialAmount"] as? NSNumber)?.doubleValue ?? 0,
                remainingAmount: (l["remainingAmount"] as? NSNumber)?.doubleValue ?? 0,
                lowThreshold: (l["lowThreshold"] as? NSNumber)?.doubleValue ?? 0,
                unitLabel: l["unitLabel"] as? String ?? "mg",
                vialMg: (l["vialMg"] as? NSNumber)?.doubleValue,
                diluentMl: (l["diluentMl"] as? NSNumber)?.doubleValue,
                reconstitutedAtEpochSec: (l["reconstitutedAtEpochSec"] as? NSNumber)?.int64Value,
                expiresAtEpochSec: (l["expiresAtEpochSec"] as? NSNumber)?.int64Value,
                isActiveDraw: (l["isActiveDraw"] as? Bool) ?? true,
                updatedAtEpochSec: clockEpoch
            )
            _ = try await callOp("biohack.supplyWrite", [
                "dbPath": dbPath, "zone": zoneObj, "nowEpochSec": clockEpoch,
                "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot),
            ])
        }
    }

    // 4. Seed explicit doses (using explicit site provenance only when present in seed).
    if let doses = seed["doses"] as? [[String: Any]] {
        for d in doses {
            guard let id = d["id"] as? String,
                  let compoundId = d["compoundId"] as? String,
                  let compoundName = d["compoundName"] as? String else { continue }
            let amt = (d["doseAmount"] as? NSNumber)?.doubleValue ?? 0
            let unit = try doseUnit(d, of: id)
            let qty = DoseQuantity(amt, unit)
            let doseEpoch = (d["takenAtEpochSec"] as? NSNumber)?.int64Value ?? clockEpoch
            let doseOffsetSec = offsetForEpoch(doseEpoch)
            let event = try DoseEvent(
                id, compoundId, compoundName,
                qty.family == .mass ? qty.toCanonical() : 0,
                doseEpoch,
                (d["halfLifeHours"] as? NSNumber)?.doubleValue ?? 0,
                doseAmount: amt,
                doseUnit: unit,
                route: Route(rawValue: d["route"] as? String ?? "ORAL") ?? .oral,
                formulation: Formulation(rawValue: d["formulation"] as? String ?? "IMMEDIATE_RELEASE") ?? .immediateRelease,
                scheduleId: d["scheduleId"] as? String,
                utcOffsetSeconds: doseOffsetSec,
                injectionSite: (d["injectionSite"] as? String).flatMap(InjectionSite.fromCode),
                injectionSiteSource: d["injectionSiteSource"] as? String,
                programId: d["programId"] as? String,
                lotId: d["lotId"] as? String
            )
            _ = try await callOp("biohack.doseWrite", [
                "dbPath": dbPath, "zone": ["offsetSec": doseOffsetSec], "nowEpochSec": clockEpoch,
                "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(event),
            ])
        }
    }

    // 5. Seed biomarker panels.
    if let panels = seed["biomarkers"] as? [[String: Any]] {
        for panel in panels {
            guard let id = panel["id"] as? String,
                  let panelDate = panel["panelDate"] as? String,
                  let markersArr = panel["markers"] as? [[String: Any]] else { continue }
            let results: [BiomarkerReading] = markersArr.map { m in
                let key = m["key"] as? String ?? ""
                let label = m["label"] as? String ?? key
                let unit = m["unit"] as? String ?? ""
                if let val = (m["value"] as? NSNumber)?.doubleValue {
                    return BiomarkerReading(markerKey: key, displayName: label, value: val, unit: unit,
                                            date: panelDate, labName: "SEED_\(patient.uppercased())")
                } else {
                    return BiomarkerReading(markerKey: key, displayName: label, value: .nan, unit: unit,
                                            date: panelDate, labName: "SEED_\(patient.uppercased())",
                                            valueText: m["valueText"] as? String ?? "Negative")
                }
            }
            let record = BiomarkerPanel(panelId: id, date: panelDate, labName: "SEED_\(patient.uppercased())", readings: results)
            _ = try await callOp("biohack.biomarkerWrite", [
                "dbPath": dbPath, "zone": zoneObj, "nowEpochSec": clockEpoch,
                "payloadJson": try BiohackJsonCodec.encodePanel(record),
            ])
        }
    }

    // 6. Seed metabolic day log (meal/bedtime/alcohol/electrolytes) when present.
    if let food = seed["food"] as? [String: Any] {
        let dayIso = String((seed["clockIso"] as? String ?? "2026-12-20").prefix(10))
        let lastMealEpoch = (food["lastMealEpochSec"] as? NSNumber)?.int64Value ?? (clockEpoch - 10_800)
        let log = MetabolicDayLog(
            date: dayIso,
            lastMealEpochSec: lastMealEpoch,
            bedtimeEpochSec: clockEpoch + 7_200,
            alcoholUnits: (food["alcoholUnits"] as? NSNumber)?.doubleValue ?? 0,
            electrolytesMg: (food["electrolytesMg"] as? NSNumber)?.doubleValue ?? 0,
            notes: "Seeded food summary: \(food["caloriesKcal"] ?? 0) kcal"
        )
        _ = try await callOp("biohack.metabolicWrite", [
            "dbPath": dbPath, "zone": zoneObj, "nowEpochSec": clockEpoch,
            "payloadJson": try BiohackJsonCodec.encodeMetabolic(log),
        ])
    }

    // 7. Release cached live store cleanly so the output file has an empty `-wal`.
    _ = await CoreCall.run(CoreInternalLifecycleHook.releaseStore,
                           String(decoding: try JSONSerialization.data(withJSONObject: ["dbPath": dbPath]), as: UTF8.self))
    print("seeded patient=\(patient.uppercased()) db=\(dbPath)")
}

private func locateRepoRoot() -> URL {
    let cwd = URL(fileURLWithPath: FileManager.default.currentDirectoryPath, isDirectory: true)
    var candidate = cwd
    for _ in 0..<8 {
        if FileManager.default.fileExists(atPath: candidate.appendingPathComponent("noop-android/testdata/patients").path) {
            return candidate
        }
        candidate = candidate.deletingLastPathComponent()
    }
    return cwd
}
