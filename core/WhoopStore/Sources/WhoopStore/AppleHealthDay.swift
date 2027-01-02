import GRDB

/// THE rule for a watch's HRV (the owner, 24 Dec 2026). A watch measures SDNN and Goose scores with RMSSD. Neither converts to
/// the other, so an SDNN is never taken for HRV and never makes a Recovery. It keeps its own name.
///
/// The store itself holds a day of Apple Health to that, whoever writes it: an importer, either phone, or the copy of an older
/// store. Its SDNN is in `avgSdnn`, and `avgHrv` and `recovery` are empty. So a reader needs no rule of its own: in every daily
/// row `avgHrv` is an RMSSD and `avgSdnn` an SDNN.
///
/// Nobody but Goose ever put a Recovery on such a day, and it was worked out from the SDNN.
package enum AppleHealthDay {
    package static let source = "apple-health"

    /// Puts the days that are there right, and every one that is written from now on.
    static func keepSDNNApart(_ db: Database) throws {
        try db.execute(sql: """
            UPDATE dailyMetric SET avgSdnn = COALESCE(avgSdnn, avgHrv), avgHrv = NULL, recovery = NULL
            WHERE deviceId = '\(source)' AND (avgHrv IS NOT NULL OR recovery IS NOT NULL)
            """)
        for event in ["INSERT", "UPDATE"] {
            try db.execute(sql: """
                CREATE TRIGGER IF NOT EXISTS apple_health_sdnn_\(event.lowercased()) AFTER \(event) ON dailyMetric
                WHEN NEW.deviceId = '\(source)' AND (NEW.avgHrv IS NOT NULL OR NEW.recovery IS NOT NULL)
                BEGIN
                    UPDATE dailyMetric SET avgSdnn = COALESCE(NEW.avgSdnn, NEW.avgHrv), avgHrv = NULL, recovery = NULL
                    WHERE deviceId = NEW.deviceId AND day = NEW.day;
                END
                """)
        }
    }
}
