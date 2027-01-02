import Foundation

public enum InjectionSiteZone: String, Codable, Sendable, CaseIterable {
    case abdomen = "ABDOMEN"
    case deltoid = "DELTOID"
    case quad = "QUAD"
    case glute = "GLUTE"
    case other = "OTHER"
}

public enum InjectionSite: String, Codable, Sendable, CaseIterable {
    case abdomenUL = "ABDOMEN_UL"
    case abdomenUR = "ABDOMEN_UR"
    case abdomenLR = "ABDOMEN_LR"
    case abdomenLL = "ABDOMEN_LL"
    case leftDelt = "LEFT_DELT"
    case rightDelt = "RIGHT_DELT"
    case leftQuad = "LEFT_QUAD"
    case rightQuad = "RIGHT_QUAD"
    case leftGlute = "LEFT_GLUTE"
    case rightGlute = "RIGHT_GLUTE"
    case ventrogluteL = "VENTROGLUTE_L"
    case ventrogluteR = "VENTROGLUTE_R"
    case sublingual = "SUBLINGUAL"
    case oral = "ORAL"

    public var label: String {
        switch self {
        case .abdomenUL: "Abdomen UL"
        case .abdomenUR: "Abdomen UR"
        case .abdomenLR: "Abdomen LR"
        case .abdomenLL: "Abdomen LL"
        case .leftDelt: "Left Delt"
        case .rightDelt: "Right Delt"
        case .leftQuad: "Left Quad"
        case .rightQuad: "Right Quad"
        case .leftGlute: "Left Glute"
        case .rightGlute: "Right Glute"
        case .ventrogluteL: "Left Ventroglute"
        case .ventrogluteR: "Right Ventroglute"
        case .sublingual: "Sublingual"
        case .oral: "Oral"
        }
    }

    public var zone: InjectionSiteZone {
        switch self {
        case .abdomenUL, .abdomenUR, .abdomenLR, .abdomenLL: .abdomen
        case .leftDelt, .rightDelt: .deltoid
        case .leftQuad, .rightQuad: .quad
        case .leftGlute, .rightGlute, .ventrogluteL, .ventrogluteR: .glute
        case .sublingual, .oral: .other
        }
    }

    public var isParenteral: Bool {
        switch self {
        case .sublingual, .oral: false
        default: true
        }
    }

    public static let subcutaneousRotationPool: [InjectionSite] = [
        .abdomenUL, .abdomenUR, .abdomenLR, .abdomenLL,
        .leftQuad, .rightQuad, .leftDelt, .rightDelt
    ]

    public static let abdomenQuadPool: [InjectionSite] = [
        .abdomenUL, .abdomenUR, .abdomenLR, .abdomenLL
    ]

    public static let intramuscularRotationPool: [InjectionSite] = [
        .leftDelt, .rightDelt, .leftQuad, .rightQuad, .ventrogluteL, .ventrogluteR, .leftGlute, .rightGlute
    ]

    package static func fromCode(_ raw: String?) -> InjectionSite? {
        guard let raw, !raw.isKotlinBlank else { return nil }
        let norm = raw.kotlinTrimmed.uppercased()
            .replacingOccurrences(of: " ", with: "_")
            .replacingOccurrences(of: "-", with: "_")
        switch norm {
        case "ABDOMEN_UL": return .abdomenUL
        case "ABDOMEN_UR": return .abdomenUR
        case "ABDOMEN_LR": return .abdomenLR
        case "ABDOMEN_LL": return .abdomenLL
        case "LEFT_DELT", "DELT_L": return .leftDelt
        case "RIGHT_DELT", "DELT_R": return .rightDelt
        case "LEFT_QUAD", "QUAD_L": return .leftQuad
        case "RIGHT_QUAD", "QUAD_R": return .rightQuad
        case "LEFT_GLUTE", "GLUTE_L": return .leftGlute
        case "RIGHT_GLUTE", "GLUTE_R": return .rightGlute
        case "VENTROGLUTE_L", "LEFT_VENTROGLUTE": return .ventrogluteL
        case "VENTROGLUTE_R", "RIGHT_VENTROGLUTE": return .ventrogluteR
        case "SUBLINGUAL": return .sublingual
        case "ORAL": return .oral
        default: return InjectionSite(rawValue: norm)
        }
    }
}

public enum InjectionSitePolicy: String, Codable, Sendable, CaseIterable {
    case rotateAll = "ROTATE_ALL"
    case abdomen4Quad = "ABDOMEN_4QUAD"
    case deltLR = "DELT_LR"
    case quadLR = "QUAD_LR"
    case gluteLR = "GLUTE_LR"
    case none = "NONE"

    public func sites(for route: Route) -> [InjectionSite] {
        switch self {
        case .abdomen4Quad:
            return InjectionSite.abdomenQuadPool
        case .deltLR:
            return [.leftDelt, .rightDelt]
        case .quadLR:
            return [.leftQuad, .rightQuad]
        case .gluteLR:
            return [.ventrogluteL, .ventrogluteR]
        case .rotateAll:
            return route == .intramuscular
                ? InjectionSite.intramuscularRotationPool
                : InjectionSite.subcutaneousRotationPool
        case .none:
            return []
        }
    }
}

public enum InjectionSiteProvenance: String, Codable, Sendable, Hashable, CaseIterable {
    case userPicked
    case acceptedSuggestion
    case legacyUnknown
}

public enum InjectionSiteHistoryState: Codable, Sendable, Hashable {
    case none
    case unsitedRecent(count: Int)
    case known
}

public struct SiteRotationStatus: Codable, Sendable, Hashable {
    public let recommendedSite: InjectionSite?
    public let lastUsedSite: InjectionSite?
    public let daysSinceBySite: [String: Int?]
    public let cooldownDays: Int
    public let isCooldownSatisfied: Bool?
    public let historyState: InjectionSiteHistoryState
    public let candidateOrder: [InjectionSite]
    public let reason: String

    public init(recommendedSite: InjectionSite?, lastUsedSite: InjectionSite?,
                daysSinceBySite: [String: Int?], cooldownDays: Int,
                isCooldownSatisfied: Bool?, candidateOrder: [InjectionSite], reason: String,
                historyState: InjectionSiteHistoryState? = nil) {
        self.recommendedSite = recommendedSite
        self.lastUsedSite = lastUsedSite
        self.daysSinceBySite = daysSinceBySite
        self.cooldownDays = cooldownDays
        self.isCooldownSatisfied = isCooldownSatisfied
        self.historyState = historyState ?? (lastUsedSite != nil ? .known : .none)
        self.candidateOrder = candidateOrder
        self.reason = reason
    }

    private enum CodingKeys: String, CodingKey {
        case recommendedSite, lastUsedSite, daysSinceBySite, cooldownDays, isCooldownSatisfied, historyState, candidateOrder, reason
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(recommendedSite, forKey: .recommendedSite)
        try c.encode(lastUsedSite, forKey: .lastUsedSite)
        try c.encode(daysSinceBySite, forKey: .daysSinceBySite)
        try c.encode(cooldownDays, forKey: .cooldownDays)
        try c.encode(isCooldownSatisfied, forKey: .isCooldownSatisfied)
        try c.encode(historyState, forKey: .historyState)
        try c.encode(candidateOrder, forKey: .candidateOrder)
        try c.encode(reason, forKey: .reason)
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.recommendedSite = try c.decodeIfPresent(InjectionSite.self, forKey: .recommendedSite)
        self.lastUsedSite = try c.decodeIfPresent(InjectionSite.self, forKey: .lastUsedSite)
        self.daysSinceBySite = try c.decode([String: Int?].self, forKey: .daysSinceBySite)
        self.cooldownDays = try c.decode(Int.self, forKey: .cooldownDays)
        self.isCooldownSatisfied = try c.decodeIfPresent(Bool.self, forKey: .isCooldownSatisfied)
        self.candidateOrder = try c.decode([InjectionSite].self, forKey: .candidateOrder)
        self.reason = try c.decode(String.self, forKey: .reason)
        self.historyState = try c.decodeIfPresent(InjectionSiteHistoryState.self, forKey: .historyState)
            ?? (self.lastUsedSite != nil ? .known : .none)
    }
}

public struct InjectionSiteRecommendation: Sendable, Hashable {
    public var recommendedSite: InjectionSite
    public var lastUsedSite: InjectionSite?
    public var daysSinceLastUsedAtSite: Int?
    public var isCooldownSatisfied: Bool?
    public var historyState: InjectionSiteHistoryState
    public var reason: String
    public var candidateOrder: [InjectionSite]
    public var daysSinceBySite: [InjectionSite: Int?]

    public init(recommendedSite: InjectionSite, lastUsedSite: InjectionSite?, daysSinceLastUsedAtSite: Int?,
                isCooldownSatisfied: Bool?, reason: String, candidateOrder: [InjectionSite],
                daysSinceBySite: [InjectionSite: Int?] = [:],
                historyState: InjectionSiteHistoryState? = nil) {
        self.recommendedSite = recommendedSite
        self.lastUsedSite = lastUsedSite
        self.daysSinceLastUsedAtSite = daysSinceLastUsedAtSite
        self.isCooldownSatisfied = isCooldownSatisfied
        self.historyState = historyState ?? (lastUsedSite != nil ? .known : .none)
        self.reason = reason
        self.candidateOrder = candidateOrder
        self.daysSinceBySite = daysSinceBySite
    }
}

/// One injection, as a site remembers it: where the needle went and when, and not what was in it.
public struct SiteUse: Sendable, Hashable {
    /// Nil when nobody recorded where it went. It was an injection all the same, and a page says how many have no site.
    public let site: InjectionSite?
    public let takenAtSec: Int64
    /// The clock where it was taken. Its days are counted on that one.
    public let zone: PkZone

    public init(site: InjectionSite?, takenAtSec: Int64, zone: PkZone) {
        self.site = site
        self.takenAtSec = takenAtSec
        self.zone = zone
    }

    /// Nil for a dose that no needle gave: it has no site on the body, and its route is not an injected one.
    public init?(site: InjectionSite?, route: Route?, takenAtSec: Int64, zone: PkZone) {
        let site = site.flatMap { $0.isParenteral ? $0 : nil }
        guard site != nil || route.map(InjectionSiteRotationAdvisor.requiresRotation) == true else { return nil }
        self.init(site: site, takenAtSec: takenAtSec, zone: zone)
    }

    /// The injections among `doses`, of every compound. `zone` is for a dose that does not say which clock it was taken on.
    public static func of(_ doses: [DoseEvent], zone: PkZone) -> [SiteUse] {
        doses.compactMap { SiteUse(site: $0.injectionSite, route: $0.route, takenAtSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)) }
    }

    /// The 04:00 days since it: one yesterday evening was a day ago.
    func daysAgo(nowEpochSec: Int64) -> Int {
        func day(_ sec: Int64) -> Int64 { DoseDueSlots.logicalDay(nowSec: sec, zone: zone).epochDay }
        return Int(day(nowEpochSec) - day(takenAtSec))
    }
}

public enum InjectionSiteRotationAdvisor {
    public static func requiresRotation(route: Route) -> Bool {
        route == .subcutaneous || route == .intramuscular
    }

    /// How far back an injection with no site is still a recent one.
    static let recentDays = 90

    static func defaultPolicy(for route: Route) -> InjectionSitePolicy {
        switch route {
        case .subcutaneous: .abdomen4Quad
        case .intramuscular: .deltLR
        default: .none
        }
    }

    /// Recommends the least-recently-used injection site for parenteral routes (`subcutaneous` / `intramuscular`).
    /// `uses` is every injection, whatever was in it: a site rests from the needle and not from one compound (K100).
    /// When `allowedSites` is non-empty, it takes precedence over `policy` so callers can pass explicit pools
    /// (e.g. 6-site abdomen + quads excluding deltoids).
    /// Never falls back to random selection: ties preserve deterministic pool order.
    public static func recommendNextSite(route: Route, policy: InjectionSitePolicy? = nil, allowedSites: [InjectionSite]? = nil,
                                         uses: [SiteUse], nowEpochSec: Int64, cooldownDays: Int = 7) -> InjectionSiteRecommendation? {
        guard requiresRotation(route: route) else { return nil }
        let effectivePolicy = policy ?? defaultPolicy(for: route)
        let pool: [InjectionSite]
        if let allowedSites, !allowedSites.isEmpty {
            var seen = Set<InjectionSite>()
            pool = allowedSites.filter { $0.isParenteral && seen.insert($0).inserted }
        } else {
            pool = effectivePolicy.sites(for: route)
        }
        guard !pool.isEmpty else { return nil }

        // The last use of each site, a suggested one too: that is saved only once the user confirmed it.
        var lastUseBySite: [InjectionSite: SiteUse] = [:]
        var mostRecentOverall: (site: InjectionSite, takenAtSec: Int64)?
        var unsitedCount = 0
        for use in uses where use.takenAtSec <= nowEpochSec {
            guard let site = use.site else {
                if use.daysAgo(nowEpochSec: nowEpochSec) <= recentDays { unsitedCount += 1 }
                continue
            }
            if use.takenAtSec > lastUseBySite[site]?.takenAtSec ?? .min { lastUseBySite[site] = use }
            if use.takenAtSec > mostRecentOverall?.takenAtSec ?? .min { mostRecentOverall = (site, use.takenAtSec) }
        }
        let historyState: InjectionSiteHistoryState
        if mostRecentOverall != nil {
            historyState = .known
        } else if unsitedCount > 0 {
            historyState = .unsitedRecent(count: unsitedCount)
        } else {
            historyState = .none
        }

        // Rank pool by (never used first, else oldest timestamp, else pool index).
        let indexed = pool.enumerated().map { idx, site -> (idx: Int, site: InjectionSite, lastUse: SiteUse?) in
            (idx, site, lastUseBySite[site])
        }
        let ordered = indexed.sorted { a, b in
            switch (a.lastUse?.takenAtSec, b.lastUse?.takenAtSec) {
            case (nil, nil): return a.idx < b.idx
            case (nil, .some): return true
            case (.some, nil): return false
            case (.some(let ea), .some(let eb)):
                if ea != eb { return ea < eb }
                return a.idx < b.idx
            }
        }

        var daysSinceMap: [InjectionSite: Int?] = [:]
        for item in indexed { daysSinceMap[item.site] = .some(item.lastUse?.daysAgo(nowEpochSec: nowEpochSec)) }

        let picked = ordered[0]
        let daysSince = picked.lastUse?.daysAgo(nowEpochSec: nowEpochSec)
        let cooldownOk: Bool? = historyState == .known ? (daysSince.map { $0 >= cooldownDays } ?? true) : nil
        let reason: String
        if let daysSince {
            reason = "Least-recently used (\(daysSince)d ago)"
        } else if let prev = mostRecentOverall {
            reason = "Next unused site (last: \(prev.site.label))"
        } else if case .unsitedRecent(let count) = historyState {
            reason = "Site history incomplete (\(count) recent without recorded site)"
        } else {
            reason = "First site in \(effectivePolicy == .abdomen4Quad && (allowedSites?.isEmpty ?? true) ? "4-quadrant abdomen" : "rotation") cycle"
        }

        return InjectionSiteRecommendation(
            recommendedSite: picked.site,
            lastUsedSite: mostRecentOverall?.site,
            daysSinceLastUsedAtSite: daysSince,
            isCooldownSatisfied: cooldownOk,
            reason: reason,
            candidateOrder: ordered.map(\.site),
            daysSinceBySite: daysSinceMap,
            historyState: historyState
        )
    }

    /// The same for doses. Pass every one there is. `zone` is for a dose that does not say which clock it was taken on.
    public static func rotationStatus(route: Route, policy: InjectionSitePolicy? = nil, allowedSites: [InjectionSite]? = nil,
                                      history: [DoseEvent], nowEpochSec: Int64, cooldownDays: Int = 7,
                                      zone: PkZone = .timeZone(.autoupdatingCurrent)) -> SiteRotationStatus {
        rotationStatus(route: route, policy: policy, allowedSites: allowedSites, uses: SiteUse.of(history, zone: zone),
                       nowEpochSec: nowEpochSec, cooldownDays: cooldownDays)
    }

    /// Full rotation ring status exposing `daysSinceBySite` for every site in the resolved pool.
    /// Returns a non-parenteral/empty status with `recommendedSite = nil` when rotation does not apply.
    public static func rotationStatus(route: Route, policy: InjectionSitePolicy? = nil, allowedSites: [InjectionSite]? = nil,
                                      uses: [SiteUse], nowEpochSec: Int64, cooldownDays: Int = 7) -> SiteRotationStatus {
        guard let rec = recommendNextSite(
            route: route, policy: policy, allowedSites: allowedSites, uses: uses, nowEpochSec: nowEpochSec, cooldownDays: cooldownDays)
        else {
            return SiteRotationStatus(
                recommendedSite: nil, lastUsedSite: nil, daysSinceBySite: [:],
                cooldownDays: cooldownDays, isCooldownSatisfied: nil, candidateOrder: [],
                reason: requiresRotation(route: route) ? "No eligible injection sites" : "Non-parenteral route",
                historyState: InjectionSiteHistoryState.none)
        }
        var stringMap: [String: Int?] = [:]
        for site in rec.candidateOrder {
            stringMap[site.rawValue] = rec.daysSinceBySite[site] ?? nil
        }
        return SiteRotationStatus(
            recommendedSite: rec.recommendedSite,
            lastUsedSite: rec.lastUsedSite,
            daysSinceBySite: stringMap,
            cooldownDays: cooldownDays,
            isCooldownSatisfied: rec.isCooldownSatisfied,
            candidateOrder: rec.candidateOrder,
            reason: rec.reason,
            historyState: rec.historyState
        )
    }
}
