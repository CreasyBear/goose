public enum OriginKind: String, Codable, Hashable, Sendable {
    case physicalStrap
    case computedFromStrap
    case healthImport
    case manual
}

public struct DeviceOrigin: Hashable, Sendable, Codable {
    public let rawId: String
    public let baseDeviceId: String
    public let kind: OriginKind

    private static let computedSuffix = DeviceRegistryStore.computedSuffix
    private static let healthImportIds: Set<String> = [
        "apple-health", "health-connect", "health-import", "oura-api", "oura-import",
        "fitbit-import", "garmin-import", "xiaomi-band", "activity-file", "nutrition-csv",
    ]
    private static let physicalPrefixes = Set(DeviceBrandCatalog.all.map { $0.idPrefix + "-" })
        .union([WhoopSerialIdentity.idPrefix + "-", "polar-"])

    /// Classifies the owner namespace, not the provenance of individual samples. Legacy WHOOP
    /// CSV imports can share the physical `my-whoop` owner. Unknown owners are not assumed physical.
    public static func classify(_ deviceId: String) -> DeviceOrigin {
        if deviceId.hasSuffix(computedSuffix) {
            return DeviceOrigin(rawId: deviceId, baseDeviceId: physicalId(from: deviceId), kind: .computedFromStrap)
        }
        let kind: OriginKind
        if healthImportIds.contains(deviceId) {
            kind = .healthImport
        } else if deviceId == WhoopRowFold.canonicalId || physicalPrefixes.contains(where: { deviceId.hasPrefix($0) }) {
            kind = .physicalStrap
        } else {
            kind = .manual
        }
        return DeviceOrigin(rawId: deviceId, baseDeviceId: deviceId, kind: kind)
    }

    public static func computedId(for physicalId: String) -> String {
        physicalId.hasSuffix(computedSuffix) ? physicalId : physicalId + computedSuffix
    }

    public static func physicalId(from deviceId: String) -> String {
        deviceId.hasSuffix(computedSuffix) ? String(deviceId.dropLast(computedSuffix.count)) : deviceId
    }
}
