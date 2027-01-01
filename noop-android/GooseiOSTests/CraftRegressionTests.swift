import Foundation
import GooseAppState
import GooseBiohack
import os
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

@MainActor
struct CraftRegressionTests {
    private func tempDir(_ tag: String) throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-craft-wave1-\(tag)-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    // MARK: - GooseBloodworkVault Validation & Sanitization

    @Test func bloodworkVaultAcceptsValidPDFAndProtectsFile() throws {
        let root = try tempDir("pdf-valid")
        defer { try? FileManager.default.removeItem(at: root) }
        let src = root.appendingPathComponent("Lab Results 2026.pdf")
        try Data("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF".utf8).write(to: src)
        let vaultDir = root.appendingPathComponent("vault", isDirectory: true)
        try FileManager.default.createDirectory(at: vaultDir, withIntermediateDirectories: true)

        let saved = try GooseBloodworkVault.save(src, into: vaultDir)
        #expect(saved.lastPathComponent == "Lab Results 2026.pdf")
        #expect(FileManager.default.fileExists(atPath: saved.path))

        let values = try saved.resourceValues(forKeys: [.isExcludedFromBackupKey, .fileProtectionKey])
        #expect(values.isExcludedFromBackup == true)
        #expect(values.fileProtection == .complete || values.fileProtection == .completeUntilFirstUserAuthentication)
    }

    @Test func bloodworkVaultRejectsNonPDFAndEmptyFiles() throws {
        let root = try tempDir("pdf-invalid")
        defer { try? FileManager.default.removeItem(at: root) }
        let vaultDir = root.appendingPathComponent("vault", isDirectory: true)
        try FileManager.default.createDirectory(at: vaultDir, withIntermediateDirectories: true)

        let nonPdf = root.appendingPathComponent("malicious.pdf")
        try Data("<html>not a pdf</html>".utf8).write(to: nonPdf)
        #expect(throws: GooseBloodworkVault.ValidationError.invalidPDF) {
            try GooseBloodworkVault.save(nonPdf, into: vaultDir)
        }

        let empty = root.appendingPathComponent("empty.pdf")
        try Data().write(to: empty)
        #expect(throws: GooseBloodworkVault.ValidationError.emptyFile) {
            try GooseBloodworkVault.save(empty, into: vaultDir)
        }
        #expect((try FileManager.default.contentsOfDirectory(atPath: vaultDir.path)).isEmpty)
    }

    @Test func bloodworkVaultRejectsOversizedFile() throws {
        let root = try tempDir("pdf-oversize")
        defer { try? FileManager.default.removeItem(at: root) }
        let vaultDir = root.appendingPathComponent("vault", isDirectory: true)
        try FileManager.default.createDirectory(at: vaultDir, withIntermediateDirectories: true)

        let large = root.appendingPathComponent("huge.pdf")
        FileManager.default.createFile(atPath: large.path, contents: Data("%PDF-1.7\n".utf8))
        let handle = try FileHandle(forWritingTo: large)
        try handle.truncate(atOffset: UInt64(GooseBloodworkVault.maxReportBytes) + 1)
        try handle.close()

        #expect(throws: GooseBloodworkVault.ValidationError.fileTooLarge) {
            try GooseBloodworkVault.save(large, into: vaultDir)
        }
    }

    @Test func bloodworkVaultSanitizesDotAndWeirdFilenames() throws {
        let root = try tempDir("pdf-sanitize")
        defer { try? FileManager.default.removeItem(at: root) }
        let vaultDir = root.appendingPathComponent("vault", isDirectory: true)
        try FileManager.default.createDirectory(at: vaultDir, withIntermediateDirectories: true)

        for weird in [".pdf", "..pdf", "...pdf", "   .pdf"] {
            let src = root.appendingPathComponent(weird)
            try Data("%PDF-1.4\n%%EOF".utf8).write(to: src)
            let saved = try GooseBloodworkVault.save(src, into: vaultDir)
            #expect(!saved.lastPathComponent.hasPrefix("."))
            #expect(saved.lastPathComponent.hasPrefix("Bloodwork Report"))
            #expect(saved.pathExtension == "pdf")
        }

        let leadingDot = root.appendingPathComponent(".secret-panel.pdf")
        try Data("%PDF-1.4\n%%EOF".utf8).write(to: leadingDot)
        let savedHidden = try GooseBloodworkVault.save(leadingDot, into: vaultDir)
        #expect(savedHidden.lastPathComponent == "secret-panel.pdf")
    }

    // MARK: - Vault Export Security & Stale Cleanup

    @Test func exportVaultStagesProtectedFileOutsideDocumentsAndCleansStale() async throws {
        let root = try tempDir("vault-export")
        defer { try? FileManager.default.removeItem(at: root) }
        let corePath = root.appendingPathComponent("whoop.sqlite").path
        let biohackPath = root.appendingPathComponent("biohack.sqlite").path
        let whoop = try await WhoopStore(path: corePath)
        let biohack = try SqliteBiohackStore(path: biohackPath, zone: .utc, clock: { 1_795_000_000 })
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { whoop },
            openBiohack: { biohack },
            offloadLedger: GooseOffloadLedger(file: { root.appendingPathComponent("ledger.json") })
        )
        let exportDir = try GooseStoreCoordinator.vaultExportDirectory()
        let stale = exportDir.appendingPathComponent("goose-vault-1000.json")
        try Data("{}".utf8).write(to: stale)

        let result = try await coordinator.exportVault()
        #expect(result.fileName.hasPrefix("goose-vault-"))
        #expect(!FileManager.default.fileExists(atPath: stale.path))

        let exported = exportDir.appendingPathComponent(result.fileName)
        #expect(FileManager.default.fileExists(atPath: exported.path))
        let docs = try FileManager.default.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: false)
        #expect(!FileManager.default.fileExists(atPath: docs.appendingPathComponent(result.fileName).path))

        let values = try exported.resourceValues(forKeys: [.isExcludedFromBackupKey, .fileProtectionKey])
        #expect(values.isExcludedFromBackup == true)
        #expect(values.fileProtection == .complete || values.fileProtection == .completeUntilFirstUserAuthentication)
        try? FileManager.default.removeItem(at: exported)
    }

    // MARK: - HealthKit Timeout Cancellation & Store Handle Reentrancy

    @Test func withBoundedTimeoutCallsStopImmediatelyOnTaskCancellation() async throws {
        final class Flag: @unchecked Sendable {
            private let lock = NSLock()
            var stopped = false
            func markStopped() { lock.withLock { stopped = true } }
            func isStopped() -> Bool { lock.withLock { stopped } }
        }
        let flag = Flag()
        let task = Task<Int, Error> { @MainActor in
            try await withBoundedTimeout(.seconds(25)) { _ in
                return { flag.markStopped() }
            }
        }
        try await Task.sleep(for: .milliseconds(30))
        task.cancel()
        do {
            _ = try await task.value
            Issue.record("Expected CancellationError")
        } catch is CancellationError {
            // Expected
        }
        #expect(flag.isStopped())
    }

    @Test func whoopStoreHandleSerializesConcurrentQuiesceForRestore() async throws {
        let root = try tempDir("store-handle")
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try await WhoopStore(path: root.appendingPathComponent("whoop.sqlite").path)
        let counter = OSAllocatedUnfairLock(initialState: 0)
        let handle = GooseWhoopStoreHandle(
            checkpoint: { _ in
                counter.withLock { $0 += 1 }
                try await Task.sleep(for: .milliseconds(50))
            },
            closeRegistry: { _ in },
            open: { store }
        )
        _ = try await handle.store()

        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask { try await handle.quiesceForRestore() }
            group.addTask { try await handle.quiesceForRestore() }
            try await group.waitForAll()
        }
        #expect(counter.withLock { $0 } == 1)
    }

    // MARK: - TrendsScreen Index Reset on Selected Day Change

    @Test func trendsScreenResetsSelectedIndexWhenSelectedDayChanges() async throws {
        let suite = "goose.tests.trends.reset.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let model = SamplePerson.model(defaults: defaults)
        await model.start()
        await model.settle()

        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        defer { window.isHidden = true }

        var observed: [Int?] = []
        let host = UIHostingController(
            rootView: NavigationStack {
                TrendsScreen(initialIndex: 3, onIndexChanged: { observed.append($0) })
            }
            .environment(model)
            .environment(\.gooseTheme, model.theme)
        )
        window.rootViewController = host
        window.isHidden = false
        host.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(50))
        #expect(observed.isEmpty)

        model.selectDay(model.today.plusDays(-1))
        await model.settle()
        host.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(50))

        #expect(observed == [nil])
    }
}
