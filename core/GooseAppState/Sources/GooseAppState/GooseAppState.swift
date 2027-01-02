import GooseBiohack

/// Module anchor for the Goose screen-snapshot layer.
public enum GooseAppState: Sendable {
    /// Store schema the snapshots are built against.
    public static let biohackSchemaVersion: Int32 = GooseBiohack.schemaVersion
}
