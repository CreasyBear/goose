import Foundation
import StrandCore
import WhoopStore

/// The plain Swift side of every Android entry point: no JNI types, so it runs and is tested on any platform.
/// The JNI functions in JNIExports.swift only convert arguments and call these.
package enum Bridge {
    /// How many main-actor jobs `scheduleMainActorProbe` has seen run after startup.
    package static var mainActorProbeRuns: Int32 {
        probeLock.lock(); defer { probeLock.unlock() }
        return probeRuns
    }

    /// Queues one job on the main actor; when it runs it counts itself in `mainActorProbeRuns`.
    package static func scheduleMainActorProbe() {
        Task { @MainActor in
            probeLock.withLock {
                probeRuns += 1
                probeOnMainThread = Thread.isMainThread
            }
        }
    }

    /// Whether the last probe job ran on the process main thread.
    static var mainActorProbeOnMainThread: Bool {
        probeLock.lock(); defer { probeLock.unlock() }
        return probeOnMainThread
    }

    nonisolated(unsafe) private static var probeOnMainThread = false
    private static let probeLock = NSLock()
    nonisolated(unsafe) private static var probeRuns: Int32 = 0

    /// The analysis recipe this build of the core scores with (`AnalysisRecipe.currentVersion`).
    package static func recipeVersion() -> Int32 {
        Int32(AnalysisRecipe.currentVersion)
    }

    /// Opens, creating and migrating as needed, the store at `path`, and returns how many migrations it has
    /// applied in total; a negative value when it cannot be opened. Blocks the calling thread, which on
    /// Android is a background thread the caller chose.
    package static func openStore(path: String) -> Int64 {
        final class Box: @unchecked Sendable { var value: Int64 = -1 }
        let box = Box()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            do {
                let store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
                box.value = Int64(try await store.appliedMigrationCount())
            } catch {
                box.value = -2
            }
            done.signal()
        }
        done.wait()
        return box.value
    }

    // MARK: - Reads for the screens (CoreRead)
    // A missing reader returns nil. A thrown store read returns `{"error":"readFailed"}`.

    static func readDay(_ day: String) -> String? {
        blocking { reader in
            guard let row = try await CoreRead.dayChecked(day, reader: reader) else { return "null" }
            // A present Day encodes as an object. CoreRead.json also returns "null" on encoding failure.
            let reply = CoreRead.json(row)
            return reply == "null" ? CoreScoreOps.failure("encodeFailed") : reply
        }
    }

    static func readNights(from: Int, to: Int) -> String? {
        blocking { reader in CoreRead.json(try await CoreRead.nightsChecked(from: from, to: to, reader: reader)) }
    }

    static func readNaps(from: Int, to: Int) -> String? {
        blocking { reader in CoreRead.json(try await CoreRead.napsChecked(from: from, to: to, reader: reader)) }
    }

    static func readHeartRate(from: Int, to: Int) -> String? {
        blocking { reader in CoreRead.json(try await CoreRead.heartRateChecked(from: from, to: to, reader: reader)) }
    }

    static func readSeries(_ metric: String, from: String, to: String) -> String? {
        guard let m = CoreRead.Metric(rawValue: metric) else { return nil }
        return blocking { reader in CoreRead.json(try await CoreRead.seriesChecked(m, from: from, to: to, reader: reader)) }
    }

    // MARK: - Backups (CoreBackup), as one result line: "done", "imported", "tooLarge:<entry>" or "failed:<why>".

    package static func exportBackup(to dest: String, scratch: String, appVersion: String, appBuild: String,
                                     hostSettings: String? = nil) -> String {
        guard let (store, path) = ShadowSession.storeAndPath else { return CoreBackup.Result.failed("noSession").line }
        final class Box: @unchecked Sendable { var value = CoreBackup.Result.failed("timeout") }
        let box = Box()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            var extraFiles: [String: URL] = [:]
            let extrasDir = URL(fileURLWithPath: scratch, isDirectory: true)
                .appendingPathComponent("export-extras", isDirectory: true)
            if let urls = try? FileManager.default.contentsOfDirectory(
                at: extrasDir, includingPropertiesForKeys: [.isRegularFileKey], options: [.skipsHiddenFiles]
            ) {
                for url in urls {
                    if (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true {
                        extraFiles[url.lastPathComponent] = url
                    }
                }
            }
            box.value = await CoreBackup.export(store: store, dbPath: path, to: dest, scratch: scratch,
                                                appVersion: appVersion, appBuild: appBuild,
                                                hostSettings: hostSettings.map { Data($0.utf8) },
                                                extraFiles: extraFiles)
            done.signal()
        }
        done.wait()
        return box.value.line
    }

    /// Restores over the session's store file; the app must restart before it reads the restored data.
    package static func importBackup(from source: String, scratch: String, allowOversize: Bool) -> String {
        guard let (_, path) = ShadowSession.storeAndPath else { return CoreBackup.Result.failed("noSession").line }
        final class Box: @unchecked Sendable { var value = CoreBackup.Result.failed("import") }
        let box = Box(), done = DispatchSemaphore(value: 0)
        Task.detached {
            let wantedExtras: Set<String> = ["goose_biohack.sqlite", "defaults.plist", "goose_prefs.json", "noop_link_ledger.db"]
            box.value = CoreBackup.restore(from: source, toDatabaseAt: path, scratch: scratch,
                                           allowOversize: allowOversize, wantedExtraEntries: wantedExtras)
            done.signal()
        }
        done.wait()
        return box.value.line
    }

    /// Demo builds only: the Android demo seeder owns days, nights and heart rate; this writes only yesterday's still-gravity nap
    /// (once), and the meals. Returns the days written (always 0 here), negative when no session runs or the write failed.
    static func seedDemo() -> Int32 {
        guard let reader = ShadowSession.reader else { return -1 }
        final class Box: @unchecked Sendable { var value: Int32 = -2 }
        let box = Box()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            if let n = try? await CoreDemo.seedIfEmpty(store: reader.store, deviceId: reader.activeDeviceId, appOwnsHistory: true) {
                box.value = Int32(n)
            }
            // A week of meals for the Food page, as the Apple demo has.
            await FoodDemoSeed.seedIfEmpty(store: reader.store)
            done.signal()
        }
        done.wait()
        return box.value
    }

    /// Runs one read against the shadow session's store and waits for it; for JNI callers on a background thread.
    /// `CoreCall`: one operation by name with JSON arguments; blocks the calling (Kotlin IO) thread.
    ///
    /// A `pk.` op is the exception and is answered here, on the calling thread, with no task, no semaphore and no
    /// session: it is arithmetic over its arguments (`CorePk`, ADR-002), so Kotlin may ask it from a page's
    /// `remember` where a store op may not.
    package static func call(_ op: String, _ args: String) -> String {
        if op.hasPrefix(CorePk.prefix) { return CorePk.run(op, args) }
        final class Box: @unchecked Sendable { var value = #"{"error":"timeout"}"# }
        let box = Box()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            box.value = await CoreCall.run(op, args)
            done.signal()
        }
        done.wait()
        return box.value
    }

    private static func blocking(_ read: @escaping @Sendable (StoreReader) async throws -> String?) -> String? {
        guard let reader = ShadowSession.reader else { return nil }
        final class Box: @unchecked Sendable { var value: String? }
        let box = Box()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            do { box.value = try await read(reader) } catch { box.value = CoreScoreOps.failure("readFailed") }
            done.signal()
        }
        done.wait()
        return box.value
    }
}

#if !os(Android)
// Host-JVM JNI entry point for unit tests running `./gradlew :app:testDemoDebugUnitTest` on macOS/Linux.
// Android builds compile out this block completely so `libgoose_core.so` keeps its exact 33 `SwiftCore` exports.
// Uses the frozen standard JNI `JNINativeInterface_` vtable slots:
//   17 = ExceptionClear, 163 = NewString, 164 = GetStringLength,
//   165 = GetStringChars, 166 = ReleaseStringChars, 228 = ExceptionCheck.

private typealias HostJNIExceptionClear = @convention(c) (UnsafeMutableRawPointer) -> Void
private typealias HostJNINewString = @convention(c) (UnsafeMutableRawPointer, UnsafePointer<UInt16>, Int32) -> UnsafeMutableRawPointer?
private typealias HostJNIGetStringLength = @convention(c) (UnsafeMutableRawPointer, UnsafeMutableRawPointer) -> Int32
private typealias HostJNIGetStringChars = @convention(c) (UnsafeMutableRawPointer, UnsafeMutableRawPointer, UnsafeMutablePointer<UInt8>?) -> UnsafePointer<UInt16>?
private typealias HostJNIReleaseStringChars = @convention(c) (UnsafeMutableRawPointer, UnsafeMutableRawPointer, UnsafePointer<UInt16>) -> Void
private typealias HostJNIExceptionCheck = @convention(c) (UnsafeMutableRawPointer) -> UInt8

private func hostJniFn<F>(_ table: UnsafeRawPointer, slot: Int, as _: F.Type) -> F {
    table.advanced(by: slot * MemoryLayout<UnsafeRawPointer>.stride).assumingMemoryBound(to: F.self).pointee
}

@discardableResult
private func hostJniCheckAndClear(_ env: UnsafeMutableRawPointer, _ table: UnsafeRawPointer) -> Bool {
    let check = hostJniFn(table, slot: 228, as: HostJNIExceptionCheck.self)
    guard check(env) != 0 else { return false }
    let clear = hostJniFn(table, slot: 17, as: HostJNIExceptionClear.self)
    clear(env)
    return true
}

private func hostJniString(_ env: UnsafeMutableRawPointer, _ table: UnsafeRawPointer, _ str: UnsafeMutableRawPointer) -> String? {
    let getLen = hostJniFn(table, slot: 164, as: HostJNIGetStringLength.self)
    let rawCount = getLen(env, str)
    if hostJniCheckAndClear(env, table) || rawCount < 0 { return nil }
    let count = Int(rawCount)
    let getChars = hostJniFn(table, slot: 165, as: HostJNIGetStringChars.self)
    let releaseChars = hostJniFn(table, slot: 166, as: HostJNIReleaseStringChars.self)
    let chars = getChars(env, str, nil)
    if hostJniCheckAndClear(env, table) {
        if let chars { releaseChars(env, str, chars) }
        return nil
    }
    guard let chars else { return nil }
    defer {
        releaseChars(env, str, chars)
        _ = hostJniCheckAndClear(env, table)
    }
    return JNIText.decode(UnsafeBufferPointer(start: chars, count: count))
}

private func hostJniNewString(_ env: UnsafeMutableRawPointer, _ table: UnsafeRawPointer, _ value: String) -> UnsafeMutableRawPointer? {
    let newStr = hostJniFn(table, slot: 163, as: HostJNINewString.self)
    return JNIText.encode(value) { units, count in
        let created = newStr(env, units, count)
        if hostJniCheckAndClear(env, table) { return nil }
        return created
    }
}

@_cdecl("Java_com_noop_core_HostPurePkJni_call")
public func hostPurePkJniCall(_ env: UnsafeMutableRawPointer?, _ cls: UnsafeMutableRawPointer?,
                              _ op: UnsafeMutableRawPointer?, _ args: UnsafeMutableRawPointer?) -> UnsafeMutableRawPointer? {
    guard let env, let table = env.assumingMemoryBound(to: UnsafeRawPointer?.self).pointee,
          let op, let args,
          let opStr = hostJniString(env, table, op),
          let argsStr = hostJniString(env, table, args) else { return nil }
    if opStr == "battery.timeline" {
        return hostJniNewString(env, table, CoreBatteryTimeline.run(argsStr))
    }
    guard opStr.hasPrefix(CorePk.prefix) else {
        return hostJniNewString(env, table, #"{"error":"nonPureOpRefused"}"#)
    }
    return hostJniNewString(env, table, CorePk.run(opStr, argsStr))
}
#endif
