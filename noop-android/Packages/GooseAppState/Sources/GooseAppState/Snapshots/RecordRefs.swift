@_exported import StrandCore

/// Identifies a record in its owning namespace independently of its display label.
package struct RecordRef: Hashable, Sendable, Codable {
    package let kind: String
    package let ownerId: String
    package let recordId: String
    package let timestamp: Int

    package init(kind: String, ownerId: String, recordId: String, timestamp: Int) {
        self.kind = kind
        self.ownerId = ownerId
        self.recordId = recordId
        self.timestamp = timestamp
    }
}
