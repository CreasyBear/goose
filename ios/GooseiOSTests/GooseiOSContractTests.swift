import XCTest
import GooseBiohack
import GRDB
import HealthKit
import WhoopStore
@testable import GooseiOS
#if canImport(XCTest) && os(iOS) && !targetEnvironment(macCatalyst)
import GooseAppState
import SwiftUI
import UIKit
#endif

/// The Live Activity payload stays small, and every identifier SideStore sees is lowercase.
final class GooseiOSContractTests: XCTestCase {
    func testDoseContentStateFitsBudgetAtWorstCase() throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let state = GooseDoseActivityAttributes.ContentState(
            onBoardCurve: Array(repeating: UInt16.max, count: GooseDoseActivityAttributes.curvePoints),
            curveStart: start, curveEnd: start.addingTimeInterval(86_400),
            nextWindowStart: start.addingTimeInterval(3_600), nextWindowEnd: start.addingTimeInterval(7_200),
            scheduleId: String(repeating: "s", count: 64), dayIso: "2026-12-10",
            peakCanonical: -1.2345678901234567e-300, unitSymbol: "mg/L")
        let bytes = try JSONEncoder().encode(state).count
        XCTAssertLessThanOrEqual(bytes, GooseDoseActivityAttributes.maxContentStateBytes)
        XCTAssertTrue(state.isWithinPayloadBudget)
    }

    func testOlderContentStateWithoutOptionalFieldsDecodes() throws {
        let json = #"{"onBoardCurve":[0,65535],"curveStart":0,"curveEnd":60,"peakCanonical":1,"unitSymbol":"mg"}"#
        let state = try JSONDecoder().decode(GooseDoseActivityAttributes.ContentState.self, from: Data(json.utf8))
        XCTAssertNil(state.scheduleId)
    }

    func testIdentifiersAreLowercase() {
        let info = Bundle.main.infoDictionary ?? [:]
        let ids = [Bundle.main.bundleIdentifier, info["AppGroupIdentifier"] as? String, WidgetSnapshot.suiteName]
        for id in ids {
            let id = id ?? ""
            XCTAssertFalse(id.isEmpty)
            XCTAssertEqual(id, id.lowercased())
        }
        XCTAssertEqual(WidgetSnapshot.resolveSuiteName(infoDictionary: [:]), "group.io.github.creasybear.goose")
    }

    func testAltStoreGroupWinsOverConfigured() {
        let info: [String: Any] = ["AppGroupIdentifier": "group.io.github.creasybear.goose",
                                   "ALTAppGroups": ["group.io.github.creasybear.goose.abcde12345"]]
        XCTAssertEqual(WidgetSnapshot.resolveSuiteName(infoDictionary: info), "group.io.github.creasybear.goose.abcde12345")
    }

    func testURLSchemeIsGoose() {
        let types = Bundle.main.infoDictionary?["CFBundleURLTypes"] as? [[String: Any]] ?? []
        XCTAssertEqual(types.flatMap { $0["CFBundleURLSchemes"] as? [String] ?? [] }, ["goose"])
    }

    /// D40 F1: Health reads `.available` only after an explicit grant, so an unprovisioned or never-asked install
    /// fails closed.
    func testHealthAccessIsAvailableOnlyWhenSharingAuthorized() {
        XCTAssertEqual(HealthAccess.status(for: .sharingAuthorized), .available)
        XCTAssertEqual(HealthAccess.status(for: .sharingDenied), .denied)
        XCTAssertEqual(HealthAccess.status(for: .notDetermined), .notRequested)
    }

    /// D40 F6: the store directory exists by the time a store opens in it.
    func testStoreDirectoryExists() {
        var isDir: ObjCBool = false
        XCTAssertTrue(FileManager.default.fileExists(atPath: WidgetSnapshot.storeDirectory().path, isDirectory: &isDir))
        XCTAssertTrue(isDir.boolValue)
    }

    /// §0.7: the restored central keeps the Goose id across launches, lowercase.
    @MainActor
    func testBLERestoreIdentifierIsGooseLowercase() {
        XCTAssertEqual(BLEManager.restoreID, "io.github.creasybear.goose.ble.central")
    }

    /// D0: every forbidden opcode is refused, no sendable command is forbidden, ordinary commands pass.
    func testForbiddenOpcodesAreRefusedOnEveryStrap() {
        for opcode: UInt8 in [25, 29, 32, 33, 36, 37, 38, 45, 83, 99, 142, 143, 144, 155, 156, 157, 158, 159] {
            XCTAssertTrue(GooseBleSendPolicy.isForbidden(opcode: opcode), "\(opcode)")
        }
        for command in WhoopCommand.allCases {
            XCTAssertFalse(GooseBleSendPolicy.isForbidden(opcode: command.rawValue), command.label)
        }
        for command: WhoopCommand in [.toggleRealtimeHR, .getBatteryLevel, .setClock, .historicalDataResult] {
            XCTAssertFalse(GooseBleSendPolicy.isForbidden(opcode: command.rawValue))
        }
    }

    /// Review #2: any granted share type is enough; otherwise denial, then never-asked, fail closed.
    func testHealthAccessPartialGrantIsAvailable() {
        XCTAssertEqual(HealthAccess.status(for: [.sharingDenied, .sharingAuthorized]), .available)
        XCTAssertEqual(HealthAccess.status(for: [.sharingDenied, .sharingDenied]), .denied)
        XCTAssertEqual(HealthAccess.status(for: [.notDetermined, .sharingDenied]), .denied)
        XCTAssertEqual(HealthAccess.status(for: [.notDetermined, .notDetermined]), .notRequested)
        XCTAssertEqual(HealthAccess.status(for: [HKAuthorizationStatus]()), .unprovisioned)
        XCTAssertTrue(HealthAccess.shareTypes.contains(HKQuantityType(.heartRate)))
        XCTAssertFalse(HealthAccess.shareTypes.contains(HKQuantityType(.appleSleepingWristTemperature)))
    }

    /// Review #4: a fixed lowercase id that the plist lists verbatim, so a SideStore bundle-id rewrite cannot split them.
    @MainActor
    func testHealthWritebackTaskIdIsFixedAndPermitted() {
        let id = HealthWritebackBackgroundScheduler.taskIdentifier
        XCTAssertEqual(id, "io.github.creasybear.goose.healthwriteback")
        XCTAssertEqual(id, id.lowercased())
        let permitted = Bundle.main.infoDictionary?["BGTaskSchedulerPermittedIdentifiers"] as? [String] ?? []
        XCTAssertTrue(permitted.contains(id))
    }

    // MARK: - P0-2 (H2): embedded.mobileprovision App Group & UserDefaults Safety

    private static func makeCMSMobileProvision(entitlements: [String: Any]) throws -> Data {
        let payload: [String: Any] = [
            "AppIDName": "Goose",
            "TeamIdentifier": ["TEAM9A8B7C"],
            "Entitlements": entitlements,
        ]
        let xml = try PropertyListSerialization.data(fromPropertyList: payload, format: .xml, options: 0)
        // Wrap the XML plist inside realistic CMS / PKCS#7 DER header and signature trailer bytes.
        var cms = Data([0x30, 0x82, 0x05, 0x10, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x07, 0x02])
        cms.append(xml)
        cms.append(Data([0x31, 0x82, 0x01, 0x44, 0x30, 0x82, 0x01, 0x40, 0x02, 0x01, 0x01, 0x00, 0xFF]))
        return cms
    }

    func testMobileProvisionAppGroupExtractionAndTeamSuffixPriority() throws {
        let infoWithoutAlt: [String: Any] = ["AppGroupIdentifier": "group.io.github.creasybear.goose"]

        // 1. Current SideStore (no ALTAppGroups in Info.plist): embedded.mobileprovision grants both unsuffixed and
        //    team-suffixed group -> team-suffixed group wins over unsuffixed, preserving exact signed case.
        let bothProvision = try Self.makeCMSMobileProvision(entitlements: [
            "com.apple.security.application-groups": [
                "group.io.github.creasybear.goose",
                "group.io.github.creasybear.goose.TEAM9A8B7C",
            ],
        ])
        XCTAssertEqual(
            WidgetSnapshot.provisionedAppGroups(from: bothProvision),
            ["group.io.github.creasybear.goose", "group.io.github.creasybear.goose.TEAM9A8B7C"]
        )
        XCTAssertEqual(
            WidgetSnapshot.resolveSuiteName(infoDictionary: infoWithoutAlt, mobileProvision: bothProvision),
            "group.io.github.creasybear.goose.TEAM9A8B7C"
        )

        // 2. Priority 1 over Priority 2: embedded.mobileprovision wins over stale ALTAppGroups in Info.plist.
        let infoWithStaleAlt: [String: Any] = [
            "AppGroupIdentifier": "group.io.github.creasybear.goose",
            "ALTAppGroups": ["group.io.github.creasybear.goose.OLDTEAM111"],
        ]
        XCTAssertEqual(
            WidgetSnapshot.resolveSuiteName(infoDictionary: infoWithStaleAlt, mobileProvision: bothProvision),
            "group.io.github.creasybear.goose.TEAM9A8B7C"
        )

        // 3. Priority 2 fallback: when embedded.mobileprovision is absent, malformed, or lacks App Group entitlements,
        //    ALTAppGroups wins (with team-suffixed group still preferred over unsuffixed).
        let noGroupProvision = try Self.makeCMSMobileProvision(entitlements: [
            "com.apple.developer.healthkit": true,
        ])
        let altBothInfo: [String: Any] = [
            "AppGroupIdentifier": "group.io.github.creasybear.goose",
            "ALTAppGroups": [
                "group.io.github.creasybear.goose",
                "group.io.github.creasybear.goose.altteam42",
            ],
        ]
        XCTAssertEqual(WidgetSnapshot.provisionedAppGroups(from: nil), [])
        XCTAssertEqual(WidgetSnapshot.provisionedAppGroups(from: Data("not-a-cms-plist".utf8)), [])
        XCTAssertEqual(WidgetSnapshot.provisionedAppGroups(from: noGroupProvision), [])
        XCTAssertEqual(
            WidgetSnapshot.resolveSuiteName(infoDictionary: altBothInfo, mobileProvision: nil),
            "group.io.github.creasybear.goose.altteam42"
        )
        XCTAssertEqual(
            WidgetSnapshot.resolveSuiteName(infoDictionary: altBothInfo, mobileProvision: noGroupProvision),
            "group.io.github.creasybear.goose.altteam42"
        )

        // 4. Priority 3 fallback: neither embedded.mobileprovision nor ALTAppGroups carries a group.
        XCTAssertEqual(
            WidgetSnapshot.resolveSuiteName(infoDictionary: infoWithoutAlt, mobileProvision: noGroupProvision),
            "group.io.github.creasybear.goose"
        )
    }

    func testSharedDefaultsFallsBackToStandardWhenContainerURLIsNil() throws {
        let unbackedName = "goose.tests.unbacked.\(UUID().uuidString)"
        let standardName = "goose.tests.standard.\(UUID().uuidString)"
        let unbackedSuite = try XCTUnwrap(UserDefaults(suiteName: unbackedName))
        let scratchStandard = try XCTUnwrap(UserDefaults(suiteName: standardName))
        defer {
            unbackedSuite.removePersistentDomain(forName: unbackedName)
            scratchStandard.removePersistentDomain(forName: standardName)
        }

        // Reproduces unprovisioned iOS behavior: UserDefaults(suiteName:) returns non-nil even when containerURL is nil.
        let whenUnprovisioned = WidgetSnapshot.sharedDefaults(
            suiteName: unbackedName,
            containerURL: { _ in nil },
            makeSuiteDefaults: { _ in unbackedSuite },
            standard: scratchStandard
        )
        XCTAssertTrue(whenUnprovisioned === scratchStandard)
        whenUnprovisioned.set("2.0", forKey: "goose.consentVersion")
        XCTAssertEqual(scratchStandard.string(forKey: "goose.consentVersion"), "2.0")
        XCTAssertNil(unbackedSuite.string(forKey: "goose.consentVersion"))

        // Positive control: when containerURL is granted, the App Group suite is returned.
        let grantedDir = FileManager.default.temporaryDirectory.appendingPathComponent("group-\(UUID().uuidString)")
        let whenProvisioned = WidgetSnapshot.sharedDefaults(
            suiteName: unbackedName,
            containerURL: { _ in grantedDir },
            makeSuiteDefaults: { _ in unbackedSuite },
            standard: scratchStandard
        )
        XCTAssertTrue(whenProvisioned === unbackedSuite)
    }

    // MARK: - P0-2 (H1): Bidirectional 5-Case Journal Container Safety

    private final class ContainerHarness: @unchecked Sendable {
        let root: URL
        let privateDir: URL
        let corePath: String
        let ledgerURL: URL
        private let lock = NSLock()
        private var currentGroup: JournalContainerEnvironment.AppGroup?
        private var privateDefaultsEvidence = false

        init(group: JournalContainerEnvironment.AppGroup? = nil) throws {
            root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-container-\(UUID().uuidString)", isDirectory: true)
            privateDir = root.appendingPathComponent("private-app-support", isDirectory: true)
            try FileManager.default.createDirectory(at: privateDir, withIntermediateDirectories: true)
            corePath = root.appendingPathComponent("whoop.sqlite").path
            ledgerURL = root.appendingPathComponent("offload-ledger.json")
            currentGroup = group
        }

        deinit {
            try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: privateDir.path)
            try? FileManager.default.removeItem(at: root)
        }

        func makeGroupDirectory(_ name: String) throws -> URL {
            let url = root.appendingPathComponent(name, isDirectory: true)
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
            return url
        }

        func setAppGroup(_ group: JournalContainerEnvironment.AppGroup?) {
            lock.withLock { currentGroup = group }
        }

        func setPrivateDefaultsEvidence(_ value: Bool) {
            lock.withLock { privateDefaultsEvidence = value }
        }

        var environment: JournalContainerEnvironment {
            JournalContainerEnvironment(
                privateDirectory: { [privateDir] in privateDir },
                appGroup: { [weak self] in self?.lock.withLock { self?.currentGroup } },
                hasPrivateDefaultsEvidence: { [weak self] in self?.lock.withLock { self?.privateDefaultsEvidence } ?? false }
            )
        }

        @MainActor
        func makeCoordinator() -> GooseStoreCoordinator {
            let core = corePath
            let ledger = ledgerURL
            return GooseStoreCoordinator(
                containerEnvironment: environment,
                whoopHandle: GooseWhoopStoreHandle(open: { try await WhoopStore(path: core) }),
                offloadLedger: GooseOffloadLedger(file: { ledger }),
                admission: GooseWriterAdmission(),
                revisions: GooseStoreRevisions(),
                clock: { Date(timeIntervalSince1970: 1_795_050_000) }
            )
        }
    }

    private static func seedJournal(at url: URL, doses: [DoseEvent], schedules: [DoseSchedule] = []) async throws -> UInt64 {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let store = try SqliteBiohackStore(
            path: url.path,
            zone: .utc,
            clock: { 1_795_000_000 },
            observesSuspensionNotifications: false
        )
        for schedule in schedules {
            try await store.upsertSchedule(schedule)
        }
        for dose in doses {
            try await store.logDose(dose)
        }
        let rev = try await store.journalRevision()
        try await store.close()
        return rev
    }

    private static func assertNoJargon(in hold: JournalHold, file: StaticString = #filePath, line: UInt = #line) {
        let combined = "\(hold.title) \(hold.message)".lowercased()
        for forbidden in ["v99", "impactday", "schema", "migration", "fixture", "override", "legacy key", "mobileprovision", "altappgroups", "sqlite"] {
            XCTAssertFalse(combined.contains(forbidden), "Jargon '\(forbidden)' leaked into wearer copy: \(hold.message)", file: file, line: line)
        }
    }

    @MainActor
    func testJournalContainerCase1GroupGrantedPersistsAppGroupMarker() async throws {
        let harness = try ContainerHarness()
        let groupDir = try harness.makeGroupDirectory("group-team-1")
        let groupId = "group.io.github.creasybear.goose.TEAM1"
        harness.setAppGroup(.init(id: groupId, directory: groupDir))

        let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let doseA = try DoseEvent("case1-theanine", "l_theanine", "L-Theanine", 200, 1_795_001_000, 1.2, doseAmount: 200, doseUnit: .mg)
        let doseB = try DoseEvent("case1-caffeine", "caffeine", "Caffeine", 100, 1_795_002_000, 5.0, doseAmount: 100, doseUnit: .mg)
        _ = try await Self.seedJournal(at: groupJournal, doses: [doseA, doseB])

        let coordinator = harness.makeCoordinator()
        let status = await coordinator.resolvedLiveDataPresence()
        XCTAssertEqual(status, .available(hasData: true))

        let stored = try await coordinator.withJournal { store, _ in
            try await store.listAllDoses()
        }
        XCTAssertEqual(Set(stored.map(\.id)), ["case1-theanine", "case1-caffeine"])
        XCTAssertEqual(stored.first(where: { $0.id == "case1-theanine" })?.doseAmount, 200)
        XCTAssertFalse(FileManager.default.fileExists(atPath: harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))

        let expectedIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupJournal))
        let marker = try JournalContainerMarker.read(in: harness.privateDir)
        XCTAssertEqual(
            marker,
            JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupId,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: expectedIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await coordinator.closeForGood()
    }

    @MainActor
    func testJournalContainerCase2GroupMissingPersistsPrivateMarker() async throws {
        let harness = try ContainerHarness(group: nil)
        let coordinator1 = harness.makeCoordinator()

        let initialStatus = await coordinator1.resolvedLiveDataPresence()
        XCTAssertEqual(initialStatus, .empty)
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(containerKind: .private, groupId: nil, populated: false)
        )

        _ = try await coordinator1.log(
            GooseDoseRecord(id: "case2-magnesium", compoundId: "magnesium_glycinate", amount: 300, unit: .mg, takenAtEpochSec: 1_795_010_000)
        )
        let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let expectedIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: privateJournal))
        // Live journal commit immediately marks the private container populated with its content fingerprint.
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .private,
                groupId: nil,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: expectedIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await coordinator1.closeForGood()

        // Subsequent launch without App Group reopens private journal and confirms private marker.
        let coordinator2 = harness.makeCoordinator()
        let reopenStatus = await coordinator2.resolvedLiveDataPresence()
        XCTAssertEqual(reopenStatus, .available(hasData: true))
        let reopenedDoses = try await coordinator2.withJournal { store, _ in try await store.listAllDoses() }
        XCTAssertEqual(reopenedDoses.map(\.id), ["case2-magnesium"])
        XCTAssertEqual(reopenedDoses.first?.doseAmount, 300)
        XCTAssertEqual(reopenedDoses.first?.doseUnit, .mg)
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .private,
                groupId: nil,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: expectedIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await coordinator2.closeForGood()
    }

    @MainActor
    func testJournalContainerCase3GroupAppearsLaterCheckedCopyMigratesExactRows() async throws {
        let harness = try ContainerHarness(group: nil)
        let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)

        let dose1 = try DoseEvent("case3-d1", "caffeine", "Caffeine", 125, 1_795_020_000, 5.0,
                                  doseAmount: 125, doseUnit: .mg, note: "morning espresso")
        let dose2 = try DoseEvent("case3-d2", "l_theanine", "L-Theanine", 250, 1_795_020_300, 1.2,
                                  doseAmount: 250, doseUnit: .mg, note: "paired with espresso")
        let schedule = try DoseSchedule(
            id: "case3-sched",
            compoundId: "caffeine",
            startEpochSec: 1_794_900_000,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(125, .mg), intervalHours: 24, durationDays: 30)]
        )
        _ = try await Self.seedJournal(at: privateJournal, doses: [dose1, dose2], schedules: [schedule])

        // Establish Case 2 private marker first and capture exact persisted rows, raw export payloads, and revision.
        let beforeGroup = harness.makeCoordinator()
        let beforeStatus = await beforeGroup.resolvedLiveDataPresence()
        XCTAssertEqual(beforeStatus, .available(hasData: true))
        let (expectedDoses, expectedPayloads, expectedSchedules, expectedRevision) = try await beforeGroup.withJournal { store, _ in
            (
                try await store.listAllDoses().sorted(by: { $0.id < $1.id }),
                try await store.doseExportPayloads(),
                try await store.listSchedules(),
                try await store.journalRevision()
            )
        }
        XCTAssertEqual(expectedDoses.map(\.id), ["case3-d1", "case3-d2"])
        XCTAssertEqual(expectedDoses[0].doseAmount, 125)
        XCTAssertEqual(expectedDoses[0].note, "morning espresso")
        XCTAssertEqual(expectedDoses[1].doseAmount, 250)
        XCTAssertEqual(expectedDoses[1].note, "paired with espresso")
        let beforeIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: privateJournal))
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .private,
                groupId: nil,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: beforeIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await beforeGroup.closeForGood()

        // App Group is granted on a later install / re-sign while App Group container is empty.
        let groupDir = try harness.makeGroupDirectory("group-sidestore-later")
        let groupId = "group.io.github.creasybear.goose.SIDESTORE7"
        let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        harness.setAppGroup(.init(id: groupId, directory: groupDir))

        let migratedCoordinator = harness.makeCoordinator()
        let migratedStatus = await migratedCoordinator.resolvedLiveDataPresence()
        XCTAssertEqual(migratedStatus, .available(hasData: true))

        let (migratedDoses, migratedPayloads, migratedSchedules, migratedRevision) = try await migratedCoordinator.withJournal { store, _ in
            (
                try await store.listAllDoses().sorted(by: { $0.id < $1.id }),
                try await store.doseExportPayloads(),
                try await store.listSchedules(),
                try await store.journalRevision()
            )
        }
        XCTAssertEqual(migratedRevision, expectedRevision)
        XCTAssertEqual(migratedDoses, expectedDoses)
        XCTAssertEqual(migratedPayloads, expectedPayloads)
        XCTAssertEqual(migratedSchedules, expectedSchedules)
        XCTAssertEqual(migratedSchedules.first?.steps.first?.doseQuantity, DoseQuantity(125, .mg))
        XCTAssertTrue(FileManager.default.fileExists(atPath: groupJournal.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))

        // Verify SQLite integrity directly on the migrated App Group file.
        var roConfig = GRDB.Configuration()
        roConfig.readonly = true
        let checkQueue = try DatabaseQueue(path: groupJournal.path, configuration: roConfig)
        let integrity = try await checkQueue.read { db in try String.fetchAll(db, sql: "PRAGMA integrity_check") }
        try checkQueue.close()
        XCTAssertEqual(integrity, ["ok"])

        let migratedIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupJournal))
        XCTAssertEqual(migratedIdentity.fingerprint, beforeIdentity.fingerprint)
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupId,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: migratedIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await migratedCoordinator.closeForGood()

        // Relaunching again converges to Case 1 without false conflict.
        let thirdLaunch = harness.makeCoordinator()
        let thirdStatus = await thirdLaunch.resolvedLiveDataPresence()
        XCTAssertEqual(thirdStatus, .available(hasData: true))
        try await thirdLaunch.closeForGood()
    }

    @MainActor
    func testJournalContainerCase4BothContainersPopulatedRefusesSilentPick() async throws {
        let harness = try ContainerHarness()
        let groupDir = try harness.makeGroupDirectory("group-conflict")
        let groupId = "group.io.github.creasybear.goose.CONFLICT"
        harness.setAppGroup(.init(id: groupId, directory: groupDir))

        let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let privateDose = try DoseEvent("private-only-dose", "caffeine", "Caffeine", 80, 1_795_030_000, 5.0, doseAmount: 80, doseUnit: .mg)
        let groupDose = try DoseEvent("group-only-dose", "l_theanine", "L-Theanine", 200, 1_795_031_000, 1.2, doseAmount: 200, doseUnit: .mg)
        _ = try await Self.seedJournal(at: privateJournal, doses: [privateDose])
        _ = try await Self.seedJournal(at: groupJournal, doses: [groupDose])

        let coordinator = harness.makeCoordinator()
        let status = await coordinator.resolvedLiveDataPresence()
        guard case .journalShut(let hold) = status else {
            XCTFail("Expected .journalShut when both containers hold populated journals, got \(status)")
            return
        }
        XCTAssertEqual(hold.title, "Two dose journals found")
        XCTAssertEqual(hold.choices.map(\.way), [.restoreBackup, .saveFile, .tryAgain])
        Self.assertNoJargon(in: hold)

        // Writes are refused while held shut.
        do {
            _ = try await coordinator.log(
                GooseDoseRecord(id: "blocked-write", compoundId: "caffeine", amount: 50, unit: .mg, takenAtEpochSec: 1_795_032_000)
            )
            XCTFail("Write succeeded while two populated journals conflicted")
        } catch {
            XCTAssertEqual(GooseJournalController.reason(error), hold.message)
        }

        // Neither journal was overwritten or modified.
        let privateVerify = try SqliteBiohackStore(readOnlyPath: privateJournal.path, zone: .utc, clock: { 1_795_032_000 })
        let groupVerify = try SqliteBiohackStore(readOnlyPath: groupJournal.path, zone: .utc, clock: { 1_795_032_000 })
        let privateIds = try await privateVerify.listAllDoses().map(\.id)
        let groupIds = try await groupVerify.listAllDoses().map(\.id)
        try await privateVerify.close()
        try await groupVerify.close()
        XCTAssertEqual(privateIds, ["private-only-dose"])
        XCTAssertEqual(groupIds, ["group-only-dose"])
        try await coordinator.closeForGood()
    }

    @MainActor
    func testJournalContainerCase5PreviouslyGrantedAppGroupLostOrChangedStopsInsteadOfEmptyJournal() async throws {
        let harness = try ContainerHarness()
        let groupADir = try harness.makeGroupDirectory("group-team-a")
        let groupAId = "group.io.github.creasybear.goose.TEAMA"
        harness.setAppGroup(.init(id: groupAId, directory: groupADir))

        // 1. Establish populated journal in App Group TEAM_A and stage a real backup archive for recovery.
        let coordinator1 = harness.makeCoordinator()
        let initialTeamAStatus = await coordinator1.resolvedLiveDataPresence()
        XCTAssertEqual(initialTeamAStatus, .empty)
        _ = try await coordinator1.log(
            GooseDoseRecord(id: "team-a-dose", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: 1_795_040_000)
        )
        let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let teamAIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupAJournal))
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupAId,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: teamAIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )

        let stagingRoot = harness.root.appendingPathComponent("backup-staging", isDirectory: true)
        let backupDefaultsName = "goose.tests.case5.defaults.\(UUID().uuidString)"
        let backupPagesName = "goose.tests.case5.pages.\(UUID().uuidString)"
        defer {
            UserDefaults(suiteName: backupDefaultsName)?.removePersistentDomain(forName: backupDefaultsName)
            UserDefaults(suiteName: backupPagesName)?.removePersistentDomain(forName: backupPagesName)
        }
        let emptyBloodwork = harness.root.appendingPathComponent("bloodwork", isDirectory: true)
        try FileManager.default.createDirectory(at: emptyBloodwork, withIntermediateDirectories: true)
        let corePath = harness.corePath
        let stagedBackup = try await coordinator1.withBothStores { core, journal, _ in
            guard let defaults = UserDefaults(suiteName: backupDefaultsName),
                  let pages = UserDefaults(suiteName: backupPagesName)
            else { throw CocoaError(.fileNoSuchFile) }
            return try await GooseBackupExport.stage(
                journal: journal,
                core: core,
                corePath: corePath,
                root: stagingRoot,
                now: Date(timeIntervalSince1970: 1_795_041_000),
                appVersion: "0.3.0",
                appBuild: "6",
                defaults: defaults,
                pages: pages,
                bloodworkDirectory: emptyBloodwork
            )
        }
        try await coordinator1.closeForGood()

        // 2. App Group entitlement is lost completely (appGroup == nil): STOP, do NOT create an empty private journal!
        harness.setAppGroup(nil)
        let coordinatorLostGroup = harness.makeCoordinator()
        let lostStatus = await coordinatorLostGroup.resolvedLiveDataPresence()
        guard case .journalShut(let lostHold) = lostStatus else {
            XCTFail("Expected .journalShut when previous App Group was lost, got \(lostStatus)")
            return
        }
        XCTAssertEqual(lostHold.title, "Previous dose journal cannot be reached")
        XCTAssertEqual(lostHold.choices.map(\.way), [.restoreBackup, .tryAgain])
        Self.assertNoJargon(in: lostHold)
        XCTAssertFalse(
            FileManager.default.fileExists(atPath: harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path),
            "Case 5 must never silently create an empty private goose_biohack.sqlite"
        )
        try await coordinatorLostGroup.closeForGood()

        // 3. Re-signed under a different Team ID (TEAM_B with empty container): STOP, do NOT create an empty groupB journal!
        let groupBDir = try harness.makeGroupDirectory("group-team-b")
        let groupBId = "group.io.github.creasybear.goose.TEAMB"
        let groupBJournal = groupBDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        harness.setAppGroup(.init(id: groupBId, directory: groupBDir))

        let coordinatorChangedTeam = harness.makeCoordinator()
        let changedStatus = await coordinatorChangedTeam.resolvedLiveDataPresence()
        guard case .journalShut(let changedHold) = changedStatus else {
            XCTFail("Expected .journalShut when App Group changed to empty TEAM_B, got \(changedStatus)")
            return
        }
        XCTAssertEqual(changedHold.title, "Previous dose journal cannot be reached")
        XCTAssertFalse(
            FileManager.default.fileExists(atPath: groupBJournal.path),
            "Case 5 must never silently create an empty App Group goose_biohack.sqlite under a new team ID"
        )

        // 4. Explicit wearer recovery via "Restore a backup" on JournalHoldPage brings doses back into TEAM_B and updates marker.
        guard case .offer = await coordinatorChangedTeam.wayOut(.check(stagedBackup.url)) else {
            XCTFail("Expected backup restore offer in Case 5 recovery")
            return
        }
        guard case .restored = await coordinatorChangedTeam.wayOut(.restore) else {
            XCTFail("Expected backup restore to succeed in Case 5 recovery")
            return
        }
        let reopenOutcome = await coordinatorChangedTeam.wayOut(.open)
        XCTAssertEqual(reopenOutcome, .opened)
        let restoredIds = try await coordinatorChangedTeam.withJournal { store, _ in
            try await store.listAllDoses().map(\.id)
        }
        XCTAssertEqual(restoredIds, ["team-a-dose"])
        let teamBIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupBJournal))
        XCTAssertEqual(
            try JournalContainerMarker.read(in: harness.privateDir),
            JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupBId,
                populated: true,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: teamBIdentity.fingerprint,
                migratedSnapshotFingerprint: nil
            )
        )
        try await coordinatorChangedTeam.closeForGood()
    }

    // MARK: - Gate-2 Blockers #4 & #5: First-Write Intent, Markerless Upgrade & Interrupted Migration Recovery

    @MainActor
    func testFirstWithJournalCustomCompoundAndVaultImportProtectAgainstLostOrChangedAppGroup() async throws {
        // Arm 1: First write is a custom compound through `withJournal(.liveJournal)` (same path as CompoundForm).
        do {
            let harness = try ContainerHarness()
            let groupADir = try harness.makeGroupDirectory("group-first-compound-a")
            let groupAId = "group.io.github.creasybear.goose.COMPA"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            let coordinator = harness.makeCoordinator()
            let initialStatus = await coordinator.resolvedLiveDataPresence()
            XCTAssertEqual(initialStatus, .empty)
            let beforeMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(beforeMarker?.populated, false)
            XCTAssertEqual(beforeMarker?.writeIntentPending, false)

            let added = try await coordinator.withJournal(.liveJournal) { journal, _ in
                try await journal.addCompound(NewCompound(
                    requestId: "first-custom-glycine",
                    name: "Glycine",
                    unit: .mg,
                    route: .oral,
                    halfLifeHours: 4.0
                ))
            }
            if case .exists = added {
                XCTFail("Expected first custom compound to be newly added")
            }

            let expectedIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupAJournal))
            let afterMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(afterMarker?.containerKind, .appGroup)
            XCTAssertEqual(afterMarker?.groupId, groupAId)
            XCTAssertEqual(afterMarker?.populated, true)
            XCTAssertEqual(afterMarker?.writeIntentPending, false)
            XCTAssertEqual(afterMarker?.snapshotFingerprint, expectedIdentity.fingerprint)
            try await coordinator.closeForGood()

            // Losing the App Group on next launch MUST hold at JournalHoldPage (never create an empty private journal).
            harness.setAppGroup(nil)
            let lostCoordinator = harness.makeCoordinator()
            let lostStatus = await lostCoordinator.resolvedLiveDataPresence()
            guard case .journalShut(let lostHold) = lostStatus else {
                XCTFail("Expected .journalShut after first custom compound write and lost App Group, got \(lostStatus)")
                return
            }
            XCTAssertEqual(lostHold.title, "Previous dose journal cannot be reached")
            Self.assertNoJargon(in: lostHold)
            XCTAssertFalse(FileManager.default.fileExists(atPath: harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await lostCoordinator.closeForGood()

            // Switching to a new empty App Group MUST also hold at JournalHoldPage.
            let groupBDir = try harness.makeGroupDirectory("group-first-compound-b")
            let groupBId = "group.io.github.creasybear.goose.COMPB"
            harness.setAppGroup(.init(id: groupBId, directory: groupBDir))
            let changedCoordinator = harness.makeCoordinator()
            let changedStatus = await changedCoordinator.resolvedLiveDataPresence()
            guard case .journalShut(let changedHold) = changedStatus else {
                XCTFail("Expected .journalShut after first custom compound write and changed App Group, got \(changedStatus)")
                return
            }
            XCTAssertEqual(changedHold.title, "Previous dose journal cannot be reached")
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupBDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await changedCoordinator.closeForGood()
        }

        // Arm 2: First write is a vault import through `importFile` -> `withJournal(.archiveImport)`.
        do {
            let harness = try ContainerHarness()
            let seedDir = harness.root.appendingPathComponent("vault-seed", isDirectory: true)
            let seedJournal = seedDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            let vaultDose = try DoseEvent("vault-first-dose", "l_theanine", "L-Theanine", 200, 1_795_045_000, 1.2, doseAmount: 200, doseUnit: .mg)
            _ = try await Self.seedJournal(at: seedJournal, doses: [vaultDose])
            let seedStore = try SqliteBiohackStore(readOnlyPath: seedJournal.path, zone: .utc, clock: { 1_795_046_000 })
            let vaultJson = try await seedStore.exportVault(nowMs: 1_795_046_000_000).json
            try await seedStore.close()
            let vaultURL = harness.root.appendingPathComponent("first-import.json")
            try Data(vaultJson.utf8).write(to: vaultURL)

            let groupADir = try harness.makeGroupDirectory("group-first-vault-a")
            let groupAId = "group.io.github.creasybear.goose.VAULTA"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            let coordinator = harness.makeCoordinator()
            let initialStatus = await coordinator.resolvedLiveDataPresence()
            XCTAssertEqual(initialStatus, .empty)
            let receipt = try await coordinator.importFile(vaultURL)
            guard case .vault = receipt else {
                XCTFail("Expected .vault receipt for JSON vault import")
                return
            }

            let expectedIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupAJournal))
            let afterMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(afterMarker?.containerKind, .appGroup)
            XCTAssertEqual(afterMarker?.groupId, groupAId)
            XCTAssertEqual(afterMarker?.populated, true)
            XCTAssertEqual(afterMarker?.writeIntentPending, false)
            XCTAssertEqual(afterMarker?.snapshotFingerprint, expectedIdentity.fingerprint)
            try await coordinator.closeForGood()

            // Losing or changing the App Group immediately after a first vault import MUST hold at JournalHoldPage.
            harness.setAppGroup(nil)
            let lostCoordinator = harness.makeCoordinator()
            let lostStatus = await lostCoordinator.resolvedLiveDataPresence()
            guard case .journalShut(let lostHold) = lostStatus else {
                XCTFail("Expected .journalShut after first vault import and lost App Group, got \(lostStatus)")
                return
            }
            XCTAssertEqual(lostHold.title, "Previous dose journal cannot be reached")
            try await lostCoordinator.closeForGood()

            let groupBDir = try harness.makeGroupDirectory("group-first-vault-b")
            harness.setAppGroup(.init(id: "group.io.github.creasybear.goose.VAULTB", directory: groupBDir))
            let changedCoordinator = harness.makeCoordinator()
            let changedStatus = await changedCoordinator.resolvedLiveDataPresence()
            guard case .journalShut(let changedHold) = changedStatus else {
                XCTFail("Expected .journalShut after first vault import and changed App Group, got \(changedStatus)")
                return
            }
            XCTAssertEqual(changedHold.title, "Previous dose journal cannot be reached")
            try await changedCoordinator.closeForGood()
        }

        // Arm 3: Interrupted first write (writeIntentPending == true before reconcile) still protects the group,
        // and an unwritable marker directory refuses the mutation BEFORE committing any SQLite row.
        do {
            let harness = try ContainerHarness()
            let groupADir = try harness.makeGroupDirectory("group-intent-a")
            let groupAId = "group.io.github.creasybear.goose.INTENTA"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            let intentDose = try DoseEvent("intent-dose-1", "caffeine", "Caffeine", 100, 1_795_047_000, 5.0, doseAmount: 100, doseUnit: .mg)
            _ = try await Self.seedJournal(at: groupAJournal, doses: [intentDose])
            try JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupAId,
                populated: false,
                writeIntentPending: true
            ).write(to: harness.privateDir)

            harness.setAppGroup(nil)
            let lostCoordinator = harness.makeCoordinator()
            let lostStatus = await lostCoordinator.resolvedLiveDataPresence()
            guard case .journalShut(let lostHold) = lostStatus else {
                XCTFail("Expected .journalShut when writeIntentPending is set and App Group is lost, got \(lostStatus)")
                return
            }
            XCTAssertEqual(lostHold.title, "Previous dose journal cannot be reached")
            try await lostCoordinator.closeForGood()

            // Returning the original App Group reconciles writeIntentPending -> populated cleanly.
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))
            let recoveredCoordinator = harness.makeCoordinator()
            let recoveredStatus = await recoveredCoordinator.resolvedLiveDataPresence()
            XCTAssertEqual(recoveredStatus, .available(hasData: true))
            let reconciledMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(reconciledMarker?.populated, true)
            XCTAssertEqual(reconciledMarker?.writeIntentPending, false)
            XCTAssertNotNil(reconciledMarker?.snapshotFingerprint)

            // Make privateDir read-only so persisting write-intent fails: mutation MUST be refused before SQLite commit.
            try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: harness.privateDir.path)
            defer {
                try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: harness.privateDir.path)
            }
            var threwOnBlockedWrite = false
            do {
                try await recoveredCoordinator.withJournal(.liveJournal) { journal, _ in
                    _ = try await journal.addCompound(NewCompound(requestId: "blocked-req", name: "Taurine", unit: .mg, route: .oral))
                }
            } catch {
                threwOnBlockedWrite = true
            }
            XCTAssertTrue(threwOnBlockedWrite, "Expected journal mutation to fail when durable write-intent marker cannot be written")
            let shutState = await recoveredCoordinator.shutOrOpen
            guard case .stillShut = shutState else {
                XCTFail("Expected journal to hold shut after marker write failure, got \(shutState)")
                return
            }
            let verifyBlocked = try SqliteBiohackStore(readOnlyPath: groupAJournal.path, zone: .utc, clock: { 1_795_048_000 })
            let persistedCustoms = try await verifyBlocked.listCustomCompounds()
            try await verifyBlocked.close()
            XCTAssertTrue(persistedCustoms.isEmpty, "SQLite mutation must never commit when durable marker write fails")
            try await recoveredCoordinator.closeForGood()
        }
    }

    @MainActor
    func testMarkerlessUpgradeWithPriorPrivateInstallationEvidenceHoldsWhenAppGroupMissingOrEmpty() async throws {
        // Subcase 1: Private `Goose/whoop.sqlite` exists with no container marker and App Group is absent -> HOLD.
        do {
            let harness = try ContainerHarness(group: nil)
            let gooseDir = harness.privateDir.appendingPathComponent("Goose", isDirectory: true)
            try FileManager.default.createDirectory(at: gooseDir, withIntermediateDirectories: true)
            let privateWhoop = gooseDir.appendingPathComponent("whoop.sqlite")
            try Data("SQLite format 3\0prior-install-evidence".utf8).write(to: privateWhoop)
            XCTAssertNil(try JournalContainerMarker.read(in: harness.privateDir))

            let coordinator = harness.makeCoordinator()
            let status = await coordinator.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected markerless upgrade with private whoop.sqlite and missing App Group to hold, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            Self.assertNoJargon(in: hold)
            XCTAssertFalse(FileManager.default.fileExists(atPath: harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await coordinator.closeForGood()
        }

        // Subcase 2: Private `Goose/whoop.sqlite` exists with a newly re-signed empty App Group TEAM_B -> HOLD.
        do {
            let harness = try ContainerHarness()
            let gooseDir = harness.privateDir.appendingPathComponent("Goose", isDirectory: true)
            try FileManager.default.createDirectory(at: gooseDir, withIntermediateDirectories: true)
            try Data("SQLite format 3\0prior-install-evidence".utf8).write(to: gooseDir.appendingPathComponent("whoop.sqlite"))
            let groupBDir = try harness.makeGroupDirectory("group-resigned-b")
            harness.setAppGroup(.init(id: "group.io.github.creasybear.goose.RESIGNB", directory: groupBDir))

            let coordinator = harness.makeCoordinator()
            let status = await coordinator.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected markerless upgrade with empty re-signed App Group to hold, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupBDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await coordinator.closeForGood()
        }

        // Subcase 3: Private consent/onboarding evidence only (no marker, no whoop.sqlite) + missing App Group -> HOLD.
        do {
            let harness = try ContainerHarness(group: nil)
            harness.setPrivateDefaultsEvidence(true)

            let coordinator = harness.makeCoordinator()
            let status = await coordinator.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected markerless upgrade with prior consent/onboarding evidence to hold, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            try await coordinator.closeForGood()
        }

        // Subcase 4: Positive control — private whoop.sqlite exists AND the App Group holds the populated journal -> OPEN cleanly.
        do {
            let harness = try ContainerHarness()
            let gooseDir = harness.privateDir.appendingPathComponent("Goose", isDirectory: true)
            try FileManager.default.createDirectory(at: gooseDir, withIntermediateDirectories: true)
            try Data("SQLite format 3\0prior-install-evidence".utf8).write(to: gooseDir.appendingPathComponent("whoop.sqlite"))
            let groupADir = try harness.makeGroupDirectory("group-upgrade-intact")
            let groupAId = "group.io.github.creasybear.goose.INTACT"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            let existingDose = try DoseEvent("upgrade-dose", "caffeine", "Caffeine", 100, 1_795_048_000, 5.0, doseAmount: 100, doseUnit: .mg)
            _ = try await Self.seedJournal(at: groupAJournal, doses: [existingDose])
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            let coordinator = harness.makeCoordinator()
            let status = await coordinator.resolvedLiveDataPresence()
            XCTAssertEqual(status, .available(hasData: true))
            let doses = try await coordinator.withJournal { store, _ in try await store.listAllDoses() }
            XCTAssertEqual(doses.map(\.id), ["upgrade-dose"])
            let marker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(marker?.containerKind, .appGroup)
            XCTAssertEqual(marker?.groupId, groupAId)
            XCTAssertEqual(marker?.populated, true)
            try await coordinator.closeForGood()
        }
    }

    @MainActor
    func testInterruptedMigrationBeforeAndAfterPrivateDeletionHoldsOnMissingOrChangedGroupAndConvergesOnSameGroup() async throws {
        struct SimulatedKill: Error {}

        // Phase 1: Interruption BEFORE private source deletion (after Phase C promoted App Group marker).
        do {
            let harness = try ContainerHarness(group: nil)
            let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            let dose = try DoseEvent("mig-before-del", "l_theanine", "L-Theanine", 200, 1_795_051_000, 1.2, doseAmount: 200, doseUnit: .mg)
            _ = try await Self.seedJournal(at: privateJournal, doses: [dose])

            let groupADir = try harness.makeGroupDirectory("group-mig-before-a")
            let groupAId = "group.io.github.creasybear.goose.MIGBA"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            do {
                try JournalContainerResolver.$migrationInterruption.withValue({ point in
                    if point == .afterDestinationPromotedBeforePrivateDelete { throw SimulatedKill() }
                }) {
                    _ = try JournalContainerResolver.resolve(in: harness.environment)
                }
                XCTFail("Expected simulated kill before private deletion")
            } catch is SimulatedKill {}

            XCTAssertTrue(FileManager.default.fileExists(atPath: privateJournal.path))
            XCTAssertTrue(FileManager.default.fileExists(atPath: groupAJournal.path))
            let interruptedMarker = try XCTUnwrap(try JournalContainerMarker.read(in: harness.privateDir))
            XCTAssertEqual(interruptedMarker.containerKind, .appGroup)
            XCTAssertEqual(interruptedMarker.groupId, groupAId)
            XCTAssertEqual(interruptedMarker.pendingPrivateCleanupTargetGroupId, groupAId)
            XCTAssertNotNil(interruptedMarker.migratedSnapshotFingerprint)

            // 1a. Missing group after promotion MUST hold at JournalHoldPage.
            harness.setAppGroup(nil)
            let missingCoord = harness.makeCoordinator()
            let missingStatus = await missingCoord.resolvedLiveDataPresence()
            guard case .journalShut(let missingHold) = missingStatus else {
                XCTFail("Expected .journalShut on missing group during pending cleanup, got \(missingStatus)")
                return
            }
            XCTAssertEqual(missingHold.title, "Previous dose journal cannot be reached")
            try await missingCoord.closeForGood()

            // 1b. Changed group after promotion MUST hold at JournalHoldPage.
            let groupBDir = try harness.makeGroupDirectory("group-mig-before-b")
            harness.setAppGroup(.init(id: "group.io.github.creasybear.goose.MIGBB", directory: groupBDir))
            let changedCoord = harness.makeCoordinator()
            let changedStatus = await changedCoord.resolvedLiveDataPresence()
            guard case .journalShut(let changedHold) = changedStatus else {
                XCTFail("Expected .journalShut on changed group during pending cleanup, got \(changedStatus)")
                return
            }
            XCTAssertEqual(changedHold.title, "Previous dose journal cannot be reached")
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupBDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await changedCoord.closeForGood()

            // 1c. Same group converges cleanly: retires private file and clears cleanupPending.
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))
            let sameCoord = harness.makeCoordinator()
            let sameStatus = await sameCoord.resolvedLiveDataPresence()
            XCTAssertEqual(sameStatus, .available(hasData: true))
            let doses = try await sameCoord.withJournal { store, _ in try await store.listAllDoses() }
            XCTAssertEqual(doses.map(\.id), ["mig-before-del"])
            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            let settledMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(settledMarker?.containerKind, .appGroup)
            XCTAssertEqual(settledMarker?.groupId, groupAId)
            XCTAssertNil(settledMarker?.pendingPrivateCleanupTargetGroupId)
            XCTAssertNil(settledMarker?.migratedSnapshotFingerprint)
            try await sameCoord.closeForGood()
        }

        // Phase 2: Interruption AFTER private source deletion (before Phase E cleared cleanupPending).
        do {
            let harness = try ContainerHarness(group: nil)
            let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            let dose = try DoseEvent("mig-after-del", "caffeine", "Caffeine", 120, 1_795_052_000, 5.0, doseAmount: 120, doseUnit: .mg)
            _ = try await Self.seedJournal(at: privateJournal, doses: [dose])

            let groupADir = try harness.makeGroupDirectory("group-mig-after-a")
            let groupAId = "group.io.github.creasybear.goose.MIGAA"
            let groupAJournal = groupADir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))

            do {
                try JournalContainerResolver.$migrationInterruption.withValue({ point in
                    if point == .afterPrivateDeleteBeforeMarkerCleared { throw SimulatedKill() }
                }) {
                    _ = try JournalContainerResolver.resolve(in: harness.environment)
                }
                XCTFail("Expected simulated kill after private deletion")
            } catch is SimulatedKill {}

            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            XCTAssertTrue(FileManager.default.fileExists(atPath: groupAJournal.path))
            let interruptedMarker = try XCTUnwrap(try JournalContainerMarker.read(in: harness.privateDir))
            XCTAssertEqual(interruptedMarker.containerKind, .appGroup)
            XCTAssertEqual(interruptedMarker.groupId, groupAId)
            XCTAssertEqual(interruptedMarker.pendingPrivateCleanupTargetGroupId, groupAId)
            XCTAssertNotNil(interruptedMarker.migratedSnapshotFingerprint)

            // 2a. Missing group after private deletion MUST hold at JournalHoldPage (NEVER open an empty private store).
            harness.setAppGroup(nil)
            let missingCoord = harness.makeCoordinator()
            let missingStatus = await missingCoord.resolvedLiveDataPresence()
            guard case .journalShut(let missingHold) = missingStatus else {
                XCTFail("Expected .journalShut on missing group after private deletion, got \(missingStatus)")
                return
            }
            XCTAssertEqual(missingHold.title, "Previous dose journal cannot be reached")
            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            try await missingCoord.closeForGood()

            // 2b. Changed group after private deletion MUST hold at JournalHoldPage (NEVER open an empty TEAM_B store).
            let groupBDir = try harness.makeGroupDirectory("group-mig-after-b")
            harness.setAppGroup(.init(id: "group.io.github.creasybear.goose.MIGAB", directory: groupBDir))
            let changedCoord = harness.makeCoordinator()
            let changedStatus = await changedCoord.resolvedLiveDataPresence()
            guard case .journalShut(let changedHold) = changedStatus else {
                XCTFail("Expected .journalShut on changed group after private deletion, got \(changedStatus)")
                return
            }
            XCTAssertEqual(changedHold.title, "Previous dose journal cannot be reached")
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupBDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await changedCoord.closeForGood()

            // 2c. Same group with matching migrated snapshot converges cleanly and clears cleanupPending.
            harness.setAppGroup(.init(id: groupAId, directory: groupADir))
            let sameCoord = harness.makeCoordinator()
            let sameStatus = await sameCoord.resolvedLiveDataPresence()
            XCTAssertEqual(sameStatus, .available(hasData: true))
            let doses = try await sameCoord.withJournal { store, _ in try await store.listAllDoses() }
            XCTAssertEqual(doses.map(\.id), ["mig-after-del"])
            let settledMarker = try JournalContainerMarker.read(in: harness.privateDir)
            XCTAssertEqual(settledMarker?.containerKind, .appGroup)
            XCTAssertEqual(settledMarker?.groupId, groupAId)
            XCTAssertNil(settledMarker?.pendingPrivateCleanupTargetGroupId)
            XCTAssertNil(settledMarker?.migratedSnapshotFingerprint)
            try await sameCoord.closeForGood()
        }
    }

    @MainActor
    func testInterruptedMigrationDetectsEqualRowCountDivergentStoreByContentFingerprint() async throws {
        let harness = try ContainerHarness()
        let groupDir = try harness.makeGroupDirectory("group-equal-count-diverge")
        let groupId = "group.io.github.creasybear.goose.DIVERGE"
        harness.setAppGroup(.init(id: groupId, directory: groupDir))

        let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)

        // Seed two stores with IDENTICAL schema version, IDENTICAL application_id (1 mutation), and IDENTICAL table counts,
        // but different persisted dose content.
        let privateDose = try DoseEvent("dose-alpha", "caffeine", "Caffeine", 200, 1_795_060_000, 5.0, doseAmount: 200, doseUnit: .mg)
        let groupDose = try DoseEvent("dose-beta", "l_theanine", "L-Theanine", 150, 1_795_060_000, 1.2, doseAmount: 150, doseUnit: .mg)
        _ = try await Self.seedJournal(at: privateJournal, doses: [privateDose])
        _ = try await Self.seedJournal(at: groupJournal, doses: [groupDose])

        let privateIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: privateJournal))
        let groupIdentity = try XCTUnwrap(JournalContainerResolver.verifiedSnapshotIdentity(at: groupJournal))
        XCTAssertEqual(privateIdentity.userVersion, groupIdentity.userVersion)
        XCTAssertEqual(privateIdentity.applicationId, groupIdentity.applicationId)
        XCTAssertEqual(privateIdentity.rowCounts, groupIdentity.rowCounts)
        XCTAssertNotEqual(privateIdentity.fingerprint, groupIdentity.fingerprint)

        // Case A (before private deletion): promoted marker points to privateIdentity's fingerprint,
        // while App Group holds the divergent equal-count store -> MUST hold at .twoJournalsFound and keep both files untouched.
        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: groupId,
            snapshotFingerprint: privateIdentity.fingerprint,
            migratedSnapshotFingerprint: privateIdentity.fingerprint
        ).write(to: harness.privateDir)

        let beforeDeleteCoord = harness.makeCoordinator()
        let beforeDeleteStatus = await beforeDeleteCoord.resolvedLiveDataPresence()
        guard case .journalShut(let twoHold) = beforeDeleteStatus else {
            XCTFail("Expected .journalShut for divergent equal-count stores before private deletion, got \(beforeDeleteStatus)")
            return
        }
        XCTAssertEqual(twoHold.title, "Two dose journals found")
        XCTAssertTrue(FileManager.default.fileExists(atPath: privateJournal.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: groupJournal.path))
        try await beforeDeleteCoord.closeForGood()

        // Case B (after private deletion): private file is gone while App Group holds the divergent equal-count store
        // whose fingerprint does not match migratedSnapshotFingerprint -> MUST hold at .previousJournalUnreachable.
        for suffix in ["", "-wal", "-shm", "-journal"] {
            try? FileManager.default.removeItem(atPath: privateJournal.path + suffix)
        }
        let afterDeleteCoord = harness.makeCoordinator()
        let afterDeleteStatus = await afterDeleteCoord.resolvedLiveDataPresence()
        guard case .journalShut(let mismatchHold) = afterDeleteStatus else {
            XCTFail("Expected .journalShut for divergent equal-count store after private deletion, got \(afterDeleteStatus)")
            return
        }
        XCTAssertEqual(mismatchHold.title, "Previous dose journal cannot be reached")
        try await afterDeleteCoord.closeForGood()
    }

    // MARK: - Phase 4 Blocker R2: Protected Private Marker, Pending First-Write Empty Guard & Evidence Probe Errors

    @MainActor
    func testProtectedPrivateMarkerHoldsOnMissingFreshEmptyMismatchedOrOrphanPrivateFileWhenGroupAbsentOrNewlyGranted() async throws {
        let harness = try ContainerHarness(group: nil)
        let privateJournal = harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName)

        // 1. Establish a real populated private-only installation and capture its durable marker.
        let initialCoord = harness.makeCoordinator()
        let initialPresence = await initialCoord.resolvedLiveDataPresence()
        XCTAssertEqual(initialPresence, .empty)
        _ = try await initialCoord.log(
            GooseDoseRecord(id: "private-anchor-dose", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: 1_795_070_000)
        )
        let originalMarker = try XCTUnwrap(try JournalContainerMarker.read(in: harness.privateDir))
        XCTAssertEqual(originalMarker.containerKind, .private)
        XCTAssertNil(originalMarker.groupId)
        XCTAssertTrue(originalMarker.populated)
        XCTAssertFalse(originalMarker.writeIntentPending)
        XCTAssertNotNil(originalMarker.snapshotFingerprint)
        try await initialCoord.closeForGood()

        func removePrivateFiles() {
            for suffix in ["", "-wal", "-shm", "-journal"] {
                try? FileManager.default.removeItem(atPath: privateJournal.path + suffix)
            }
        }

        // Arm A: Private DB missing + App Group absent -> JournalHoldPage, marker unchanged, no fresh DB.
        removePrivateFiles()
        harness.setAppGroup(nil)
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when protected private DB is missing (group absent), got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            Self.assertNoJargon(in: hold)
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            try await coord.closeForGood()
        }

        // Arm B: Private DB missing + App Group newly granted (empty) -> JournalHoldPage, marker unchanged, NO fresh DB in either container.
        let newlyGrantedDir = try harness.makeGroupDirectory("group-newly-granted-r2")
        let newlyGrantedId = "group.io.github.creasybear.goose.R2GRANTED"
        let newlyGrantedJournal = newlyGrantedDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
        harness.setAppGroup(.init(id: newlyGrantedId, directory: newlyGrantedDir))
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when protected private DB is missing and App Group is newly granted, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            Self.assertNoJargon(in: hold)
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: newlyGrantedJournal.path))
            try await coord.closeForGood()
        }

        // Arm C: Private DB reset to a fresh revision-zero empty SQLite DB + App Group absent -> JournalHoldPage, marker unchanged.
        do {
            let freshEmpty = try SqliteBiohackStore(path: privateJournal.path, zone: .utc, clock: { 1_795_071_000 }, observesSuspensionNotifications: false)
            let freshRev = try await freshEmpty.journalRevision()
            XCTAssertEqual(freshRev, 0)
            try await freshEmpty.close()
        }
        harness.setAppGroup(nil)
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when protected private DB is reset to revision-zero empty (group absent), got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            try await coord.closeForGood()
        }

        // Arm D: Private DB reset to a fresh revision-zero empty SQLite DB + App Group newly granted -> JournalHoldPage, marker unchanged, no group DB.
        harness.setAppGroup(.init(id: newlyGrantedId, directory: newlyGrantedDir))
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when protected private DB is reset to revision-zero empty (group newly granted), got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: newlyGrantedJournal.path))
            try await coord.closeForGood()
        }

        // Arm E: Private DB replaced by a different populated DB (fingerprint mismatch) + App Group newly granted -> hold, no migration, no group DB.
        removePrivateFiles()
        let substitutedDose = try DoseEvent("substituted-dose", "caffeine", "Caffeine", 100, 1_795_072_000, 5.0, doseAmount: 100, doseUnit: .mg)
        _ = try await Self.seedJournal(at: privateJournal, doses: [substitutedDose])
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when protected private DB fingerprint does not match recorded marker, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: newlyGrantedJournal.path))
            try await coord.closeForGood()
        }

        // Arm F: Orphan SQLite sidecars (-shm / -wal without main DB) -> hold, marker unchanged, no fresh DB created.
        removePrivateFiles()
        try Data(repeating: 0x5A, count: 64).write(to: URL(fileURLWithPath: privateJournal.path + "-shm"))
        do {
            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut on orphan private -shm sidecar without main DB, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Previous dose journal cannot be reached")
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), originalMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: privateJournal.path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: newlyGrantedJournal.path))
            try await coord.closeForGood()
        }
    }

    @MainActor
    func testPendingFirstAppGroupWriteEmptyOrMissingAndUnreadableEvidenceDirectoryHold() async throws {
        // Arm 1 & 2: Pending first App Group write (`writeIntentPending == true, populated == false`) with missing or
        // fresh-empty revision-0 App Group DB -> JournalHoldPage, marker unchanged.
        do {
            let harness = try ContainerHarness()
            let groupDir = try harness.makeGroupDirectory("group-pending-first-write")
            let groupId = "group.io.github.creasybear.goose.FIRSTWRITE"
            let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupId, directory: groupDir))

            let pendingMarker = JournalContainerMarker(
                containerKind: .appGroup,
                groupId: groupId,
                populated: false,
                writeIntentPending: true
            )
            try pendingMarker.write(to: harness.privateDir)

            // 1a. Missing App Group DB file -> hold, marker unchanged, no fresh DB created.
            let missingCoord = harness.makeCoordinator()
            let missingStatus = await missingCoord.resolvedLiveDataPresence()
            guard case .journalShut(let missingHold) = missingStatus else {
                XCTFail("Expected .journalShut for pending first App Group write with missing DB, got \(missingStatus)")
                return
            }
            XCTAssertEqual(missingHold.title, "Previous dose journal cannot be reached")
            Self.assertNoJargon(in: missingHold)
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), pendingMarker)
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupJournal.path))
            try await missingCoord.closeForGood()

            // 1b. Fresh-empty revision-zero App Group DB -> hold, marker unchanged.
            let emptyStore = try SqliteBiohackStore(path: groupJournal.path, zone: .utc, clock: { 1_795_080_000 }, observesSuspensionNotifications: false)
            let emptyRev = try await emptyStore.journalRevision()
            XCTAssertEqual(emptyRev, 0)
            try await emptyStore.close()

            let emptyCoord = harness.makeCoordinator()
            let emptyStatus = await emptyCoord.resolvedLiveDataPresence()
            guard case .journalShut(let emptyHold) = emptyStatus else {
                XCTFail("Expected .journalShut for pending first App Group write with revision-zero empty DB, got \(emptyStatus)")
                return
            }
            XCTAssertEqual(emptyHold.title, "Previous dose journal cannot be reached")
            XCTAssertEqual(try JournalContainerMarker.read(in: harness.privateDir), pendingMarker)
            try await emptyCoord.closeForGood()
        }

        // Arm 3: Unreadable evidence directory (`privateDir/Goose` chmod 000) with no container marker ->
        // probe error propagates as JournalHoldPage instead of being swallowed as absence and opening an empty DB.
        do {
            let harness = try ContainerHarness()
            let groupDir = try harness.makeGroupDirectory("group-unreadable-evidence")
            let groupId = "group.io.github.creasybear.goose.EVIDENCEERR"
            let groupJournal = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName)
            harness.setAppGroup(.init(id: groupId, directory: groupDir))

            let gooseDir = harness.privateDir.appendingPathComponent("Goose", isDirectory: true)
            try FileManager.default.createDirectory(at: gooseDir, withIntermediateDirectories: true)
            try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: gooseDir.path)
            defer {
                try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: gooseDir.path)
            }

            let coord = harness.makeCoordinator()
            let status = await coord.resolvedLiveDataPresence()
            guard case .journalShut(let hold) = status else {
                XCTFail("Expected .journalShut when private evidence directory cannot be probed, got \(status)")
                return
            }
            XCTAssertEqual(hold.title, "Dose journal check stopped")
            Self.assertNoJargon(in: hold)
            XCTAssertNil(try JournalContainerMarker.read(in: harness.privateDir))
            XCTAssertFalse(FileManager.default.fileExists(atPath: groupJournal.path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: harness.privateDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path))
            try await coord.closeForGood()
        }
    }
}
