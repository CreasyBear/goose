import Foundation
import enum GooseScreenInterfaces.GooseLaunchDestination

/// Small, Codable glance snapshot shared between the iOS app and its widget/Live-Activity extension
/// via an App Group. The glance never opens SQLite. Dose actions have their own locked journal path.
public struct WidgetSnapshot: Codable, Equatable, Sendable {
    public var recovery: Int?    // Charge (0–100)
    public var bpm: Int?
    public private(set) var hrSamples: [UInt8]?
    public static let maxSamples = 48
    public static let maxBytes = 1_024
    public var batteryPct: Int?
    public var bonded: Bool
    public var updated: Date
    // Richer glance fields (#446). All OPTIONAL with nil defaults so a snapshot written by an OLDER app
    // build (which never encoded these keys) still decodes — Codable fills a missing optional with nil.
    public var effort: Int?      // Effort / strain on NOOP's 0–100 axis (ring fill is always this / 100)
    public var rest: Int?        // Rest (sleep_performance) score, 0–100
    public var hrv: Int?         // HRV (ms), whole-number for the glance
    public var restingHr: Int?   // Resting heart rate (bpm)
    // #313 Effort scale for the glance. Pre-formatted at publish time because the widget extension
    // cannot read the app's plain UserDefaults `effort.scale` key (it lives outside the App Group).
    // When nil (older snapshot), the widget falls back to whole-number `effort` on the 0–100 axis.
    public var effortDisplay: String?
    /// True when `effortDisplay` is on WHOOP's 0–21 axis; false/nil means 0–100. Accessibility only.
    public var effortWhoop: Bool?

    public init(recovery: Int?, bpm: Int?, batteryPct: Int?, bonded: Bool, updated: Date,
                effort: Int? = nil, rest: Int? = nil, hrv: Int? = nil, restingHr: Int? = nil,
                effortDisplay: String? = nil, effortWhoop: Bool? = nil, hrSamples: [UInt8]? = nil) {
        self.hrSamples = hrSamples.map { Array($0.suffix(Self.maxSamples)) }
        self.recovery = recovery
        self.bpm = bpm
        self.batteryPct = batteryPct
        self.bonded = bonded
        self.updated = updated
        self.effort = effort
        self.rest = rest
        self.hrv = hrv
        self.restingHr = restingHr
        self.effortDisplay = effortDisplay
        self.effortWhoop = effortWhoop
    }

    /// App Group suite the app and widget both use. Injected from the `APP_GROUP_ID` build setting
    /// (see GooseiOS.yml) via the `AppGroupIdentifier` Info.plist key, so the value lives in exactly
    /// one place rather than being duplicated here. Must match the `com.apple.security.application-groups`
    /// entitlement on both targets (which also reads `$(APP_GROUP_ID)`). If the entitlement is missing on
    /// either side, `UserDefaults(suiteName:)` returns nil and every consumer (PendingIntents,
    /// WidgetSnapshot.publish, Live Activity) silently no-ops — see `assertGroupProvisioned` for the
    /// debug-time canary. The fallback is the canonical upstream group and only applies if the Info.plist
    /// key is somehow absent (each process reads its OWN bundle, so the app and the widget extension
    /// each carry the key in their generated Info.plist).
    public static let canonicalAppGroup = "group.io.github.creasybear.goose"

    public static let suiteName: String = {
        let bundle = Bundle.main
        let provision = bundle.url(forResource: "embedded", withExtension: "mobileprovision")
            .flatMap { try? Data(contentsOf: $0) }
        return resolveSuiteName(infoDictionary: bundle.infoDictionary ?? [:], mobileProvision: provision)
    }()
    public static let storageKey = "goose.widget.snapshot"

    /// Extract the signed `com.apple.security.application-groups` identifiers from a bundle's `embedded.mobileprovision`
    /// CMS envelope. Pure Foundation so both `GooseiOS` and `GooseiOSWidgets` evaluate their own bundle on device without
    /// relying on `ALTAppGroups` in `Info.plist`.
    public static func provisionedAppGroups(from mobileProvision: Data?) -> [String] {
        guard let mobileProvision else { return [] }
        guard let start = mobileProvision.range(of: Data("<?xml".utf8))
                ?? mobileProvision.range(of: Data("<plist".utf8)),
              let end = mobileProvision.range(of: Data("</plist>".utf8), in: start.lowerBound..<mobileProvision.endIndex),
              let plist = try? PropertyListSerialization.propertyList(
                  from: mobileProvision.subdata(in: start.lowerBound..<end.upperBound),
                  options: [],
                  format: nil
              ) as? [String: Any],
              let entitlements = plist["Entitlements"] as? [String: Any],
              let rawGroups = entitlements["com.apple.security.application-groups"] as? [Any]
        else { return [] }
        return normalizedAppGroups(rawGroups)
    }

    /// Resolve the App Group the current signature actually grants.
    ///
    /// Priority order:
    /// 1. Granted group from `embedded.mobileprovision` (`com.apple.security.application-groups`), preferring a
    ///    team-suffixed match (`<base>.<team>`) over an unsuffixed base group, preserving exact signed case.
    /// 2. `ALTAppGroups` in `Info.plist` (legacy AltStore / older SideStore builds).
    /// 3. Configured `AppGroupIdentifier` in `Info.plist`, else `canonicalAppGroup`.
    public static func resolveSuiteName(
        infoDictionary: [String: Any],
        mobileProvision: Data? = nil
    ) -> String {
        let configured = (infoDictionary["AppGroupIdentifier"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let base = (configured?.isEmpty == false ? configured : nil) ?? canonicalAppGroup

        let provisioned = provisionedAppGroups(from: mobileProvision)
        if let selected = selectAppGroup(from: provisioned, matchingBase: base) {
            return selected
        }

        let altGroups = normalizedAppGroups(infoDictionary["ALTAppGroups"] as? [Any] ?? [])
        if let selected = selectAppGroup(from: altGroups, matchingBase: base) {
            return selected
        }

        if let configured, !configured.isEmpty {
            return configured
        }
        return canonicalAppGroup
    }

    private static func normalizedAppGroups(_ raw: [Any]) -> [String] {
        raw.compactMap { $0 as? String }
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { $0.hasPrefix("group.") && $0.count > "group.".count }
    }

    private static func selectAppGroup(from groups: [String], matchingBase base: String) -> String? {
        guard !groups.isEmpty else { return nil }
        let lowerBase = base.lowercased()
        let suffixedPrefix = lowerBase + "."
        if let teamSuffixed = groups.first(where: {
            let lower = $0.lowercased()
            return lower.hasPrefix(suffixedPrefix) && lower.count > suffixedPrefix.count
        }) {
            return teamSuffixed
        }
        if let exact = groups.first(where: { $0.caseInsensitiveCompare(base) == .orderedSame }) {
            return exact
        }
        if groups.count == 1, let only = groups.first {
            return only
        }
        if let gooseNamed = groups.first(where: {
            let lower = $0.lowercased()
            return lower.hasSuffix(".goose") || lower.contains(".goose.")
        }) {
            return gooseNamed
        }
        return nil
    }

    /// Debug-only canary: trips on the first run after a misprovisioning so the silent no-op gets
    /// caught immediately rather than masquerading as "widget shows nothing yet." Release builds do
    /// nothing — App Store apps can't crash on a missing entitlement.
    public static func assertGroupProvisioned() {
        #if DEBUG
        assert(sharedContainer() != nil,
               "App Group '\(suiteName)' not provisioned on this target — check the entitlement.")
        #endif
    }

    /// Where `goose_biohack.sqlite` lives: the App Group container when this signature grants it, else the
    /// app's own Application Support directory (widgets then show "Open Goose to finish setup"). Never nil,
    /// never a crash, so a free Apple ID without the App Group still runs BLE, PK and Food.
    /// Created if missing (Application Support does not exist on a fresh install); a failed create is left for the
    /// store open to report rather than crashing here.
    #if DEBUG
    public static func uiTestStoreDirectory(
        arguments: [String] = CommandLine.arguments,
        environment: [String: String] = ProcessInfo.processInfo.environment
    ) -> URL? {
        if let index = arguments.firstIndex(of: "-GOOSE_STORE_DIR"),
           arguments.indices.contains(index + 1) {
            let raw = arguments[index + 1].trimmingCharacters(in: .whitespacesAndNewlines)
            if !raw.isEmpty { return URL(fileURLWithPath: raw, isDirectory: true) }
        }
        if let raw = environment["GOOSE_STORE_DIR"]?.trimmingCharacters(in: .whitespacesAndNewlines),
           !raw.isEmpty {
            return URL(fileURLWithPath: raw, isDirectory: true)
        }
        return nil
    }
    #endif

    /// The app's private Application Support directory, which never moves across App Group or signing changes.
    public static func privateStoreDirectory(fileManager: FileManager = .default) -> URL {
        fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    }

    public static func storeDirectory(fileManager: FileManager = .default) -> URL {
        #if DEBUG
        if let overrideDir = uiTestStoreDirectory() {
            try? fileManager.createDirectory(at: overrideDir, withIntermediateDirectories: true)
            return overrideDir
        }
        #endif
        let dir = sharedContainer(fileManager: fileManager)
            ?? privateStoreDirectory(fileManager: fileManager)
        try? fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// `goose_biohack.sqlite`: one file in `storeDirectory()`, opened by the app and by the widget's intents.
    public static let biohackFileName = "goose_biohack.sqlite"

    /// No schedule, slot, dose id or compound is a navigation parameter.
    static let todayURL = URL(string: GooseLaunchDestination.today.rawValue)
    static let dosesURL = URL(string: GooseLaunchDestination.journalDoses.rawValue)

    /// The App Group container only, never the private fallback: the widget process must not open an empty store of its
    /// own, so without the container its actions fail closed.
    public static func sharedContainer(
        suiteName: String = Self.suiteName,
        fileManager: FileManager = .default
    ) -> URL? {
        fileManager.containerURL(forSecurityApplicationGroupIdentifier: suiteName)
    }

    /// The App Group defaults when the App Group container is actually granted, else `.standard`.
    /// On iOS `UserDefaults(suiteName:)` can return a non-nil unbacked instance even when the App Group entitlement is
    /// missing, dropping settings and consent on reboot; gating on `containerURL != nil` prevents unbacked suite writes.
    public static func sharedDefaults(
        suiteName: String = Self.suiteName,
        containerURL: (String) -> URL? = { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: $0) },
        makeSuiteDefaults: (String) -> UserDefaults? = { UserDefaults(suiteName: $0) },
        standard: UserDefaults = .standard
    ) -> UserDefaults {
        guard containerURL(suiteName) != nil, let defaults = makeSuiteDefaults(suiteName) else {
            return standard
        }
        return defaults
    }

    public static var placeholder: WidgetSnapshot {
        // Gallery / pre-publish stand-in: realistic Charge · Effort · Rest on the 0–100 axis so the
        // three-ring Home Screen layouts (and the large grid) preview with filled arcs, not dashes.
        WidgetSnapshot(recovery: 72, bpm: 58, batteryPct: 84, bonded: true, updated: Date(),
                       effort: 38, rest: 81, hrv: 64, restingHr: 52,
                       effortDisplay: "38", effortWhoop: false)
    }

    /// Honest runtime state when the app has not published a readable snapshot yet. Unlike
    /// `placeholder`, this is user-visible and must never imply that sample data is real.
    static var unavailable: WidgetSnapshot {
        WidgetSnapshot(recovery: nil, bpm: nil, batteryPct: nil, bonded: false, updated: .distantPast)
    }

    /// Read the last-published snapshot from the shared suite, if any.
    public static func load() -> WidgetSnapshot? {
        guard let prefs = GooseDosePrefs.group, prefs.externalGeneration != nil, let data = prefs.defaults.data(forKey: storageKey) else { return nil }
        return decode(data)
    }

    static func decode(_ data: Data) -> WidgetSnapshot? {
        guard data.count <= maxBytes, let value = try? JSONDecoder().decode(Self.self, from: data),
              (value.hrSamples?.count ?? 0) <= maxSamples else { return nil }
        return value
    }

    var payload: Data? {
        guard let data = try? JSONEncoder().encode(self), data.count <= Self.maxBytes,
              (hrSamples?.count ?? 0) <= Self.maxSamples else { return nil }
        return data
    }


    /// Persist this snapshot into the shared suite. A missing App Group (free Apple ID, extension removed)
    /// is a silent no-op, never a crash.
    public func save() {
        guard let prefs = GooseDosePrefs.group, prefs.externalGeneration != nil, let data = payload else { return }
        prefs.defaults.set(data, forKey: WidgetSnapshot.storageKey)
    }

    /// Whether publishing `next` would change anything the widget actually renders. `updated` is
    /// deliberately excluded: no widget family displays it, and treating a fresh timestamp as content
    /// would defeat deduplication because every otherwise-identical build creates a new date.
    ///
    /// Shared by the full score publish and the live-only fast path so a redundant foreground, repository,
    /// battery, or connection signal does not rewrite App-Group defaults and ask WidgetKit to rebuild an
    /// identical timeline. nil means the app has never published, so the first snapshot always writes.
    static func renderedContentChanged(from previous: WidgetSnapshot?, to next: WidgetSnapshot) -> Bool {
        guard let previous else { return true }
        return previous.recovery != next.recovery
            || previous.bpm != next.bpm
            || previous.hrSamples != next.hrSamples
            || previous.batteryPct != next.batteryPct
            || previous.bonded != next.bonded
            || previous.effort != next.effort
            || previous.rest != next.rest
            || previous.hrv != next.hrv
            || previous.restingHr != next.restingHr
            || previous.effortDisplay != next.effortDisplay
            || previous.effortWhoop != next.effortWhoop
    }

    /// A live-only update may reuse score fields only within the same local calendar day. At rollover,
    /// the full publisher must resolve `Repository.widgetAnchor` again so yesterday's Charge/Rest cannot
    /// be carried forward indefinitely by a stream of HR updates. Calendar is injectable for deterministic
    /// tests; production uses the user's current calendar and time zone.
    static func liveUpdateRequiresFullBuild(previous: WidgetSnapshot?, now: Date,
                                            calendar: Calendar = .current) -> Bool {
        guard let previous else { return true }
        return !calendar.isDate(previous.updated, inSameDayAs: now)
    }
}
