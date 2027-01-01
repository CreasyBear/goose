// `Codable` in the `BiohackJsonCodec.encodeCustomCompound` / `decodeCustomCompound` schema (Android `BiohackStore.kt`):
// same keys, same optional keys left out when absent, same decode defaults. `compounds.json` entries use it.

private struct Key: CodingKey {
    var stringValue: String
    var intValue: Int? { nil }
    init(_ s: String) { stringValue = s }
    init?(stringValue: String) { self.stringValue = stringValue }
    init?(intValue: Int) { nil }
}

private typealias Box = KeyedDecodingContainer<Key>
private typealias OutBox = KeyedEncodingContainer<Key>

private extension Box {
    func req<T: Decodable>(_ k: String, _ t: T.Type = T.self) throws -> T { try decode(T.self, forKey: Key(k)) }
    func opt<T: Decodable>(_ k: String, _ t: T.Type = T.self) throws -> T? { try decodeIfPresent(T.self, forKey: Key(k)) }
    /// `parseEnumOrDefault`: an unknown or missing name falls back.
    func enumOr<E: RawRepresentable<String>>(_ k: String, _ fallback: E) throws -> E {
        (try opt(k, String.self)).flatMap(E.init(rawValue:)) ?? fallback
    }
    /// D33 F1: a reversed pair throws instead of trapping in `s...e` (Kotlin builds an empty range; a trap here would
    /// kill the host process on a corrupt custom-compound row).
    func range(_ start: String, _ end: String) throws -> ClosedRange<Double>? {
        guard let s = try opt(start, Double.self), let e = try opt(end, Double.self) else { return nil }
        guard s <= e else {
            throw DecodingError.dataCorruptedError(forKey: Key(start), in: self, debugDescription: "\(start) \(s) > \(end) \(e)")
        }
        return s...e
    }

    /// Runs a Kotlin `init { require(...) }` port and reports a failure as a `DecodingError` at `key` (D33 F2).
    func check(_ key: String, _ validate: () throws -> Void) throws {
        do { try validate() } catch let error as PkInvalidArgument {
            throw DecodingError.dataCorruptedError(forKey: Key(key), in: self, debugDescription: error.message)
        }
    }
}

private extension OutBox {
    mutating func put<T: Encodable>(_ k: String, _ v: T) throws { try encode(v, forKey: Key(k)) }
    mutating func putIfPresent<T: Encodable>(_ k: String, _ v: T?) throws { try encodeIfPresent(v, forKey: Key(k)) }
    mutating func putRange(_ start: String, _ end: String, _ r: ClosedRange<Double>?) throws {
        guard let r else { return }
        try put(start, r.lowerBound)
        try put(end, r.upperBound)
    }
}

extension PkCompoundSpec: Codable {
    public init(from decoder: any Decoder) throws {
        let o = try decoder.container(keyedBy: Key.self)
        let p = try o.nestedContainer(keyedBy: Key.self, forKey: Key("provenance"))
        let unit = try o.req("defaultDoseUnit", DoseUnit.self)
        let aliases = try o.opt("aliases", [String].self) ?? []
        self.init(
            id: try o.req("id"),
            name: try o.req("name"),
            category: try o.enumOr("category", PkCompoundCategory.custom),
            defaultRoute: try o.enumOr("defaultRoute", Route.oral),
            defaultFormulation: try o.enumOr("defaultFormulation", Formulation.immediateRelease),
            unitFamily: try o.opt("unitFamily", UnitFamily.self) ?? unit.family,
            defaultDose: DoseQuantity(try o.req("defaultDoseAmount"), unit),
            model: try o.req("model", KineticModel.self),
            provenance: PkProvenance(
                sourceTier: try p.enumOr("sourceTier", PkProvenanceTier.userCustom),
                citation: try p.req("citation"),
                halfLifeRangeHours: try p.range("halfLifeRangeStart", "halfLifeRangeEnd"),
                tmaxRangeHours: try p.range("tmaxRangeStart", "tmaxRangeEnd"),
                isProxyKinetic: try p.opt("isProxyKinetic") ?? false),
            qualitativeNotes: try o.opt("qualitativeNotes") ?? "",
            aliases: Set(aliases.map(\.kotlinTrimmed).filter { !$0.isEmpty }),
            titrationCadence: try o.opt("titrationCadence", [TitrationStep].self) ?? [],
            bedtimeCautionCanonicalMg: try o.opt("bedtimeCautionCanonicalMg"),
            bedtimeHighRiskCanonicalMg: try o.opt("bedtimeHighRiskCanonicalMg"),
            clearanceThresholdCanonical: try o.opt("clearanceThresholdCanonical"),
            routeOverrides: Self.decodeRouteOverrides(try o.opt("routeOverrides")))
        guard defaultDose.family == unitFamily else {
            throw DecodingError.dataCorruptedError(forKey: Key("unitFamily"), in: o,
                                                   debugDescription: "defaultDose family must match unitFamily for \(id)")
        }
        try p.check("citation") { try provenance.validate() }
        // Load-bearing defense in depth (D34 B7): re-runs model.validate() too; the tests rely on this call, keep it.
        try o.check("id") { try validate() }
    }

    public func encode(to encoder: any Encoder) throws {
        var o = encoder.container(keyedBy: Key.self)
        try o.put("id", id)
        try o.put("name", name)
        try o.put("category", category)
        try o.put("defaultRoute", defaultRoute)
        try o.put("defaultFormulation", defaultFormulation)
        try o.put("unitFamily", unitFamily)
        try o.put("defaultDoseAmount", defaultDose.amount)
        try o.put("defaultDoseUnit", defaultDose.unit)
        try o.put("model", model)
        var p = o.nestedContainer(keyedBy: Key.self, forKey: Key("provenance"))
        try p.put("sourceTier", provenance.sourceTier)
        try p.put("citation", provenance.citation)
        try p.putRange("halfLifeRangeStart", "halfLifeRangeEnd", provenance.halfLifeRangeHours)
        try p.putRange("tmaxRangeStart", "tmaxRangeEnd", provenance.tmaxRangeHours)
        try p.put("isProxyKinetic", provenance.isProxyKinetic)
        try o.put("qualitativeNotes", qualitativeNotes)
        try o.put("aliases", aliases.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) })  // Kotlin sorted(): UTF-16 order
        try o.put("titrationCadence", titrationCadence.enumerated()
            .sorted { ($0.element.stepIndex, $0.offset) < ($1.element.stepIndex, $1.offset) }.map(\.element))
        try o.putIfPresent("bedtimeCautionCanonicalMg", bedtimeCautionCanonicalMg)
        try o.putIfPresent("bedtimeHighRiskCanonicalMg", bedtimeHighRiskCanonicalMg)
        try o.putIfPresent("clearanceThresholdCanonical", clearanceThresholdCanonical)
        if !routeOverrides.isEmpty {
            var map: [String: RouteKinetics] = [:]
            for (r, rk) in routeOverrides { map[r.rawValue] = rk }
            try o.put("routeOverrides", map)
        }
    }

    private static func decodeRouteOverrides(_ raw: [String: RouteKinetics]?) -> [Route: RouteKinetics] {
        guard let raw else { return [:] }
        var out: [Route: RouteKinetics] = [:]
        for (k, v) in raw {
            out[Route.fromCodeOrDefault(k, default: v.route)] = v
        }
        return out
    }
}

extension TitrationStep: Codable {
    public init(from decoder: any Decoder) throws {
        let o = try decoder.container(keyedBy: Key.self)
        self.init(stepIndex: try o.req("stepIndex"),
                  doseQuantity: DoseQuantity(try o.req("doseAmount"), try o.req("doseUnit")),
                  intervalHours: try o.req("intervalHours"),
                  durationDays: try o.req("durationDays"),
                  label: try o.opt("label") ?? "",
                  route: try o.opt("route", String.self).map { Route.fromCodeOrDefault($0) },
                  formulation: try o.opt("formulation", Formulation.self),
                  targetLocalMin: try o.opt("targetLocalMin", Int.self),
                  stepKind: try o.enumOr("stepKind", ScheduleStepKind.active))
        try o.check("stepIndex") { try validate() }
    }

    public func encode(to encoder: any Encoder) throws {
        var o = encoder.container(keyedBy: Key.self)
        try o.put("stepIndex", stepIndex)
        try o.put("doseAmount", doseQuantity.amount)
        try o.put("doseUnit", doseQuantity.unit)
        try o.put("intervalHours", intervalHours)
        try o.put("durationDays", durationDays)
        if !label.isEmpty { try o.put("label", label) }
        try o.putIfPresent("route", route)
        try o.putIfPresent("formulation", formulation)
        try o.putIfPresent("targetLocalMin", targetLocalMin)
        if stepKind != .active { try o.put("stepKind", stepKind) }
    }
}

extension KineticModel: Codable {
    public init(from decoder: any Decoder) throws {
        let o = try decoder.container(keyedBy: Key.self)
        switch try o.req("type", String.self) {
        case "BATEMAN_1COMP":
            let fed: FedEffectSpec? = try o.contains(Key("fedEffect")) ? {
                let f = try o.nestedContainer(keyedBy: Key.self, forKey: Key("fedEffect"))
                let spec = FedEffectSpec(tmaxMultiplier: try f.req("tmaxMultiplier"), lagHours: try f.opt("lagHours") ?? 0.0,
                                         note: try f.opt("note") ?? "")
                try f.check("tmaxMultiplier") { try spec.validate() }
                return spec
            }() : nil
            self = .bateman1Comp(.init(halfLifeHours: try o.req("halfLifeHours"), timeToPeakHours: try o.req("timeToPeakHours"),
                                       bioavailability: try o.opt("bioavailability") ?? 1.0, fedEffect: fed,
                                       typicalIntervalHours: try o.opt("typicalIntervalHours")))
        case "BIMODAL_RELEASE":
            self = .bimodalRelease(.init(halfLifeHours: try o.req("halfLifeHours"), irTimeToPeakHours: try o.req("irTimeToPeakHours"),
                                         bioavailability: try o.req("bioavailability"), immediateFraction: try o.req("immediateFraction"),
                                         erLagHours: try o.req("erLagHours"), erDurationHours: try o.req("erDurationHours")))
        case "SATURABLE_ETHANOL":
            let d = SaturableEthanol()
            self = .saturableEthanol(.init(
                zeroOrderBetaGdLPerHour: try o.opt("zeroOrderBetaGdLPerHour") ?? d.zeroOrderBetaGdLPerHour,
                holfordVmaxGramsPerHourAt70Kg: try o.opt("holfordVmaxGramsPerHourAt70Kg") ?? d.holfordVmaxGramsPerHourAt70Kg,
                michaelisKmGdL: try o.opt("michaelisKmGdL") ?? d.michaelisKmGdL,
                clearThresholdGdL: try o.opt("clearThresholdGdL") ?? d.clearThresholdGdL))
        case "TISSUE_SATURATION":
            self = .tissueSaturation(.init(maintenanceDaysToSaturation: try o.req("maintenanceDaysToSaturation"),
                                           loadingDoseGramsPerDay: try o.req("loadingDoseGramsPerDay"),
                                           loadingDaysToSaturation: try o.req("loadingDaysToSaturation"),
                                           washoutDays: try o.req("washoutDays")))
        case "HOMEOSTATIC_INTAKE":
            let linked = try o.opt("linkedTelemetry", String.self)
            self = .homeostaticIntake(.init(absorptionWindowHours: try o.range("absorptionWindowStart", "absorptionWindowEnd"),
                                            linkedTelemetry: linked?.isKotlinBlank == false ? linked : nil,
                                            refusalReason: try o.opt("refusalReason") ?? HomeostaticIntake.defaultRefusalReason))
        case "TISSUE_STORE":
            let weeksStart: Int = try o.req("steadyStateWeeksStart")
            let weeksEnd: Int = try o.req("steadyStateWeeksEnd")
            guard weeksStart <= weeksEnd else {  // D33 F1: never build a reversed `ClosedRange`
                throw DecodingError.dataCorruptedError(forKey: Key("steadyStateWeeksStart"), in: o,
                                                       debugDescription: "steadyStateWeeksStart \(weeksStart) > steadyStateWeeksEnd \(weeksEnd)")
            }
            self = .tissueStore(.init(linkedBiomarkerKey: try o.req("linkedBiomarkerKey"),
                                      steadyStateWeeks: weeksStart...weeksEnd,
                                      washoutDays: try o.req("washoutDays"),
                                      refusalReason: try o.opt("refusalReason") ?? TissueStore.defaultRefusalReason))
        case "PHASE_ENVELOPE":
            self = .phaseEnvelope(.init(onsetMinMin: try o.req("onsetMinMin"), onsetMaxMin: try o.req("onsetMaxMin"),
                                        comeupMinMin: try o.req("comeupMinMin"), comeupMaxMin: try o.req("comeupMaxMin"),
                                        peakMinMin: try o.req("peakMinMin"), peakMaxMin: try o.req("peakMaxMin"),
                                        offsetMinMin: try o.req("offsetMinMin"), offsetMaxMin: try o.req("offsetMaxMin"),
                                        totalMinMin: try o.req("totalMinMin"), totalMaxMin: try o.req("totalMaxMin"),
                                        afterEffectsMinMin: try o.opt("afterEffectsMinMin") ?? 0.0,
                                        afterEffectsMaxMin: try o.opt("afterEffectsMaxMin") ?? 0.0))
        case let other:
            throw DecodingError.dataCorruptedError(forKey: Key("type"), in: o, debugDescription: "unknown kinetic model type \(other)")
        }
        try o.check("type") { try validate() }
    }

    public func encode(to encoder: any Encoder) throws {
        var o = encoder.container(keyedBy: Key.self)
        try o.put("type", type)
        switch self {
        case .bateman1Comp(let m):
            try o.put("halfLifeHours", m.halfLifeHours)
            try o.put("timeToPeakHours", m.timeToPeakHours)
            try o.put("bioavailability", m.bioavailability)
            if let fe = m.fedEffect {
                var f = o.nestedContainer(keyedBy: Key.self, forKey: Key("fedEffect"))
                try f.put("tmaxMultiplier", fe.tmaxMultiplier)
                try f.put("lagHours", fe.lagHours)
                if !fe.note.isEmpty { try f.put("note", fe.note) }
            }
            try o.putIfPresent("typicalIntervalHours", m.typicalIntervalHours)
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
            try o.put("maintenanceDaysToSaturation", m.maintenanceDaysToSaturation)
            try o.put("loadingDoseGramsPerDay", m.loadingDoseGramsPerDay)
            try o.put("loadingDaysToSaturation", m.loadingDaysToSaturation)
            try o.put("washoutDays", m.washoutDays)
        case .homeostaticIntake(let m):
            try o.putRange("absorptionWindowStart", "absorptionWindowEnd", m.absorptionWindowHours)
            try o.putIfPresent("linkedTelemetry", m.linkedTelemetry)
            try o.put("refusalReason", m.refusalReason)
        case .tissueStore(let m):
            try o.put("linkedBiomarkerKey", m.linkedBiomarkerKey)
            try o.put("steadyStateWeeksStart", m.steadyStateWeeks.lowerBound)
            try o.put("steadyStateWeeksEnd", m.steadyStateWeeks.upperBound)
            try o.put("washoutDays", m.washoutDays)
            try o.put("refusalReason", m.refusalReason)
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
    }
}
