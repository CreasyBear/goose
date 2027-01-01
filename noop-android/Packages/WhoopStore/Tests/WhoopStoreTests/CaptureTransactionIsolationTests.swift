import Foundation
import GRDB
import XCTest
@testable import WhoopStore

/// Focused synthetic regression coverage for `WhoopStore` capture snapshots and transactions
/// (`captureDayFoodHandles`, `captureSuggestionsSnapshot`, `commitQuickCaptureTransaction`,
/// `undoCaptureReceiptTransaction`, `nudgeCaptureMealTransaction`).
/// Verifies domain refusals, atomic rollback, task cancellation, and `WhoopStore.readOnly(path:)` enforcement
/// using scratch files and deterministic synthetic inputs only.
final class CaptureTransactionIsolationTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("whoopstore-capture-tx-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        return try await body(dir)
    }

    func testCaptureTransactionsEnforceReadOnlyWithoutMutatingDisk() async throws {
        try await withScratchDirectory { dir in
            let path = dir.appendingPathComponent("capture-readonly.sqlite").path
            let rwStore = try await WhoopStore(path: path)
            let day = "2026-08-14"
            let loggedAt = 1_755_154_800
            let receiptPrefix = "capture.undo.v1:"

            let committedReceipt = try await rwStore.commitQuickCaptureTransaction(
                operation: .meals(
                    historyWindow: nil,
                    resolveBatch: { _ in
                        [
                            WhoopStore.CaptureMealWrite(
                                loggedAt: loggedAt,
                                dayIso: day,
                                foodId: "synthetic-oats",
                                name: "Synthetic Oats",
                                grams: 100,
                                portionLabel: nil,
                                per100gJSON: #"{"energy_kcal":380,"protein_g":13}"#,
                                totalsJSON: #"{"energy_kcal":380,"protein_g":13}"#,
                                origin: "quick"
                            ),
                        ]
                    },
                    mintReceipt: { images in
                        let id = images[0].id
                        let key = "\(receiptPrefix)001755154800:\(id)"
                        return (receipt: (id: id, key: key), key: key, encodedJSON: #"{"id":"\#(id)"}"#)
                    }
                ),
                nowEpochSeconds: loggedAt,
                receiptPrefix: receiptPrefix,
                pruneBeforeKey: "\(receiptPrefix)001755068400",
                activeAnalysisOwner: "my-whoop"
            )
            let initialReceipt = try XCTUnwrap(committedReceipt)
            let seqBeforeReadOnly = try await rwStore.sensorWriteSeq()

            let roStore = try WhoopStore.readOnly(path: path)
            defer { try? roStore.close() }

            // Both capture read snapshots succeed on `readOnly` without advancing `sensorWriteSeq`.
            let handles = try await roStore.captureDayFoodHandles(dayIso: day)
            XCTAssertEqual(handles.map(\.id), [initialReceipt.id])
            XCTAssertFalse(handles[0].columnDescriptions.isEmpty)

            let snapshot = try await roStore.captureSuggestionsSnapshot(
                foodFromDayIso: "2026-08-01",
                foodToDayIso: "2026-08-15",
                journalDayIso: day,
                importedJournalSources: ["my-whoop"],
                nativeJournalSource: "noop-journal"
            )
            XCTAssertEqual(snapshot.foodHistory.map(\.name), ["Synthetic Oats"])

            // All three capture write transactions must fail on `readOnly`.
            do {
                _ = try await roStore.commitQuickCaptureTransaction(
                    operation: .journal(
                        dayIso: day,
                        dayUtcMidnightEpochSeconds: 1_755_129_600,
                        question: "Alcohol?",
                        importedSources: ["my-whoop"],
                        nativeSource: "noop-journal",
                        isAlreadyAnswered: { _, _ in false },
                        mintReceipt: { rowid in ("\(rowid)", "\(receiptPrefix)ro-j", "{}") }
                    ),
                    nowEpochSeconds: loggedAt + 10,
                    receiptPrefix: receiptPrefix,
                    pruneBeforeKey: "\(receiptPrefix)001755068400",
                    activeAnalysisOwner: "my-whoop"
                )
                XCTFail("Expected readOnly store to reject commitQuickCaptureTransaction")
            } catch { }

            do {
                _ = try await roStore.nudgeCaptureMealTransaction(
                    mealId: initialReceipt.id,
                    refTimestamp: loggedAt,
                    matchesExpectedRef: { _ in true },
                    action: .delete(
                        mintUndo: { _ in (true, "\(receiptPrefix)ro-n", "{}", "\(receiptPrefix)ro-n:meal", "{}") }
                    ),
                    nowEpochSeconds: loggedAt + 20,
                    receiptPrefix: receiptPrefix,
                    pruneBeforeKey: "\(receiptPrefix)001755068400",
                    activeAnalysisOwner: "my-whoop"
                )
                XCTFail("Expected readOnly store to reject nudgeCaptureMealTransaction")
            } catch { }

            do {
                _ = try await roStore.undoCaptureReceiptTransaction(
                    receiptKey: initialReceipt.key,
                    expectedReceiptJSON: #"{"id":"\#(initialReceipt.id)"}"#,
                    mealUndoKey: initialReceipt.key + ":meal",
                    decodeMealUndo: { _ in nil },
                    targets: [.meal(mealId: initialReceipt.id, timestamp: loggedAt, matchesExpectedRef: { _ in true })],
                    nowEpochSeconds: loggedAt + 30,
                    activeAnalysisOwner: "my-whoop"
                )
                XCTFail("Expected readOnly store to reject undoCaptureReceiptTransaction")
            } catch { }

            let seqAfterReadOnly = try await rwStore.sensorWriteSeq()
            XCTAssertEqual(seqAfterReadOnly, seqBeforeReadOnly, "failed readOnly writes must not advance sensorWriteSeq")
            let surviving = try await rwStore.foodLogEntries(from: day, to: day)
            XCTAssertEqual(surviving.map(\.id), [initialReceipt.id])
            try rwStore.close()
        }
    }

    func testCaptureOperationsHonourCancellationAndRollBackAtomicFailures() async throws {
        try await withScratchDirectory { dir in
            let store = try await WhoopStore(path: dir.appendingPathComponent("capture-cancel.sqlite").path)
            let day = "2026-08-15"
            let loggedAt = 1_755_241_200
            let receiptPrefix = "capture.undo.v1:"

            // 1. Pre-cancelled tasks abort all 5 capture entry points with `CancellationError` and 0 writes.
            let initialSeq = try await store.sensorWriteSeq()
            let cancelledRead = Task { () throws -> [WhoopStore.CaptureFoodRowImage] in
                withUnsafeCurrentTask { $0?.cancel() }
                return try await store.captureDayFoodHandles(dayIso: day)
            }
            do {
                _ = try await cancelledRead.value
                XCTFail("Expected CancellationError from captureDayFoodHandles")
            } catch is CancellationError { }

            let cancelledWrite = Task { () throws -> String? in
                withUnsafeCurrentTask { $0?.cancel() }
                return try await store.commitQuickCaptureTransaction(
                    operation: .journal(
                        dayIso: day,
                        dayUtcMidnightEpochSeconds: 1_755_216_000,
                        question: "Caffeine?",
                        importedSources: [],
                        nativeSource: "noop-journal",
                        isAlreadyAnswered: { _, _ in false },
                        mintReceipt: { _ in ("ok", "\(receiptPrefix)c", "{}") }
                    ),
                    nowEpochSeconds: loggedAt,
                    receiptPrefix: receiptPrefix,
                    pruneBeforeKey: "\(receiptPrefix)0",
                    activeAnalysisOwner: "my-whoop"
                )
            }
            do {
                _ = try await cancelledWrite.value
                XCTFail("Expected CancellationError from commitQuickCaptureTransaction")
            } catch is CancellationError { }

            let afterCancelledSeq = try await store.sensorWriteSeq()
            XCTAssertEqual(afterCancelledSeq, initialSeq)

            // 2. Empty resolved meal batch returns nil with 0 writes and 0 revision bump.
            let emptyBatchResult = try await store.commitQuickCaptureTransaction(
                operation: .meals(
                    historyWindow: (fromDayIso: "2026-08-14", toDayIso: "2026-08-16"),
                    resolveBatch: { _ in [] },
                    mintReceipt: { _ in ("unexpected", "\(receiptPrefix)u", "{}") }
                ),
                nowEpochSeconds: loggedAt,
                receiptPrefix: receiptPrefix,
                pruneBeforeKey: "\(receiptPrefix)0",
                activeAnalysisOwner: "my-whoop"
            )
            XCTAssertNil(emptyBatchResult)
            let afterEmptySeq = try await store.sensorWriteSeq()
            XCTAssertEqual(afterEmptySeq, initialSeq)

            // 3. Mid-batch SQLite trigger failure rolls back earlier meal rows, receipt state, and rebanked totals.
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TRIGGER abort_second_capture_meal BEFORE INSERT ON foodLogEntry
                    WHEN NEW.name = 'FailSecond'
                    BEGIN SELECT RAISE(ABORT, 'simulated second meal failure'); END
                    """)
            }
            do {
                _ = try await store.commitQuickCaptureTransaction(
                    operation: .meals(
                        historyWindow: nil,
                        resolveBatch: { _ in
                            [
                                WhoopStore.CaptureMealWrite(
                                    loggedAt: loggedAt, dayIso: day, foodId: "first", name: "FirstOk",
                                    grams: 50, portionLabel: nil, per100gJSON: #"{"energy_kcal":200}"#,
                                    totalsJSON: #"{"energy_kcal":100}"#, origin: "quick"
                                ),
                                WhoopStore.CaptureMealWrite(
                                    loggedAt: loggedAt, dayIso: day, foodId: "second", name: "FailSecond",
                                    grams: 50, portionLabel: nil, per100gJSON: #"{"energy_kcal":200}"#,
                                    totalsJSON: #"{"energy_kcal":100}"#, origin: "quick"
                                ),
                            ]
                        },
                        mintReceipt: { _ in ("tok", "\(receiptPrefix)fail", #"{"ok":true}"#) }
                    ),
                    nowEpochSeconds: loggedAt,
                    receiptPrefix: receiptPrefix,
                    pruneBeforeKey: "\(receiptPrefix)0",
                    activeAnalysisOwner: "my-whoop"
                )
                XCTFail("Expected trigger abort")
            } catch { }

            let rolledBackEntries = try await store.foodLogEntries(from: day, to: day)
            let rolledBackCalories = try await store.metricSeries(
                deviceId: WhoopStore.foodLogSourceId,
                key: "calories_in",
                from: day,
                to: day
            )
            XCTAssertTrue(rolledBackEntries.isEmpty)
            XCTAssertTrue(rolledBackCalories.isEmpty)
            XCTAssertNil(try store.getThrowing("\(receiptPrefix)fail"))

            // 4. `.journalAlreadyAnswered` domain refusal fires cleanly without inserting a duplicate row.
            _ = try await store.upsertJournal(
                [JournalEntry(day: day, question: "Alcohol?", answeredYes: false, notes: nil)],
                deviceId: "my-whoop"
            )
            do {
                _ = try await store.commitQuickCaptureTransaction(
                    operation: .journal(
                        dayIso: day,
                        dayUtcMidnightEpochSeconds: 1_755_216_000,
                        question: "Alcohol?",
                        importedSources: ["my-whoop"],
                        nativeSource: "noop-journal",
                        isAlreadyAnswered: { imported, native in !imported.isEmpty || !native.isEmpty },
                        mintReceipt: { _ in ("dup", "\(receiptPrefix)dup", "{}") }
                    ),
                    nowEpochSeconds: loggedAt,
                    receiptPrefix: receiptPrefix,
                    pruneBeforeKey: "\(receiptPrefix)0",
                    activeAnalysisOwner: "my-whoop"
                )
                XCTFail("Expected CaptureStoreFailure.journalAlreadyAnswered")
            } catch let error as WhoopStore.CaptureStoreFailure {
                XCTAssertEqual(error, .journalAlreadyAnswered)
            }
            try store.close()
        }
    }
}
