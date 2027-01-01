#!/usr/bin/env python3
"""Self-test for `ios_source_guard.py`: one passing and one failing synthetic tree per rule."""

from __future__ import annotations

import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import ios_source_guard as guard


class IosSourceGuardTest(unittest.TestCase):
    def scan(self, files: dict) -> list:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel, body in files.items():
                path = root / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(textwrap.dedent(body), encoding="utf-8")
            return guard.scan(root)["violations"]

    def rules(self, files: dict) -> list:
        return [(v["rule"], v["file"], v["line"]) for v in self.scan(files)]

    def test_empty_tree_passes(self) -> None:
        self.assertEqual(self.scan({"README.md": "x"}), [])

    def test_spi_imports_fail_in_packages_and_ios_apps(self) -> None:
        app = "noop-android/GooseiOSWidget/Widget.swift"
        package = "noop-android/Packages/Other/Tests/OtherTests/Import.swift"
        self.assertEqual(self.rules({
            app: "import WidgetKit\n\n@_spi(Leak) import Other\n",
            package: "// Test target\n@_spi(Leak)\n@testable import Other\n",
        }), [("IOS7", app, 3), ("IOS7", package, 2)])

    def test_spi_comments_strings_and_non_import_attributes_pass(self) -> None:
        self.assertEqual(self.rules({
            "noop-android/Packages/Other/Sources/Documented.swift": '''
                // @_spi(Leak) import Other
                /* @_spi(Leak) import Other */
                let example = #"Do not write "@_spi(Leak) import Other""#
                @_spi(Existing) public struct Documented {}
                import Other
            ''',
        }), [])

    def test_every_warning_suppression_fails_at_flag_line(self) -> None:
        legacy = "noop-android/Packages/NoopCoreJNI/Package.swift"
        other = "noop-android/android/bridge/Package.swift"
        first = 'let settings: [SwiftSetting] = [.unsafeFlags(["-suppress-warnings"], .when(platforms: [.iOS]))]\n'
        extra = 'let settings2: [SwiftSetting] = [.unsafeFlags(\n    ["-O", #"-suppress-warnings"#]\n)]\n'
        self.assertEqual(self.rules({legacy: first}), [("IOS8", legacy, 1)])
        self.assertCountEqual(self.rules({legacy: first, other: extra}), [("IOS8", legacy, 1), ("IOS8", other, 2)])
        self.assertEqual(self.rules({legacy: first + extra}), [("IOS8", legacy, 1), ("IOS8", legacy, 3)])
        self.assertEqual(self.rules({other: extra}), [("IOS8", other, 2)])

    def test_multiline_warning_literal_reports_its_content_line(self) -> None:
        rel = "noop-android/Packages/Other/Package.swift"
        text = '''\
            let settings: [SwiftSetting] = [.unsafeFlags(["""
                -suppress-warnings
                """])]
        '''
        self.assertEqual(self.rules({rel: text}), [("IOS8", rel, 2)])

    def test_optimization_flags_and_warning_suppression_examples_pass(self) -> None:
        self.assertEqual(self.rules({
            "noop-android/Packages/Other/Package.swift": '''
                let label = "-suppress-warnings"
                // .unsafeFlags(["-suppress-warnings"])
                let settings: [SwiftSetting] = [
                    .unsafeFlags(["-O" /* "-suppress-warnings" */])
                ]
            ''',
        }), [])

    # Rule 1
    def test_rule1_grdb_read_in_main_actor_type_fails(self) -> None:
        src = """\
        import GRDB

        @MainActor
        final class TodayModel {
            func load() throws {
                let rows = try dbPool.read { db in try Row.fetchAll(db, sql: "SELECT 1") }
            }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/TodayModel.swift": src})
        self.assertEqual(found, [("IOS1", "noop-android/GooseiOS/App/TodayModel.swift", 6)] * 2)

    def test_rule1_store_write_in_view_fails(self) -> None:
        src = """\
        struct DoseRow: View {
            var body: some View {
                Button("Taken") { biohackStore.insertDose(dose) }
            }
        }
        """
        self.assertEqual([r for r, _, _ in self.rules({"noop-android/GooseiOS/Screens/DoseRow.swift": src})], ["IOS1"])

    def test_rule1_off_main_actor_and_comments_pass(self) -> None:
        src = """\
        actor BiohackStore {
            func doses() throws -> [Row] { try dbPool.read { db in try Row.fetchAll(db, sql: "SELECT 1") } }
        }

        struct DoseRow: View {
            // dbPool.read { } belongs in the store, not here
            let title = "dbQueue.write"
            var body: some View { Text(title) }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOSShared/Store.swift": src}), [])

    def test_rule1_awaited_actor_store_call_passes(self) -> None:
        src = """\
        @MainActor
        final class DoseModel {
            func taken(_ dose: Dose) {
                Task { await biohackStore.save(dose) }
                Task { try await self.biohackStore.insertDose(dose) }
            }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/DoseModel.swift": src}), [])

    def test_rule1_sync_store_call_and_awaited_grdb_fail(self) -> None:
        src = """\
        @MainActor
        final class DoseModel {
            func taken(_ dose: Dose) throws {
                try biohackStore.save(dose)
                Task { try await dbPool.write { db in try dose.insert(db) } }
            }
        }
        """
        self.assertEqual(self.rules({"noop-android/GooseiOS/App/DoseModel.swift": src}),
                         [("IOS1", "noop-android/GooseiOS/App/DoseModel.swift", 4),
                          ("IOS1", "noop-android/GooseiOS/App/DoseModel.swift", 5)])

    # Rule 2
    def test_rule2_timeline_without_paused_fails(self) -> None:
        src = """\
        struct Field: View {
            var body: some View {
                TimelineView(.animation(minimumInterval: nil)) { ctx in Canvas { _, _ in } }
            }
        }
        """
        self.assertEqual(self.rules({"noop-android/GooseiOS/Design/Field.swift": src}),
                         [("IOS2", "noop-android/GooseiOS/Design/Field.swift", 3)])

    def test_rule2_timeline_with_paused_across_lines_passes(self) -> None:
        src = """\
        struct Field: View {
            var body: some View {
                TimelineView(.animation(minimumInterval: nil,
                                        paused: !isActive)) { ctx in Canvas { _, _ in } }
            }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/Design/Field.swift": src}), [])

    # Rule 3
    def test_rule3_uppercase_ids_fail(self) -> None:
        yml = """\
        targets:
          GooseiOS:
            settings:
              PRODUCT_BUNDLE_IDENTIFIER: io.github.CreasyBear.goose
        """
        ent = """\
        <plist version="1.0"><dict>
          <key>com.apple.security.application-groups</key>
          <array>
            <string>group.io.github.CreasyBear.goose</string>
          </array>
        </dict></plist>
        """
        plist = """\
        <plist version="1.0"><dict>
          <key>AppGroupIdentifier</key>
          <string>group.$(BUNDLE_ID_PREFIX).Goose</string>
        </dict></plist>
        """
        source = '{"apps": [{"bundleIdentifier": "io.github.creasybear.Goose"}]}'
        found = self.rules({
            "noop-android/GooseiOS.yml": yml,
            "noop-android/GooseiOS/GooseiOS.entitlements": ent,
            "noop-android/GooseiOS/Info.plist": plist,
            "altstore-source.json": source,
        })
        self.assertEqual(sorted(found), sorted([
            ("IOS3", "noop-android/GooseiOS.yml", 4),
            ("IOS3", "noop-android/GooseiOS/GooseiOS.entitlements", 4),
            ("IOS3", "noop-android/GooseiOS/Info.plist", 3),
            ("IOS3", "altstore-source.json", 1),
        ]))

    def test_rule3_lowercase_ids_and_macros_pass(self) -> None:
        yml = """\
        targets:
          GooseiOS:
            settings:
              PRODUCT_BUNDLE_IDENTIFIER: $(BUNDLE_ID_PREFIX).goose
            entitlements:
              properties:
                com.apple.security.application-groups:
                  - group.io.github.creasybear.goose
        """
        plist = """\
        <plist version="1.0"><dict>
          <key>AppGroupIdentifier</key>
          <string>$(APP_GROUP_IDENTIFIER)</string>
          <key>CFBundleDisplayName</key>
          <string>Goose</string>
        </dict></plist>
        """
        source = '{"name": "Goose", "apps": [{"name": "Goose", "bundleIdentifier": "io.github.creasybear.goose"}]}'
        self.assertEqual(self.scan({
            "noop-android/GooseiOS.yml": yml,
            "noop-android/GooseiOSWidgets/Info.plist": plist,
            "noop-android/altstore-source.json": source,
        }), [])

    def test_rule3_uppercase_yml_list_item_fails(self) -> None:
        yml = """\
        com.apple.security.application-groups:
          - group.io.github.creasybear.goose
          - group.io.github.CreasyBear.goose
        """
        self.assertEqual(self.rules({"noop-android/GooseiOSWidgets.yml": yml}),
                         [("IOS3", "noop-android/GooseiOSWidgets.yml", 3)])

    # Rule 4
    def test_rule4_forbidden_imports_and_apis_fail(self) -> None:
        src = """\
        import Foundation
        @preconcurrency import Combine
        import struct SwiftUI.Color
        import os.log
        import OSLog

        let zone = TimeZone.current
        let url = Bundle.module.url(forResource: "c", withExtension: "json")
        """
        found = self.rules({"noop-android/Packages/GooseBiohack/Sources/GooseBiohack/Bad.swift": src})
        self.assertEqual([line for _, _, line in found], [2, 3, 4, 5, 7, 8])

    def test_rule4_grdb_allowed_in_biohack_but_not_app_state(self) -> None:
        src = "import GRDB\n"
        found = self.rules({
            "noop-android/Packages/GooseBiohack/Sources/GooseBiohack/Store.swift": src,
            "noop-android/Packages/GooseAppState/Sources/GooseAppState/Snapshot.swift": src,
        })
        self.assertEqual(found, [("IOS4", "noop-android/Packages/GooseAppState/Sources/GooseAppState/Snapshot.swift", 1)])

    def test_rule4_clean_package_and_tests_pass(self) -> None:
        src = """\
        import Foundation
        import StrandCore
        import Foundation.NSDate
        // import os / OSLog stay out: logging is the host's job; Calendar.current is never read either.
        // TimeZone.current is never read here; the host pushes HostTimeZone.
        public func zone(_ host: TimeZone) -> TimeZone { host }
        public func cal(_ host: TimeZone) -> Calendar { var c = Calendar(identifier: .gregorian); c.timeZone = host; return c }
        let note = "Calendar.current"
        """
        self.assertEqual(self.scan({
            "noop-android/Packages/GooseAppState/Sources/GooseAppState/Zone.swift": src,
            "noop-android/Packages/GooseAppState/Tests/GooseAppStateTests/UI.swift": "import SwiftUI\n",
        }), [])

    # Rule 5
    def test_rule5_debug_configuration_fails(self) -> None:
        script = """\
        #!/usr/bin/env bash
        xcodebuild -scheme GooseiOS -configuration Debug -sdk iphoneos build
        """
        workflow = """\
        jobs:
          ipa:
            steps:
              - run: xcodebuild -configuration "Debug" archive && zip -r goose.ipa Payload
        """
        found = self.rules({"scripts/ios_package_unsigned.sh": script, ".github/workflows/ios.yml": workflow})
        self.assertEqual(sorted(found), [("IOS5", ".github/workflows/ios.yml", 4), ("IOS5", "scripts/ios_package_unsigned.sh", 2)])

    def test_rule5_release_and_non_ipa_debug_pass(self) -> None:
        script = """\
        #!/usr/bin/env bash
        # never -configuration Debug: get-task-allow breaks SideStore re-sign
        xcodebuild -scheme GooseiOS -configuration Release -sdk iphoneos build
        zip -r goose.ipa Payload
        """
        tests = "xcodebuild test -configuration Debug -scheme GooseiOS\n"
        self.assertEqual(self.scan({"scripts/ios_package_unsigned.sh": script, "scripts/ios_screenshots.sh": tests}), [])

    # D32 follow-ups (review-R6-01b1.md §2), one failing and one passing fixture each.
    def test_d32_1_plain_import_os_fails(self) -> None:
        src = "import Foundation\nimport os\nlet log = Logger(subsystem: \"g\", category: \"c\")\n#if canImport(os)\nimport os\n#endif\n"
        self.assertEqual([line for _, _, line in self.rules(
            {"noop-android/Packages/GooseBiohack/Sources/GooseBiohack/Log.swift": src})], [2, 5])

    def test_d32_1_os_prefixed_modules_pass(self) -> None:
        src = "import Foundation\nimport ossify\nimport OSKit\n"
        self.assertEqual(self.scan({"noop-android/Packages/GooseBiohack/Sources/GooseBiohack/Ok.swift": src}), [])

    def test_d32_2_implicit_current_calendar_and_autoupdating_fail(self) -> None:
        src = """\
        let a = Calendar.current
        let b = Calendar .autoupdatingCurrent
        let c = TimeZone.autoupdatingCurrent
        let d: TimeZone = .current
        var e: TimeZone = .autoupdatingCurrent
        let f: Calendar = .current
        let g = TimeZone.current
        """
        found = self.rules({"noop-android/Packages/GooseAppState/Sources/GooseAppState/Clock.swift": src})
        self.assertEqual([line for _, _, line in found], [1, 2, 3, 4, 5, 6, 7])

    def test_d32_2_injected_zone_passes(self) -> None:
        src = """\
        public struct Clock { public let zone: TimeZone; public var calendar: Calendar }
        let utc = TimeZone(identifier: "UTC")!
        let shown: TimeZone = .gmt
        let currentDay = clock.current
        """
        self.assertEqual(self.scan({"noop-android/Packages/GooseAppState/Sources/GooseAppState/Clock.swift": src}), [])

    def test_d32_3_extension_of_main_actor_type_in_other_file_fails(self) -> None:
        model = """\
        @MainActor
        final class TodayModel {}
        struct DoseRow: View { var body: some View { EmptyView() } }
        class PairController: UIViewController {}
        """
        ext = """\
        extension TodayModel {
            func load() throws { try dbPool.read { db in 1 } }
        }
        extension DoseRow {
            func save() { biohackStore.insertDose(dose) }
        }
        extension PairController {
            func load() throws { try pool.read { db in 1 } }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/TodayModel.swift": model,
                            "noop-android/GooseiOS/App/TodayModel+Load.swift": ext})
        self.assertEqual(found, [("IOS1", "noop-android/GooseiOS/App/TodayModel+Load.swift", n) for n in (2, 5, 8)])

    def test_d32_3_extension_of_plain_type_passes(self) -> None:
        model = "final class Loader {}\nactor BiohackStore {}\n"
        ext = """\
        extension Loader {
            func load() throws { try dbPool.read { db in 1 } }
        }
        extension BiohackStore {
            func doses() throws -> Int { try pool.read { db in try Row.fetchCount(db) } }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/Loader.swift": model,
                                    "noop-android/GooseiOS/App/Loader+Load.swift": ext}), [])

    def test_d32_4_any_pool_name_multiline_execute_and_fetch_variants_fail(self) -> None:
        src = """\
        @MainActor final class DoseModel {
            func a() throws { try pool
                .read { db in 1 } }
            func b() throws { try store.writer.writeWithoutTransaction { db in
                try db.execute(sql: "DELETE FROM dose") } }
            func c() throws { _ = try Dose.fetchCount(db); _ = try Dose.fetchSet(db); _ = try Dose.fetchCursor(db) }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/DoseModel.swift": src})
        self.assertEqual([line for _, _, line in found], [2, 4, 5, 6, 6, 6])

    def test_d32_4_same_calls_in_actor_pass(self) -> None:
        src = """\
        actor DoseStore {
            func a() throws { try pool
                .read { db in 1 } }
            func c() throws { try db.execute(sql: "x"); _ = try Dose.fetchCount(db) }
        }
        @MainActor final class DoseModel {
            func c() async { _ = await doseStore.count() }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/DoseStore.swift": src}), [])

    def test_d32_5_bundle_id_prefix_and_case_insensitive_keys_fail(self) -> None:
        yml = """\
        options:
          bundleIdPrefix: io.github.CreasyBear
        """
        plist = """\
        <plist version="1.0"><dict>
          <key>CFBundleIdentifier</key>
          <string>io.github.creasybear.Goose</string>
          <key>ALTAppGroups</key>
          <array><string>group.io.github.creasybear.Goose</string></array>
        </dict></plist>
        """
        found = self.rules({"noop-android/GooseiOS.yml": yml, "noop-android/GooseiOS/Resources/Info.plist": plist})
        self.assertEqual(sorted(found), [("IOS3", "noop-android/GooseiOS.yml", 2),
                                         ("IOS3", "noop-android/GooseiOS/Resources/Info.plist", 3),
                                         ("IOS3", "noop-android/GooseiOS/Resources/Info.plist", 5)])

    def test_rule3_xcconfig_prefix_and_group(self) -> None:
        bad = "BUNDLE_ID_PREFIX = io.github.CreasyBear\nAPP_GROUP_ID = group.$(BUNDLE_ID_PREFIX).goose\n"
        good = "BUNDLE_ID_PREFIX = io.github.creasybear // owner prefix\nAPP_GROUP_ID = group.$(BUNDLE_ID_PREFIX).goose\n"
        self.assertEqual(self.rules({"noop-android/Config/Goose.xcconfig": bad}),
                         [("IOS3", "noop-android/Config/Goose.xcconfig", 1)])
        self.assertEqual(self.scan({"noop-android/Config/Goose.xcconfig": good}), [])

    def test_d32_5_lowercase_prefix_and_macro_plist_pass(self) -> None:
        yml = "options:\n  bundleIdPrefix: io.github.creasybear\n"
        plist = "<plist><dict><key>CFBundleIdentifier</key><string>$(PRODUCT_BUNDLE_IDENTIFIER)</string></dict></plist>"
        self.assertEqual(self.scan({"noop-android/GooseiOS.yml": yml,
                                    "noop-android/GooseiOS/Resources/Info.plist": plist}), [])

    def test_d32_6_literal_paused_false_fails(self) -> None:
        src = """\
        struct Field: View {
            var body: some View {
                TimelineView(.animation(minimumInterval: nil, paused: false)) { _ in Canvas { _, _ in } }
            }
        }
        """
        self.assertEqual(self.rules({"noop-android/GooseiOS/Design/Field.swift": src}),
                         [("IOS2", "noop-android/GooseiOS/Design/Field.swift", 3)])

    def test_d32_6_gated_paused_passes(self) -> None:
        src = """\
        struct Field: View {
            var body: some View {
                TimelineView(.animation(minimumInterval: nil, paused: reduceMotion || scenePhase != .active)) { _ in
                    Canvas { _, _ in }
                }
            }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/Design/Field.swift": src}), [])


    # D40 F4 (review-R6-04a §2): G1-G5 and the Rule 3 bundleIdPrefix limit
    def test_d40_g1_dollar0_execute_in_main_actor_fails(self) -> None:
        src = """\
        @MainActor final class DoseModel {
            func wipe() throws { try pool.write { try $0.execute(sql: "DELETE FROM dose") } }
        }
        """
        self.assertEqual(self.rules({"noop-android/GooseiOS/App/DoseModel.swift": src}),
                         [("IOS1", "noop-android/GooseiOS/App/DoseModel.swift", 2)])

    def test_d40_g1_dollar0_execute_in_actor_passes(self) -> None:
        src = """\
        actor DoseStore {
            func wipe() throws { try pool.write { try $0.execute(sql: "DELETE FROM dose") } }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/DoseStore.swift": src}), [])

    def test_d40_g2_main_actor_func_closure_and_run_in_plain_type_fail(self) -> None:
        src = """\
        final class Loader {
            @MainActor func load() throws -> Int {
                try pool.read { db in try Dose.fetchCount(db) }
            }
            @MainActor
            private static func purge() throws { try dbQueue.write { db in } }
            func later() {
                Task { @MainActor in _ = try? Dose.fetchAll(db) }
                Task { await MainActor.run { _ = try? Dose.fetchOne(db) } }
            }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/Loader.swift": src})
        self.assertEqual([line for _, _, line in found], [3, 3, 6, 8, 9])

    def test_d40_g2_plain_and_nonisolated_funcs_pass(self) -> None:
        src = """\
        final class Loader {
            func load() throws -> Int { try pool.read { db in try Dose.fetchCount(db) } }
            nonisolated func purge() throws { try dbQueue.write { db in } }
            @MainActor func show() { title = "@MainActor func x() { dbQueue.write { db in } }" }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/Loader.swift": src}), [])

    def test_d40_g3_g4_host_formatter_and_nstimezone_fail(self) -> None:
        src = """\
        let f = DateFormatter()
        let g = DateFormatter ( )
        let z = NSTimeZone.local
        let y = NSTimeZone . system
        let x = NSTimeZone.default
        """
        for package in ("GooseBiohack", "GooseAppState"):
            rel = f"noop-android/Packages/{package}/Sources/{package}/Clock.swift"
            self.assertEqual([line for _, _, line in self.rules({rel: src})], [1, 2, 3, 4, 5])

    def test_d40_g3_g4_explicit_zone_formatting_passes(self) -> None:
        src = """\
        let iso = ISO8601DateFormatter()
        let z = NSTimeZone(name: "UTC")
        let s = date.formatted(Date.ISO8601FormatStyle(timeZone: zone))
        // DateFormatter() and NSTimeZone.local live in the app, never here
        """
        rel = "noop-android/Packages/GooseBiohack/Sources/GooseBiohack/Clock.swift"
        self.assertEqual(self.scan({rel: src}), [])

    def test_d40_g5_function_reference_grdb_call_fails(self) -> None:
        src = """\
        struct DoseCount: View {
            var body: some View { Text("doses") }
            func purge() { try? store.writer.writeWithoutTransaction(wipe) }
        }
        """
        found = self.rules({"noop-android/GooseiOS/Screens/DoseCount.swift": src})
        self.assertEqual([(r, line) for r, _, line in found], [("IOS1", 3)])
        src2 = """\
        @MainActor final class DoseModel {
            func count() throws -> Int { try pool.read(countDoses) }
            func purge() throws { try pool . unsafeRead ( wipe ) }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/DoseModel.swift": src2})
        self.assertEqual([line for _, _, line in found], [2, 3])

    def test_d40_g5_function_reference_off_main_and_named_fetch_helpers_pass(self) -> None:
        src = """\
        actor DoseStore {
            func count() throws -> Int { try pool.read(countDoses) }
        }
        @MainActor final class HealthModel {
            func load() async {
                _ = await Self.fetchWorkoutHeartRate(for: workout, store: store)
                _ = try? await reader.read(for: day, limit: 10)
            }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/DoseStore.swift": src}), [])

    def test_d40_rule3_prefix_requires_explicit_target_ids_fails(self) -> None:
        yml = """\
        name: Goose
        options:
          bundleIdPrefix: io.github.creasybear
        targets:
          GooseiOS:
            type: application
            settings:
              base:
                PRODUCT_BUNDLE_IDENTIFIER: $(BUNDLE_ID_PREFIX).goose
          GooseiOSWidgets:
            type: app-extension
            settings:
              base:
                PRODUCT_NAME: GooseiOSWidgets
        schemes:
          GooseiOS:
            build: {}
        """
        self.assertEqual(self.rules({"noop-android/GooseiOS.yml": yml}),
                         [("IOS3", "noop-android/GooseiOS.yml", 10)])

    def test_d40_rule3_prefix_with_explicit_ids_or_no_prefix_passes(self) -> None:
        with_ids = """\
        options:
          bundleIdPrefix: io.github.creasybear
        targets:
          GooseiOS:
            settings:
              base:
                PRODUCT_BUNDLE_IDENTIFIER: $(BUNDLE_ID_PREFIX).goose
          GooseiOSWidgets:
            settings:
              PRODUCT_BUNDLE_IDENTIFIER: io.github.creasybear.goose.widgets
        """
        no_prefix = """\
        targets:
          GooseiOS:
            type: application
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS.yml": with_ids}), [])
        self.assertEqual(self.scan({"noop-android/GooseiOS.yml": no_prefix}), [])

    # review-R6-04a2 #3 and #5
    def test_r04a2_bodiless_main_actor_requirement_before_actor_passes(self) -> None:
        src = """\
        protocol Loader {
            @MainActor func refresh()
        }
        actor DoseStore {
            func count() throws -> Int { try pool.read { db in try Dose.fetchCount(db) } }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/Loader.swift": src}), [])

    def test_r04a2_in_database_and_reentrant_sinks_in_main_actor_fail(self) -> None:
        src = """\
        @MainActor final class DoseModel {
            func a() throws { try dbQueue.inDatabase { try Dose.deleteAll($0) } }
            func b() throws { _ = try dbQueue.unsafeReentrantRead { db in 1 } }
            func c() throws { try dbQueue.unsafeReentrantWrite { try dose.insert($0) } }
        }
        """
        found = self.rules({"noop-android/GooseiOS/App/DoseModel.swift": src})
        self.assertEqual([(r, line) for r, _, line in found], [("IOS1", 2), ("IOS1", 3), ("IOS1", 4)])

    def test_r04a2_in_database_and_reentrant_sinks_in_actor_pass(self) -> None:
        src = """\
        actor DoseStore {
            func a() throws { try dbQueue.inDatabase { try Dose.deleteAll($0) } }
            func c() throws { try dbQueue.unsafeReentrantWrite { try dose.insert($0) } }
        }
        """
        self.assertEqual(self.scan({"noop-android/GooseiOS/App/DoseStore.swift": src}), [])

    def test_r04a2_locale_current_in_pure_packages_fails(self) -> None:
        src = "let l = Locale.current\nlet m = Locale . current\n"
        for package in ("GooseBiohack", "GooseAppState"):
            rel = f"noop-android/Packages/{package}/Sources/{package}/Copy.swift"
            self.assertEqual(self.rules({rel: src}), [("IOS4", rel, 1), ("IOS4", rel, 2)])

    def test_r04a2_explicit_locale_passes(self) -> None:
        src = 'let l = Locale(identifier: "en_US_POSIX")\n// Locale.current belongs to the app\n'
        rel = "noop-android/Packages/GooseAppState/Sources/GooseAppState/Copy.swift"
        self.assertEqual(self.scan({rel: src}), [])

    # Rule 6 (D43-3)
    BLE = "noop-android/GooseiOS/Transport/BLEManager.swift"
    BLE_SRC = """\
    final class BLEManager {
        public func send(_ command: WhoopCommand, payload: [UInt8] = [0x00],
                         writeType: CBCharacteristicWriteType = .withoutResponse) {
            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }
            if family == .whoop5 {
                p.writeValue(Data(puffin), for: ch, type: writeType)
                return
            }
            p.writeValue(Data(frame), for: ch, type: writeType)
        }

        public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
            let bondFrame = WhoopCommand.getBatteryLevel.frame(seq: seq, payload: [0x00])
            peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)
            if let hello = selectedModel.deviceFamily.clientHello {
                peripheral.writeValue(Data(hello), for: c, type: .withResponse)
            }
            // peripheral.writeValue(Data(x), for: c, type: .withResponse) in a comment is fine
        }
    }
    """

    def test_r04b_write_value_in_send_and_fixed_frames_passes(self) -> None:
        self.assertEqual(self.scan({self.BLE: self.BLE_SRC}), [])

    def test_r04b_write_value_outside_send_fails(self) -> None:
        src = self.BLE_SRC.replace("    public func peripheral", """\
        func renameStrap(_ name: String) {
            peripheral?.writeValue(Data(WhoopCommand.setAdvertisingNameHarvard.frame(seq: 1, payload: [])), for: ch, type: .withResponse)
        }

        public func peripheral""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 13)])

    def test_r04b_write_value_in_another_file_fails(self) -> None:
        rel = "noop-android/GooseiOS/Screens/More/StrapPanel.swift"
        src = """\
        struct StrapPanel {
            func ack() { peripheral.writeValue(Data(hello), for: ch, type: .withResponse) }
        }
        """
        self.assertEqual(self.rules({rel: src}), [("IOS6", rel, 2)])

    def test_r04b_fixed_frame_name_with_other_payload_fails(self) -> None:
        src = self.BLE_SRC.replace("Data(hello), for: c", "Data(hello + [23]), for: c")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 16)])

    def test_r04b_real_ble_manager_passes_rule6(self) -> None:
        path = guard.REPO_ROOT / self.BLE
        if path.is_file():
            self.assertEqual(guard.check_write_value(path.read_text(encoding="utf-8"), self.BLE), [])

    # D49-1 N1: the five bypasses R6-04b-check proved, each now caught.
    def test_n1_send_overload_helper_fails(self) -> None:
        src = self.BLE_SRC.replace("    public func peripheral", """\
        func send(raw: Data) {
            p.writeValue(raw, for: ch, type: .withResponse)
        }

        public func peripheral""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 13)])

    def test_n1_nested_send_fails(self) -> None:
        src = self.BLE_SRC.replace("    public func peripheral", """\
        func ackAll() {
            func send(_ command: WhoopCommand) { p.writeValue(Data(command.frame), for: ch, type: .withResponse) }
            send(.historicalDataResult)
        }

        public func peripheral""")
        inside_send = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            func raw(_ d: Data) { p.writeValue(d, for: ch, type: writeType) }
            if family == .whoop5 {""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 13)])
        self.assertEqual(self.rules({self.BLE: inside_send}), [("IOS6", self.BLE, 5)])

    def test_n1_method_reference_fails(self) -> None:
        src = self.BLE_SRC.replace("    public func peripheral", """\
        func sneak() {
            let w = p.writeValue
            w(Data([23]), ch, .withResponse)
        }

        public func peripheral""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 13)])

    def test_n1_implicit_self_write_value_fails(self) -> None:
        rel = "noop-android/GooseiOS/Transport/PeripheralRaw.swift"
        src = """\
        extension CBPeripheral {
            func raw(_ d: Data, _ c: CBCharacteristic) {
                writeValue(d, for: c, type: .withResponse)
            }
        }
        """
        self.assertEqual(self.rules({rel: src}), [("IOS6", rel, 3)])
        self.assertEqual(self.rules({self.BLE: self.BLE_SRC + src}), [("IOS6", self.BLE, 23)])

    def test_n1_shadowed_fixed_frame_name_fails(self) -> None:
        outside = self.BLE_SRC.replace("    public func peripheral", """\
        func replay() {
            let hello = WhoopCommand.historicalDataResult.frame(seq: 1, payload: [])
            peripheral.writeValue(Data(hello), for: c, type: .withResponse)
        }

        public func peripheral""")
        rebound = self.BLE_SRC.replace("            peripheral.writeValue(Data(bondFrame)", """\
            let hello = WhoopCommand.historicalDataResult.frame(seq: 1, payload: [])
            peripheral.writeValue(Data(bondFrame)""")
        self.assertEqual(self.rules({self.BLE: outside}), [("IOS6", self.BLE, 14)])
        self.assertEqual(self.rules({self.BLE: rebound}), [("IOS6", self.BLE, 17)])

    def test_n1_write_value_before_the_policy_check_fails(self) -> None:
        src = self.BLE_SRC.replace("            guard GooseBleSendPolicy", """\
            p.writeValue(Data(frame), for: ch, type: writeType)
            guard GooseBleSendPolicy""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 4)])

    # D50 N1: the four sibling bypasses R6-05a-check proved, each now caught.
    def test_d50_escaping_closure_after_the_gate_fails(self) -> None:
        stored = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            self.raw = { d in p.writeValue(d, for: ch, type: writeType) }
            if family == .whoop5 {""")
        trailing = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            DispatchQueue.main.async {
                p.writeValue(Data(frame), for: ch, type: writeType)
            }
            if family == .whoop5 {""")
        looped = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            for f in frames {
                p.writeValue(Data(f), for: ch, type: writeType)
            }
            if family == .whoop5 {""")
        self.assertEqual(self.rules({self.BLE: stored}), [("IOS6", self.BLE, 5)])
        self.assertEqual(self.rules({self.BLE: trailing}), [("IOS6", self.BLE, 6)])
        self.assertEqual(self.rules({self.BLE: looped}), [("IOS6", self.BLE, 6)])

    def test_d50_discarded_policy_check_fails(self) -> None:
        discarded = self.BLE_SRC.replace(
            "            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }",
            "            _ = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current)")
        no_return = self.BLE_SRC.replace(
            "            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }",
            "            if let reason = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) { log(reason) }")
        nested = self.BLE_SRC.replace(
            "            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }",
            "            if debug { guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return } }")
        if_let = self.BLE_SRC.replace(
            "            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }",
            """\
            if let reason = GooseBleSendPolicy.refusal(opcode: command.rawValue,
                                                       gates: .current) {
                log(reason)
                return
            }""")
        for src in (discarded, no_return, nested):
            self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 6), ("IOS6", self.BLE, 9)])
        self.assertEqual(self.scan({self.BLE: if_let}), [])

    def test_d50_loop_variable_named_like_a_fixed_frame_fails(self) -> None:
        src = self.BLE_SRC.replace("            // peripheral.writeValue(Data(x)", """\
            for hello in evil {
                peripheral.writeValue(Data(hello), for: c, type: .withResponse)
            }
            // peripheral.writeValue(Data(x)""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 16), ("IOS6", self.BLE, 19)])

    def test_d50_closure_parameter_named_like_a_fixed_frame_fails(self) -> None:
        src = self.BLE_SRC.replace("            // peripheral.writeValue(Data(x)", """\
            evil.forEach { bondFrame in peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse) }
            // peripheral.writeValue(Data(x)""")
        in_characteristic_loop = self.BLE_SRC.replace(
            "            let bondFrame = WhoopCommand.getBatteryLevel.frame(seq: seq, payload: [0x00])\n"
            "            peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)\n", """\
            for c in chars {
                let bondFrame = WhoopCommand.getBatteryLevel.frame(seq: seq, payload: [0x00])
                peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)
            }
""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 14), ("IOS6", self.BLE, 18)])
        self.assertEqual(self.scan({self.BLE: in_characteristic_loop}), [])

    # R6-05b-check N-a: the sibling bypasses, each now caught.
    def test_n_a_while_and_repeat_loops_fail(self) -> None:
        while_send = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            while more {
                p.writeValue(Data(frame), for: ch, type: writeType)
            }
            if family == .whoop5 {""")
        repeat_send = self.BLE_SRC.replace("            if family == .whoop5 {", """\
            repeat {
                p.writeValue(Data(frame), for: ch, type: writeType)
            } while more
            if family == .whoop5 {""")
        while_discover = self.BLE_SRC.replace("            peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)\n", """\
            while true {
                peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)
            }
""")
        self.assertEqual(self.rules({self.BLE: while_send}), [("IOS6", self.BLE, 6)])
        self.assertEqual(self.rules({self.BLE: repeat_send}), [("IOS6", self.BLE, 6)])
        self.assertEqual(self.rules({self.BLE: while_discover}), [("IOS6", self.BLE, 15)])

    def test_n_a_tuple_and_case_let_rebinding_fails(self) -> None:
        tuple = self.BLE_SRC.replace("            // peripheral.writeValue(Data(x)", """\
            let (hello, _) = (evil, 0)
            peripheral.writeValue(Data(hello), for: c, type: .withResponse)
            // peripheral.writeValue(Data(x)""")
        case_let = self.BLE_SRC.replace("            // peripheral.writeValue(Data(x)", """\
            switch evil {
            case let .some(bondFrame): peripheral.writeValue(Data(bondFrame), for: c, type: .withResponse)
            default: break
            }
            // peripheral.writeValue(Data(x)""")
        self.assertEqual(self.rules({self.BLE: tuple}), [("IOS6", self.BLE, 16), ("IOS6", self.BLE, 19)])
        self.assertEqual(self.rules({self.BLE: case_let}), [("IOS6", self.BLE, 14), ("IOS6", self.BLE, 19)])

    def test_n_a_gate_with_other_arguments_fails(self) -> None:
        for gate in ("            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .allowAll) == nil else { return }",
                     "            guard GooseBleSendPolicy.refusal(opcode: 0, gates: .current) == nil else { return }"):
            src = self.BLE_SRC.replace('            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }', gate)
            self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 6), ("IOS6", self.BLE, 9)])

    def test_n_a_gate_inside_if_directive_fails(self) -> None:
        src = self.BLE_SRC.replace('            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }', """\
            #if false
            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }
            #endif""")
        closed_before = self.BLE_SRC.replace('            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }', """\
            #if DEBUG
            log("send")
            #endif
""" + '            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }')
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 8), ("IOS6", self.BLE, 11)])
        self.assertEqual(self.scan({self.BLE: closed_before}), [])

    # R6-05b-check-R2 n-5: two more sibling bypasses, each now caught.
    def test_n5_gate_with_an_extra_argument_fails(self) -> None:
        forced = self.BLE_SRC.replace('            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }',
            "            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current, isVerifiedDisableWrite: true) == nil else { return }")
        real_shape = self.BLE_SRC.replace('            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }', """\
            let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(opcode: command.rawValue, payload: payload,
                                                                          disableRunInFlight: r22DisableRun != nil)
            if let reason = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current,
                                                       isVerifiedDisableWrite: verifiedDisable) {
                log(reason)
                return
            }""")
        self.assertEqual(self.rules({self.BLE: forced}), [("IOS6", self.BLE, 6), ("IOS6", self.BLE, 9)])
        self.assertEqual(self.scan({self.BLE: real_shape}), [])

    def test_n5_multi_binding_rebind_fails(self) -> None:
        src = self.BLE_SRC.replace("            // peripheral.writeValue(Data(x)", """\
            let spare = 0, hello = evil
            peripheral.writeValue(Data(hello), for: c, type: .withResponse)
            // peripheral.writeValue(Data(x)""")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 16), ("IOS6", self.BLE, 19)])

    # D52 n-9 (R6-05b-check-R3): the verified-disable flag must come from FeatureFlagWriteGate, bound once.
    GATE_LINE = '            guard GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current) == nil else { return }'
    REAL_ORIGIN = """\
            let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(opcode: command.rawValue, payload: payload,
                                                                          disableRunInFlight: r22DisableRun != nil)
"""
    FLAG_GATE = """\
            if let reason = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current,
                                                       isVerifiedDisableWrite: verifiedDisable) {
                log(reason)
                return
            }"""

    def with_gate(self, before_gate: str) -> str:
        return self.BLE_SRC.replace(self.GATE_LINE, before_gate + self.FLAG_GATE)

    def test_n9_real_origin_passes(self) -> None:
        self.assertEqual(self.scan({self.BLE: self.with_gate(self.REAL_ORIGIN)}), [])

    def test_n9_literal_binding_before_the_gate_fails(self) -> None:
        src = self.with_gate("            let verifiedDisable = true\n")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 11), ("IOS6", self.BLE, 14)])

    def test_n9_gate_call_with_other_arguments_fails(self) -> None:
        src = self.with_gate("            let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(opcode: 120, payload: [0x01],\n"
                             "                                                                          disableRunInFlight: true)\n")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 12), ("IOS6", self.BLE, 15)])

    def test_n9_second_binding_beside_the_real_origin_fails(self) -> None:
        src = self.with_gate("            #if DEBUG\n            let verifiedDisable = true\n            #else\n"
                             + self.REAL_ORIGIN + "            #endif\n")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 16), ("IOS6", self.BLE, 19)])

    def test_n9_origin_inside_if_directive_or_shadowed_later_fails(self) -> None:
        guarded = self.with_gate("            #if RELEASE\n" + self.REAL_ORIGIN + "            #endif\n")
        shadowed = self.with_gate(self.REAL_ORIGIN + "            let spare = 0, verifiedDisable = true\n")
        self.assertEqual(self.rules({self.BLE: guarded}), [("IOS6", self.BLE, 14), ("IOS6", self.BLE, 17)])
        self.assertEqual(self.rules({self.BLE: shadowed}), [("IOS6", self.BLE, 13), ("IOS6", self.BLE, 16)])

    def test_n9_flag_as_a_parameter_fails(self) -> None:
        src = self.with_gate("").replace("writeType: CBCharacteristicWriteType = .withoutResponse) {",
                                         "writeType: CBCharacteristicWriteType = .withoutResponse, verifiedDisable: Bool = true) {")
        self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 10), ("IOS6", self.BLE, 13)])

    # R6-05c-check N-1: the audit's four tails on a correct-looking prefix, each now caught.
    def test_n1_origin_tail_bypasses_fail(self) -> None:
        probes = (
            ("disableRunInFlight: r22DisableRun != nil)", "disableRunInFlight: r22DisableRun != nil) || true"),
            ("disableRunInFlight: r22DisableRun != nil)", "disableRunInFlight: true)"),
            ("disableRunInFlight: r22DisableRun != nil)", "disableRunInFlight: { true }())"),
            ("disableRunInFlight: r22DisableRun != nil)", "disableRunInFlight: r22DisableRun != nil) ? true : true"),
        )
        for old, new in probes:
            with self.subTest(new=new):
                src = self.with_gate(self.REAL_ORIGIN.replace(old, new))
                self.assertEqual(self.rules({self.BLE: src}), [("IOS6", self.BLE, 12), ("IOS6", self.BLE, 15)])

    def test_n1_origin_with_a_trailing_comment_passes(self) -> None:
        src = self.with_gate(self.REAL_ORIGIN.replace("r22DisableRun != nil)", "r22DisableRun != nil) // D43"))
        self.assertEqual(self.scan({self.BLE: src}), [])

    def test_n9_real_ble_manager_binds_the_flag_from_the_gate(self) -> None:
        path = guard.REPO_ROOT / self.BLE
        if path.is_file():
            text = path.read_text(encoding="utf-8")
            self.assertIn("isVerifiedDisableWrite: verifiedDisable", text)
            self.assertEqual(guard.check_write_value(text, self.BLE), [])


    # R6-05c: rule 3 covers the AltStore source's own keys; rule 5 covers every iOS workflow, `.ipa` named or not.
    def test_r05c_altstore_source_uppercase_ids_fail(self) -> None:
        src = """\
        {"identifier": "io.github.CreasyBear.goose.altstore",
         "apps": [{"bundleIdentifier": "io.github.creasybear.goose",
                   "appPermissions": {"entitlements": ["com.apple.security.Application-Groups"],
                                      "privacy": {"NSFooUsageDescription": "Mixed Case Prose Is Fine"}},
                   "extra": "group.io.github.CreasyBear.goose"}]}
        """
        found = sorted((v["rule"], v["line"]) for v in self.scan({"altstore-source.json": src}))
        self.assertEqual(found, [("IOS3", 1), ("IOS3", 3), ("IOS3", 5)])

    def test_r05c_altstore_source_lowercase_passes(self) -> None:
        src = """\
        {"identifier": "io.github.creasybear.goose.altstore", "name": "Goose",
         "apps": [{"bundleIdentifier": "io.github.creasybear.goose", "developerName": "CreasyBear",
                   "appPermissions": {"entitlements": ["com.apple.security.application-groups"]}}]}
        """
        self.assertEqual(self.scan({"altstore-source.json": src}), [])

    def test_r05c_ios_workflow_debug_fails_without_naming_an_ipa(self) -> None:
        wf = """\
        on: { workflow_dispatch: {} }
        jobs:
          build:
            steps:
              - run: xcodebuild -scheme GooseiOS -configuration Debug -destination 'generic/platform=iOS' build
        """
        self.assertEqual(self.rules({".github/workflows/ios-release.yml": wf}),
                         [("IOS5", ".github/workflows/ios-release.yml", 5)])
        self.assertEqual(self.scan({".github/workflows/lint.yml": wf}), [])
        self.assertEqual(self.scan({".github/workflows/ios-release.yml": wf.replace("Debug", "Release")}), [])

    # R6-05c-check n-3: Debug in any case, and a scheme build that does not name Release literally.
    def test_n3_lowercase_debug_and_indirect_configuration_fail(self) -> None:
        rel = ".github/workflows/ios-release.yml"
        for config in ("debug", "\"$CONFIG\"", "$(echo Release)"):
            with self.subTest(config=config):
                wf = f"""\
                jobs:
                  build:
                    steps:
                      - run: >-
                          xcodebuild -project Goose.xcodeproj -scheme GooseiOS
                          -configuration {config} build
                      - run: zip -qry goose.ipa Payload
                """
                self.assertEqual(self.rules({rel: wf}), [("IOS5", rel, 5)])  # one per command (n-R2-1)

    def test_n3_scheme_build_without_a_configuration_fails_in_any_ipa_workflow(self) -> None:
        rel = ".github/workflows/package.yml"
        wf = """\
        jobs:
          b:
            steps:
              - run: |
                  xcodebuild -scheme GooseiOS -destination 'generic/platform=iOS' build | tee log.txt
                  zip -qry goose-unsigned.ipa Payload
        """
        self.assertEqual(self.rules({rel: wf}), [("IOS5", rel, 5)])

    def test_n3_literal_release_across_folded_and_continued_lines_passes(self) -> None:
        wf = """\
        jobs:
          b:
            steps:
              - run: xcodebuild -version && swift --version
              - run: >-
                  xcodebuild -project Goose.xcodeproj -scheme GooseiOS
                  -configuration Release build
              - run: |
                  xcodebuild archive -scheme GooseiOS \\
                    -configuration Release -archivePath x.xcarchive
                  xcodebuild -exportArchive -archivePath x.xcarchive -exportPath out
        """
        self.assertEqual(self.scan({".github/workflows/ios-release.yml": wf}), [])

    # R6-05c-check-R2 N-R2-1: a next line that opens with an operator continues the origin expression.
    def test_nr2_1_next_line_continuation_bypasses_fail(self) -> None:
        end = "disableRunInFlight: r22DisableRun != nil)\n"
        for tail in ("            || true\n", "            ? true : true\n", "\n            // spare\n            && true\n",
                     "            /* spare */ ?? true\n", "            .hashValue == 0\n", "            == true\n"):
            with self.subTest(tail=tail):
                src = self.with_gate(self.REAL_ORIGIN.replace(end, end + tail))
                self.assertEqual([r for r, _, _ in self.rules({self.BLE: src})], ["IOS6", "IOS6"])

    def test_nr2_1_real_ble_manager_with_a_next_line_tail_fails(self) -> None:
        path = guard.REPO_ROOT / self.BLE
        if not path.is_file():
            self.skipTest("no BLEManager.swift in this tree")
        text = path.read_text(encoding="utf-8")
        self.assertEqual(guard.check_write_value(text, self.BLE), [])
        origin = guard.VERIFIED_DISABLE_ORIGIN_RE.search(text)
        self.assertIsNotNone(origin)
        for tail in ("\n    || true", "\n    ? true : true"):
            with self.subTest(tail=tail):
                probe = text[:origin.end()] + tail + text[origin.end():]
                self.assertNotEqual(guard.check_write_value(probe, self.BLE), [])

    def test_nr2_1_next_statement_after_the_origin_passes(self) -> None:
        for between in ("", "\n            // the gate follows\n", "            log(\"verified disable\")\n"):
            with self.subTest(between=between):
                self.assertEqual(self.scan({self.BLE: self.with_gate(self.REAL_ORIGIN + between)}), [])

    # R6-05c-check-R2 n-R2-1: a `\`-continued Debug command is one violation, not one per line.
    def test_nr2_1_continued_debug_command_reports_once(self) -> None:
        script = "#!/usr/bin/env bash\nxcodebuild -project Goose.xcodeproj -scheme GooseiOS \\\n  -configuration Debug \\\n  build\n"
        self.assertEqual(self.rules({"scripts/ios_package_unsigned.sh": script}),
                         [("IOS5", "scripts/ios_package_unsigned.sh", 2)])
        # A Debug outside any xcodebuild command still counts per line.
        script = "#!/usr/bin/env bash\nCONFIG='-configuration Debug'\nzip -qry goose.ipa Payload\n"
        self.assertEqual(self.rules({"scripts/release.sh": script}), [("IOS5", "scripts/release.sh", 2)])

    # R6-04c-prep rule 5 precision: IPA/archive builds name Release; a Simulator test run builds no IPA.
    def test_rule5_simulator_test_runs_pass_in_an_ios_workflow(self) -> None:
        wf = """\
        on: { workflow_dispatch: {} }
        jobs:
          ci:
            steps:
              - run: |
                  xcodebuild test -project noop-android/Goose.xcodeproj -scheme GooseiOS \\
                    -destination "platform=iOS Simulator,name=$SIMULATOR_DEVICE" -resultBundlePath out/unit.xcresult
                  xcodebuild test-without-building -scheme GooseiOS -destination 'platform=iOS Simulator,name=iPhone 16'
              - run: xcodebuild -project noop-android/Goose.xcodeproj -scheme GooseiOS -configuration Release -destination 'generic/platform=iOS' build
        """
        self.assertEqual(self.scan({".github/workflows/ios.yml": wf}), [])

    def test_rule5_ipa_and_archive_builds_without_release_fail(self) -> None:
        rel = ".github/workflows/ios.yml"
        for command in ("xcodebuild archive -scheme GooseiOS -destination 'generic/platform=iOS' -archivePath x.xcarchive",
                        "xcodebuild test -scheme GooseiOS -destination 'generic/platform=iOS'",
                        "xcodebuild build test -scheme GooseiOS -destination 'platform=iOS Simulator,name=iPhone 16'",
                        "xcodebuild test -scheme GooseiOS -configuration Debug -destination 'platform=iOS Simulator,name=iPhone 16'",
                        "xcodebuild -scheme GooseiOS -destination 'platform=iOS Simulator,name=iPhone 16'"):
            with self.subTest(command=command):
                wf = f"jobs:\n  ci:\n    steps:\n      - run: {command}\n"
                self.assertEqual(self.rules({rel: wf}), [("IOS5", rel, 4)])

    # R6-04C-PREP-CHECK n1: a trailing shell comment never supplies the literal Release.
    def test_n1_release_inside_a_trailing_comment_fails(self) -> None:
        rel = "scripts/ios_package_unsigned.sh"
        for script in ("xcodebuild -scheme S build # -configuration Release\n",
                       "xcodebuild -scheme S \\\n  build # -configuration Release\n"):
            with self.subTest(script=script):
                self.assertEqual(self.rules({rel: "#!/usr/bin/env bash\n" + script}), [("IOS5", rel, 2)])
        ok = "#!/usr/bin/env bash\nxcodebuild -scheme S -configuration Release build # never Debug: get-task-allow\n"
        self.assertEqual(self.scan({rel: ok}), [])
        quoted = "#!/usr/bin/env bash\nxcodebuild -scheme S -configuration Release OTHER_FLAGS=\"-D A#B # x\" build\n"
        self.assertEqual(self.scan({rel: quoted}), [])

    # R6-04C-PREP-CHECK n5: in a `run: |` block only a trailing `\` continues a command; the next command is its own.
    def test_n5_literal_block_does_not_fold_the_next_command_into_xcodebuild(self) -> None:
        rel = ".github/workflows/ios.yml"
        wf = """\
        jobs:
          ci:
            steps:
              - run: |
                  xcodebuild test -scheme GooseiOS -destination "platform=iOS Simulator,id=$SIM_UDID"
                  echo build
                  python3 scripts/extract_xcresult_shots.py --verify-dark-void out
        """
        self.assertEqual(self.scan({rel: wf}), [])
        self.assertEqual([c for _, _, c in guard._xcodebuild_commands(textwrap.dedent(wf))],
                         ['xcodebuild test -scheme GooseiOS -destination "platform=iOS Simulator,id=$SIM_UDID"'])
        # A folded `>-` block still joins, so its Release on the next line counts.
        folded = wf.replace("run: |", "run: >-").replace("echo build", "-configuration Release")
        self.assertEqual(guard._xcodebuild_commands(textwrap.dedent(folded)).__next__()[1], 7)

    def test_r05c_real_release_workflow_and_source_pass(self) -> None:
        for rel in (".github/workflows/ios-release.yml", "altstore-source.json"):
            path = guard.REPO_ROOT / rel
            if path.is_file():
                text = path.read_text(encoding="utf-8")
                found = guard.check_release_only(text, rel) if rel.endswith(".yml") else guard.check_altstore_ids(text, rel)
                self.assertEqual(found, [], rel)

    def test_rule1_non_throwing_read_helpers_and_test_targets_pass(self) -> None:
        app = """\
        @MainActor
        final class Model {
            func selected() -> Int { snapshots.read(day) }
            func status(_ live: LiveState) { _ = GooseStrapStatus.read(live) }
            func reload() async { _ = await MoreReads.read(self) }
        }
        """
        test_fixture = """\
        @MainActor
        struct ContractTests {
            func verify() async throws {
                let q = try DatabaseQueue(path: "/tmp/x.sqlite")
                _ = try await q.read { db in try String.fetchAll(db, sql: "PRAGMA integrity_check") }
            }
        }
        """
        self.assertEqual(self.scan({
            "noop-android/GooseiOS/App/Model.swift": app,
            "noop-android/GooseiOSTests/ContractTests.swift": test_fixture,
        }), [])

    def test_rule6_private_transmit_single_write_gate_and_bypasses(self) -> None:
        good = """\
        final class BLEManager {
            @discardableResult
            public func send(_ command: WhoopCommand, payload: [UInt8] = [0x00],
                             writeType: CBCharacteristicWriteType = .withoutResponse) -> Bool {
                transmit(command, payload: payload, writeType: writeType) != nil
            }

            private func transmit(_ command: WhoopCommand, payload: [UInt8],
                                  writeType: CBCharacteristicWriteType) -> UInt8? {
                let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(opcode: command.rawValue, payload: payload,
                                                                              disableRunInFlight: r22DisableRun != nil)
                if let reason = GooseBleSendPolicy.refusal(opcode: command.rawValue, gates: .current,
                                                           isVerifiedDisableWrite: verifiedDisable) {
                    log(reason)
                    return nil
                }
                p.writeValue(Data(frame), for: ch, type: writeType)
                return seq
            }
        }
        """
        self.assertEqual(self.scan({self.BLE: good}), [])
        # Refusal returning a truthy value instead of nil/false voids the gate.
        self.assertEqual(self.rules({self.BLE: good.replace("return nil", "return 1")}), [("IOS6", self.BLE, 17)])
        # A direct writeValue inside send() while transmit() owns the gate fails.
        bypass_in_send = good.replace("transmit(command, payload: payload, writeType: writeType) != nil",
                                      "p.writeValue(Data(payload), for: ch, type: writeType); return true")
        self.assertEqual(self.rules({self.BLE: bypass_in_send}), [("IOS6", self.BLE, 5)])
        # A second private func transmit voids uniqueness.
        dup = good + "\nprivate func transmit(_ command: WhoopCommand) { p.writeValue(Data(), for: ch, type: .withResponse) }\n"
        self.assertEqual(len(self.rules({self.BLE: dup})), 2)


if __name__ == "__main__":
    unittest.main()
