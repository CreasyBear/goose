import GRDB
import WhoopProtocol
@testable import WhoopStore

extension WhoopStore {
    @discardableResult
    func insert(_ streams: Streams, deviceId: String) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try await insert(streams, deviceId: deviceId, clock: .strapClockRaw)
    }

    @discardableResult
    func insert(_ streams: Streams, deviceId: String, v18AuxRetentionRows: Int,
                v18AuxPruneEveryRows: Int,
                ppgWaveformRetentionRows: Int = WhoopStore.ppgWaveformRetentionRows,
                ppgWaveformPruneEveryRows: Int = WhoopStore.ppgWaveformPruneEveryRows,
                ecgWaveformRetentionRows: Int = WhoopStore.ecgWaveformRetentionRows,
                ecgWaveformPruneEveryRows: Int = WhoopStore.ecgWaveformPruneEveryRows) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try await insert(streams, deviceId: deviceId, clock: .strapClockRaw,
                         v18AuxRetentionRows: v18AuxRetentionRows,
                         v18AuxPruneEveryRows: v18AuxPruneEveryRows,
                         ppgWaveformRetentionRows: ppgWaveformRetentionRows,
                         ppgWaveformPruneEveryRows: ppgWaveformPruneEveryRows,
                         ecgWaveformRetentionRows: ecgWaveformRetentionRows,
                         ecgWaveformPruneEveryRows: ecgWaveformPruneEveryRows)
    }

    func insertLegacyRrWithoutOrdForTest(deviceId: String, ts: Int, rrMs: Int) async throws {
        try await registryWriter.write { db in
            try db.execute(sql: """
                INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ord) VALUES (?, ?, ?, 0, NULL)
                ON CONFLICT(deviceId, ts, rrMs, seq) DO NOTHING
                """, arguments: [deviceId, ts, rrMs])
        }
    }
}
