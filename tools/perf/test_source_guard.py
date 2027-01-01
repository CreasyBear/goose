#!/usr/bin/env python3
"""Unit tests for W6.2 P07 token-aware Kotlin main-thread source guard.

Covers all Codex P07 required negative & positive test fixtures (test strings only):
  1. CoreRead.day in remember -> FAIL
  2. suspend repository helper calling blocking sink after DAO suspension (F03 mirror) -> FAIL
  3. Aliased CoreRead call -> FAIL
  4. scope.launch(Dispatchers.Main) -> FAIL
  5. flowOn(Dispatchers.Default) followed by downstream blocking map -> FAIL
  6. LaunchedEffect without IO -> FAIL
  7. Safe withContext(Dispatchers.IO) nested helper -> PASS
  8. Safe CoreDb.query -> PASS
"""

from __future__ import annotations

import ast
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import source_guard as sg


class SourceGuardFixturesTest(unittest.TestCase):
    def test_app_view_model_siblings_are_scanned_as_ui(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            kotlin = root / "com" / "noop"
            ui = kotlin / "ui"
            ui.mkdir(parents=True)
            (kotlin / "data").mkdir()
            (kotlin / "data" / "WhoopRepository.kt").write_text("package com.noop.data\n")
            (ui / "AppViewModel.kt").write_text("package com.noop.ui\nclass AppViewModel\n")
            (ui / "AppViewModelSleepEdit.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CoreRead\n"
                "internal fun AppViewModel.loadSleep() { CoreRead.nights(0L, 100L) }\n"
            )
            (ui / "AppViewModelWorkouts.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CoreRead\n"
                "import kotlinx.coroutines.Dispatchers\n"
                "import kotlinx.coroutines.withContext\n"
                "internal suspend fun AppViewModel.loadWorkouts() {\n"
                "    withContext(Dispatchers.IO) { CoreRead.nights(0L, 100L) }\n"
                "}\n"
            )

            report = sg.scan_p07_targets(kotlin, repo_root=root)
            self.assertEqual(report["status"], "FAIL")
            self.assertIn("com/noop/ui/AppViewModelWorkouts.kt", report["scanned_files"])
            violations = report["blocking_db_violations"]
            self.assertEqual(len(violations), 1)
            self.assertEqual(violations[0]["file"], "com/noop/ui/AppViewModelSleepEdit.kt")
            self.assertEqual(violations[0]["sink"], "CoreRead.nights")

    def test_negative_core_read_in_remember_fails(self) -> None:
        src = """
        import androidx.compose.runtime.*
        import com.noop.core.CoreRead

        @Composable
        fun BadCard(day: String) {
            val d = remember(day) { CoreRead.day(day) }
        }
        """
        v = sg.analyze_kotlin_source(src, "BadCard.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreRead.day")
        self.assertEqual(v[0].line, 7)

    def test_negative_suspend_repo_helper_after_suspension_fails_f03_mirror(self) -> None:
        repo_src = """
        package com.noop.data
        import com.noop.core.CoreMath

        class Repo {
            suspend fun addManualNap(id: String, s: Long, e: Long) {
                val existing = dao.sleepSessions(id, s, e, 10)
                if (existing.isNotEmpty()) return
                val stages = CoreMath.restage(id, s, e, "nap2", false)
            }
        }
        """
        unsafe, repo_v = sg.find_unsafe_suspend_helpers(repo_src, "Repo.kt")
        self.assertIn("addManualNap", unsafe)
        self.assertEqual(len(repo_v), 1)
        self.assertEqual(repo_v[0].sink, "CoreMath.restage")

        ui_src = """
        @Composable
        fun Screen(vm: VM) {
            val scope = rememberCoroutineScope()
            Button(onClick = { scope.launch { vm.addManualNap(1L, 2L) } }) {}
        }
        """
        ui_v = sg.analyze_kotlin_source(ui_src, "Screen.kt", unsafe_helpers=unsafe, assume_ui_file=True)
        self.assertTrue(any(x.code == "TRANSITIVE_MAIN_THREAD_BLOCKING_SINK" and x.sink == "addManualNap" for x in ui_v))

    def test_negative_aliased_core_read_fails(self) -> None:
        src = """
        import com.noop.core.CoreRead as CR

        @Composable
        fun AliasedCard() {
            val x = CR.series(metric, "2026-01-01", "2026-01-07")
        }
        """
        v = sg.analyze_kotlin_source(src, "AliasedCard.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreRead.series")

    def test_negative_launch_main_fails(self) -> None:
        src = """
        import kotlinx.coroutines.Dispatchers
        import com.noop.core.CoreDailyRows

        class VM {
            fun load() {
                scope.launch(Dispatchers.Main) {
                    val rows = CoreDailyRows.rows("2026-01-01", "2026-01-30", "my-whoop")
                }
            }
        }
        """
        v = sg.analyze_kotlin_source(src, "VM.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreDailyRows.rows")

    def test_negative_flow_on_upstream_then_downstream_blocking_map_fails(self) -> None:
        src = """
        import kotlinx.coroutines.Dispatchers
        import com.noop.core.CoreRead

        class VM {
            val flow = source
                .flowOn(Dispatchers.Default)
                .map { day -> CoreRead.day(day) }
                .stateIn(scope, started, null)
        }
        """
        v = sg.analyze_kotlin_source(src, "FlowVM.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreRead.day")

    def test_negative_launched_effect_without_io_fails(self) -> None:
        src = """
        import com.noop.core.CoreRead

        @Composable
        fun Screen(day: String) {
            LaunchedEffect(day) {
                val n = CoreRead.nights(0L, 100L)
            }
        }
        """
        v = sg.analyze_kotlin_source(src, "Screen.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreRead.nights")

    def test_positive_safe_with_context_io_and_downstream_flow_on_passes(self) -> None:
        src = """
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.withContext
        import com.noop.core.CoreRead
        import com.noop.core.CoreDailyRows

        @Composable
        fun SafeScreen(day: String) {
            LaunchedEffect(day) {
                val d = withContext(Dispatchers.IO) { CoreRead.day(day) }
            }
        }

        class SafeVM {
            val rows = source
                .map { CoreDailyRows.rows("2026-01-01", "2026-01-30", "my-whoop") }
                .flowOn(Dispatchers.IO)
                .stateIn(scope, started, emptyList())
        }
        """
        v = sg.analyze_kotlin_source(src, "SafeScreen.kt", assume_ui_file=True)
        self.assertEqual(v, [])

    def test_positive_safe_coredb_query_passes(self) -> None:
        src = """
        import com.noop.core.CoreDb

        @Composable
        fun SafeDaoCaller() {
            LaunchedEffect(Unit) {
                val rows = CoreDb.query("SELECT * FROM dailyMetric WHERE deviceId = :id", mapOf("id" to "my-whoop"))
            }
        }
        """
        v = sg.analyze_kotlin_source(src, "SafeDaoCaller.kt", assume_ui_file=True)
        self.assertEqual(v, [])

    def test_negative_run_blocking_in_startup_property_getter_fails(self) -> None:
        src = """
        package com.noop
        import kotlinx.coroutines.runBlocking

        class FakeApp {
            var activeDeviceId: String = ""
                get() {
                    if (field.isEmpty()) {
                        field = runBlocking { deviceRegistry.activeDeviceId() } ?: "my-whoop"
                    }
                    return field
                }
        }
        """
        v = sg.analyze_kotlin_source(src, "NoopApplication.kt", assume_ui_file=True)
        self.assertTrue(any(x.code == "MAIN_THREAD_RUN_BLOCKING" and x.sink == "runBlocking" for x in v))

    def test_negative_run_blocking_in_by_lazy_startup_delegate_fails(self) -> None:
        src = """
        package com.noop
        import kotlinx.coroutines.runBlocking

        class FakeApp {
            val ble by lazy {
                val id = runBlocking { deviceRegistry.activeDeviceId() }
                id
            }
        }
        """
        v = sg.analyze_kotlin_source(src, "NoopApplication.kt", assume_ui_file=True)
        self.assertTrue(any(x.code == "MAIN_THREAD_RUN_BLOCKING" for x in v))

    def test_negative_instance_refresh_hr_max_on_main_fails(self) -> None:
        # Pattern D: an instance sink is matched by `.refreshHrMax(` whatever the receiver.
        v = sg.analyze_kotlin_source("fun f() { p.refreshHrMax() }", "StrainDayContent.kt", assume_ui_file=True)
        self.assertEqual([x.sink for x in v], ["ProfileStore.refreshHrMax"])

    def test_blocking_named_helper_is_checked_at_its_call_sites(self) -> None:
        src = """
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.withContext
        import com.noop.core.CoreRead

        internal fun loadBlocking(): Int { CoreRead.open(ctx); return 1 }

        suspend fun safe() = withContext(Dispatchers.IO) { loadBlocking() }

        @Composable
        fun Bad() { val x = remember { loadBlocking() } }
        """
        v = sg.analyze_kotlin_source(src, "Overlay.kt", assume_ui_file=True)
        self.assertEqual([(x.line, x.sink) for x in v], [(11, "loadBlocking")])

    def test_blocking_named_helper_called_from_another_file_fails(self) -> None:
        file_a = """
        import com.noop.prefs.ProfileStore

        internal fun hrMaxBlocking(ctx: Context) = ProfileStore.from(ctx).refreshHrMax()
        """
        file_b = """
        @Composable
        fun Hero(ctx: Context) { val m = remember { hrMaxBlocking(ctx) } }
        """
        helpers = sg.p07.blocking_named_helpers([sg.p07.kl.lex_kotlin(file_a, "A.kt")])
        self.assertEqual(helpers, {"hrMaxBlocking"})
        self.assertEqual(sg.analyze_kotlin_source(file_b, "B.kt", assume_ui_file=True), [], "control: unseen without A")
        v = sg.analyze_kotlin_source(file_b, "B.kt", unsafe_helpers=helpers, assume_ui_file=True)
        self.assertEqual([(x.line, x.sink, x.code) for x in v],
                         [(3, "hrMaxBlocking", "TRANSITIVE_MAIN_THREAD_BLOCKING_SINK")])

    def test_p07_scans_strain_twin_and_device_ui(self) -> None:
        report = sg.scan_repository_targets()
        for pkg in ("/ui/strain/", "/ui/twin/", "/ui/device/"):
            self.assertTrue(any(pkg in path for path in report["scanned_files"]), pkg)
        self.assertEqual(report["blocking_db_violation_count"], 0, report["blocking_db_violations"])

    def test_production_scan_includes_noop_application_and_passes(self) -> None:
        report = sg.scan_repository_targets()
        self.assertEqual(
            report["status"],
            "PASS",
            f"Violations: db={report['blocking_db_violations']} ble={report['ble_violations']}",
        )
        self.assertTrue(
            any(path.endswith("NoopApplication.kt") for path in report["scanned_files"]),
            "NoopApplication.kt must be scanned by P07 source guard",
        )
        self.assertEqual(report["ble_violation_count"], 0)
        self.assertLessEqual(report["ble_facade_line_count"], sg.BLE_FACADE_LINE_CEILING)
        self.assertGreater(len(report["ble_scanned_files"]), 0)


class BleStagedGuardFixturesTest(unittest.TestCase):
    def test_negative_facade_one_line_over_ceiling_fails(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            facade = Path(td) / "WhoopBleClient.kt"
            facade.write_text("\n".join(["// line"] * 11) + "\n", encoding="utf-8")
            count, v = sg.check_ble_facade_size(facade, ceiling=10)
            self.assertEqual(count, 11)
            self.assertEqual(len(v), 1)
            self.assertEqual(v[0].code, "BLE_FACADE_SIZE")

    def test_positive_facade_at_or_below_ceiling_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            facade = Path(td) / "WhoopBleClient.kt"
            facade.write_text("\n".join(["// line"] * 10) + "\n", encoding="utf-8")
            count, v = sg.check_ble_facade_size(facade, ceiling=10)
            self.assertEqual(count, 10)
            self.assertEqual(v, [])

    def test_negative_missing_facade_fails(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            count, v = sg.check_ble_facade_size(Path(td) / "WhoopBleClient.kt", ceiling=10)
            self.assertEqual(count, 0)
            self.assertEqual(len(v), 1)
            self.assertEqual(v[0].code, "BLE_MISSING_TARGET")

    def test_negative_ui_forbidden_imports_aliases_fq_wildcard_and_templates_fail(self) -> None:
        # 1. Direct RealGattOps import + call
        src_gatt = """
        package com.noop.ui
        import com.noop.ble.RealGattOps
        fun bad(g: Any) = RealGattOps(g)
        """
        v = sg.analyze_ble_ui_source(src_gatt, "app/src/main/java/com/noop/ui/BadGatt.kt")
        self.assertTrue(any(x.code == "BLE_UI_INTERNAL" and "RealGattOps" in x.sink for x in v))

        # 2. Import alias for CoreShadow
        src_alias = """
        package com.noop.ui
        import com.noop.core.CoreShadow as CS
        fun screen() { val r = CS.dataRevision }
        """
        v = sg.analyze_ble_ui_source(src_alias, "app/src/main/java/com/noop/ui/Aliased.kt")
        self.assertTrue(any(x.code == "BLE_UI_INTERNAL" and x.sink == "CoreShadow.dataRevision" for x in v))

        # 3. Aliased method import for SwiftCore.call
        src_meth = """
        package com.noop.ui
        import com.noop.core.SwiftCore.call as rawCall
        fun screen() { rawCall("op", "{}") }
        """
        v = sg.analyze_ble_ui_source(src_meth, "app/src/main/java/com/noop/ui/MethodAlias.kt")
        self.assertTrue(any(x.code == "BLE_UI_INTERNAL" and x.sink == "SwiftCore.call" for x in v))

        # 4. Wildcard import
        src_wild = """
        package com.noop.ui
        import com.noop.core.*
        fun screen() {}
        """
        v = sg.analyze_ble_ui_source(src_wild, "app/src/main/java/com/noop/ui/Wildcard.kt")
        self.assertTrue(any(x.code == "BLE_UI_INTERNAL" and x.sink == "import:com.noop.core.*" for x in v))

        # 5. Fully-qualified reference without import + backticks + string template expression
        src_fq = '''
        package com.noop.ui
        fun screen(): String {
            val a = com.noop.core.`SwiftCore`
                .available
            return "rev=${com.noop.core.CoreShadow.dataRevision} avail=$a"
        }
        '''
        v = sg.analyze_ble_ui_source(src_fq, "app/src/main/java/com/noop/ui/FqTemplate.kt")
        sinks = {x.sink for x in v}
        self.assertIn("SwiftCore.available", sinks)
        self.assertIn("CoreShadow.dataRevision", sinks)

    def test_negative_exceeding_legacy_ui_baseline_count_fails(self) -> None:
        rel = "app/src/main/java/com/noop/ui/HealthScreen.kt"
        baseline = {(rel, "VitalDetailScreen", "CoreShadow.dataRevision"): 1}
        src = """
        package com.noop.ui
        fun VitalDetailScreen() {
            val a = com.noop.core.CoreShadow.dataRevision
            val b = com.noop.core.CoreShadow.dataRevision
        }
        """
        v = sg.analyze_ble_ui_source(src, rel, baseline=baseline)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].code, "BLE_UI_INTERNAL")
        self.assertEqual(v[0].sink, "CoreShadow.dataRevision")

    def test_positive_ui_facade_and_read_model_imports_pass(self) -> None:
        src = """
        package com.noop.ui
        import com.noop.ble.WhoopBleClient
        import com.noop.ble.LiveState

        @Composable
        fun StrapCard(client: WhoopBleClient, state: LiveState) {
            // Comments mentioning CoreShadow or SwiftCore or RealGattOps are ignored.
            val label = "LiveState connected=${state.connected}"
        }
        """
        v = sg.analyze_ble_ui_source(src, "app/src/main/java/com/noop/ui/StrapCard.kt")
        self.assertEqual(v, [])

    def test_negative_ble_actor_main_looper_addition_fails_and_injected_looper_passes(self) -> None:
        bad_src = """
        package com.noop.ble
        import android.os.Looper as L
        import kotlinx.coroutines.Dispatchers
        class WhoopBleClient(bleLooper: L) {
            fun drainWriteQueue() {
                if (L.myLooper() != L.getMainLooper()) return
            }
            suspend fun ack() = withContext(Dispatchers.Main.immediate) { Unit }
        }
        """
        v = sg.analyze_ble_main_looper_source(
            bad_src,
            sg.BLE_FACADE_REL,
            baseline={},
        )
        sinks = {x.sink for x in v}
        self.assertIn("Looper.getMainLooper", sinks)
        self.assertIn("Dispatchers.Main", sinks)

        good_src = """
        package com.noop.ble
        import android.os.Handler
        import android.os.Looper
        import kotlinx.coroutines.android.asCoroutineDispatcher
        class WhoopBleClient(bleLooper: Looper) {
            private val handler = Handler(bleLooper)
            private val bleDispatcher = handler.asCoroutineDispatcher("goose-ble-gatt").immediate
            fun drainWriteQueue() {
                if (Looper.myLooper() != handler.looper) return
            }
            suspend fun ack() = withContext(bleDispatcher) { Unit }
        }
        """
        v_ok = sg.analyze_ble_main_looper_source(
            good_src,
            sg.BLE_FACADE_REL,
            baseline={},
        )
        self.assertEqual(v_ok, [])

    def test_negative_w1_l2_method_ref_looper_and_bare_fq_ui_fail(self) -> None:
        # W1 L2: method reference `Looper::getMainLooper` (and aliased `L::getMainLooper`) must fail
        looper_ref = """
        package com.noop.ble
        import android.os.Looper as L
        val supplier = L::getMainLooper
        """
        v = sg.analyze_ble_main_looper_source(looper_ref, sg.BLE_FACADE_REL, baseline={})
        self.assertTrue(any(x.code == "BLE_ACTOR_MAIN_LOOPER" and x.sink == "Looper::getMainLooper" for x in v))

        # Off-main assertion `Looper.myLooper() != Looper.getMainLooper()` must pass
        off_main_check = """
        package com.noop.core
        import android.os.Looper
        fun runOffMain() { check(Looper.myLooper() != Looper.getMainLooper()) }
        """
        self.assertEqual(sg.analyze_ble_main_looper_source(off_main_check, "ble-native/src/main/java/com/noop/core/CoreShadow.kt", baseline={}), [])

        # W1 L2: bare unimported FQ `com.noop.core.CoreShadow` without trailing `.` or `(` must fail in UI
        bare_fq = """
        package com.noop.ui
        fun badLock() { synchronized(com.noop.core.CoreShadow) { } }
        """
        v_ui = sg.analyze_ble_ui_source(bare_fq, "app/src/main/java/com/noop/ui/BadLock.kt", baseline={})
        self.assertTrue(any(x.code == "BLE_UI_INTERNAL" and x.sink == "CoreShadow" for x in v_ui))

    def test_negative_facade_state_rejects_mutable_backing_fields_and_ctor_vars(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            bad = Path(td) / "WhoopBleClient.kt"
            bad.write_text(
                """
                package com.noop.ble
                class WhoopBleClient(var leaky: Int) {
                    internal val assembly = Any()
                    private var gatt: BluetoothGatt? = null
                    private val retryCount = 0
                    val okProp get() = assembly
                }
                """,
                encoding="utf-8",
            )
            v = sg.check_ble_facade_state(bad)
            sinks = {x.sink for x in v}
            self.assertIn("leaky", sinks)
            self.assertIn("gatt", sinks)
            self.assertIn("retryCount", sinks)
            self.assertNotIn("assembly", sinks)
            self.assertNotIn("okProp", sinks)

            good = Path(td) / "WhoopBleClientGood.kt"
            good.write_text(
                """
                package com.noop.ble
                class WhoopBleClient(context: Any) {
                    internal val assembly = Any()
                    data class Nested(val x: Int, var y: Int = 0)
                    companion object { const val X = 1 }
                    val state get() = assembly
                    var preferred: String?
                        get() = null
                        set(value) {}
                    fun connect() = Unit
                }
                """,
                encoding="utf-8",
            )
            self.assertEqual(sg.check_ble_facade_state(good), [])

    def test_negative_watchdog_clock_rejects_wall_clocks_and_passes_monotonic_clock(self) -> None:
        bad = """
        package com.noop.ble.link
        import java.time.Instant
        import java.util.Calendar
        import java.util.Date
        import java.lang.System.currentTimeMillis as nowWall
        fun bad() {
            val a = System.currentTimeMillis()
            val b = System::currentTimeMillis
            val c = Instant.now()
            val d = Calendar.getInstance()
            val e = Date()
            val f = nowWall()
        }
        """
        v = sg.analyze_ble_watchdog_clock(bad, "ble-link/src/main/java/com/noop/ble/link/Bad.kt")
        sinks = {x.sink for x in v}
        self.assertIn("System.currentTimeMillis", sinks)
        self.assertIn("System::currentTimeMillis", sinks)
        self.assertIn("Instant.now", sinks)
        self.assertIn("Calendar.getInstance", sinks)
        self.assertIn("java.util.Date", sinks)

        good = """
        package com.noop.ble.link
        import com.noop.ble.clock.LinkClock
        fun good(clock: LinkClock): Long = clock.elapsedMillis()
        """
        self.assertEqual(sg.analyze_ble_watchdog_clock(good, "ble-link/src/main/java/com/noop/ble/link/Good.kt"), [])

    def test_negative_ble_graph_and_visibility_catches_cycle_edge_api_and_public_impl(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "settings.gradle.kts").write_text(
                "\n".join(f'include("{p}")' for p in sorted(sg.BLE_EXPECTED_SETTINGS_PROJECTS)) + "\n",
                encoding="utf-8",
            )
            for proj, deps in sg.BLE_EXPECTED_PROJECT_EDGES.items():
                mod = proj.lstrip(":")
                (root / mod).mkdir(parents=True, exist_ok=True)
                dep_lines = [f'    implementation(project("{d}"))' for d in sorted(deps)]
                # Plant forbidden :ble-os -> :ble-control edge (creates cycle!) and api(project(...))
                if proj == ":ble-os":
                    dep_lines.append('    api(project(":ble-control"))')
                (root / mod / "build.gradle.kts").write_text(
                    "dependencies {\n" + "\n".join(dep_lines) + "\n}\n",
                    encoding="utf-8",
                )
            # Plant public RealGattOps in :ble-gatt
            gatt_src = root / "ble-gatt/src/main/java/com/noop/ble/gatt"
            gatt_src.mkdir(parents=True, exist_ok=True)
            (gatt_src / "RealGattOps.kt").write_text("package com.noop.ble.gatt\nclass RealGattOps\n", encoding="utf-8")

            v = sg.check_ble_graph_and_visibility(root)
            codes = {x.code for x in v}
            self.assertIn("BLE_GRAPH", codes)
            self.assertIn("BLE_VISIBILITY", codes)
            self.assertTrue(any(x.context == "BLE_DAG_CYCLE" for x in v))
            self.assertTrue(any(x.sink == "api(project(...))" for x in v))
            self.assertTrue(any(x.sink == "RealGattOps" and x.code == "BLE_VISIBILITY" for x in v))

    def test_w3_baselines_removed_and_facade_cap_is_376(self) -> None:
        self.assertFalse(hasattr(sg, "W1_LEGACY_UI_BASELINE"))
        self.assertFalse(hasattr(sg, "W1_LEGACY_MAIN_LOOPER_BASELINE"))
        self.assertLessEqual(sg.BLE_FACADE_LINE_CEILING, 376)

    def test_negative_w3_ble_actor_blocking_and_timer_and_swift_core_main(self) -> None:
        bad_actor = """
        package com.noop.ble
        import kotlinx.coroutines.runBlocking
        import java.util.concurrent.TimeUnit
        fun badActor(h: Any, f: Any) {
            runBlocking { Unit }
            Thread.sleep(5)
            f.get(5, TimeUnit.SECONDS)
            h.postAtTime({}, 1000L)
        }
        """
        v = sg.analyze_ble_actor_and_timer_source(bad_actor, "ble-link/src/main/java/com/noop/ble/link/BadActor.kt")
        sinks = {(x.code, x.sink) for x in v}
        self.assertIn(("BLE_ACTOR_BLOCKING", "runBlocking"), sinks)
        self.assertIn(("BLE_ACTOR_BLOCKING", "Thread.sleep"), sinks)
        self.assertIn(("BLE_ACTOR_BLOCKING", "Future.get"), sinks)
        self.assertIn(("BLE_TIMER", "Handler.postAtTime"), sinks)

        # Off-Main assertion passes (!= and !==); Main equality check fails EVEN inside check() in NoopApplication.kt (L1)
        off_main_ok = """
        package com.noop
        import android.os.Looper
        fun dispose() {
            check(Looper.myLooper() != Looper.getMainLooper())
            require(Looper.myLooper() !== Looper.getMainLooper())
        }
        """
        self.assertEqual(sg.analyze_ble_main_looper_source(off_main_ok, "app/src/main/java/com/noop/NoopApplication.kt", baseline={}), [])

        on_main_app_eq_bad = """
        package com.noop
        import android.os.Looper
        fun badAppCheck() {
            check(Looper.myLooper() == Looper.getMainLooper())
            check(Looper.myLooper() === Looper.getMainLooper())
        }
        """
        v_app_eq = sg.analyze_ble_main_looper_source(on_main_app_eq_bad, "app/src/main/java/com/noop/NoopApplication.kt", baseline={})
        self.assertEqual(len([x for x in v_app_eq if x.code == "BLE_ACTOR_MAIN_LOOPER" and x.sink == "Looper.getMainLooper"]), 2)

        on_main_bad = """
        package com.noop.ble
        import android.os.Looper
        fun badCheck() { check(Looper.myLooper() == Looper.getMainLooper()) }
        """
        v_eq = sg.analyze_ble_main_looper_source(on_main_bad, sg.BLE_FACADE_REL, baseline={})
        self.assertTrue(any(x.code == "BLE_ACTOR_MAIN_LOOPER" and x.sink == "Looper.getMainLooper" for x in v_eq))

        # SwiftCore.start must remain guarded on Android Main
        bad_swift = "package com.noop.core\ninternal object SwiftCore { fun start() {} }\n"
        v_sc = sg.analyze_ble_actor_and_timer_source(bad_swift, "ble-native/src/main/java/com/noop/core/SwiftCore.kt")
        self.assertTrue(any(x.code == "BLE_SWIFT_CORE_MAIN" for x in v_sc))

    def test_negative_w3_l3_unexpected_public_api_and_manifest_component_fail(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "settings.gradle.kts").write_text(
                "\n".join(f'include("{p}")' for p in sorted(sg.BLE_EXPECTED_SETTINGS_PROJECTS)) + "\n",
                encoding="utf-8",
            )
            for proj, deps in sg.BLE_EXPECTED_PROJECT_EDGES.items():
                mod = proj.lstrip(":")
                (root / mod).mkdir(parents=True, exist_ok=True)
                dep_lines = [f'    implementation(project("{d}"))' for d in sorted(deps)]
                (root / mod / "build.gradle.kts").write_text(
                    "dependencies {\n" + "\n".join(dep_lines) + "\n}\n",
                    encoding="utf-8",
                )
            # Plant unexpected public class in :ble-clock and <receiver> in :ble-os manifest
            clk = root / "ble-clock/src/main/kotlin/com/noop/ble/clock"
            clk.mkdir(parents=True, exist_ok=True)
            (clk / "Leak.kt").write_text("package com.noop.ble.clock\nclass UnexpectedPublicLeak\n", encoding="utf-8")
            os_main = root / "ble-os/src/main"
            os_main.mkdir(parents=True, exist_ok=True)
            (os_main / "AndroidManifest.xml").write_text(
                '<manifest><application><receiver android:name=".BadReceiver"/></application></manifest>\n',
                encoding="utf-8",
            )
            v = sg.check_ble_graph_and_visibility(root)
            sinks = {(x.code, x.sink) for x in v}
            self.assertIn(("BLE_VISIBILITY", "UnexpectedPublicLeak"), sinks)
            self.assertIn(("BLE_VISIBILITY", "<receiver>"), sinks)


class Round3AntiRegressionGateTest(unittest.TestCase):
    def test_negative_core_runtime_call_on_main_fails_and_io_passes(self) -> None:
        bad_main = """
        package com.noop.ui
        import com.noop.core.CoreRuntime

        @Composable
        fun BadScreen() {
            LaunchedEffect(Unit) {
                val res = CoreRuntime.call("health.write", "{}")
            }
        }
        """
        v = sg.analyze_kotlin_source(bad_main, "BadScreen.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].code, "MAIN_THREAD_BLOCKING_SINK")
        self.assertEqual(v[0].sink, "CoreRuntime.call")
        self.assertEqual(sg.BLOCKING_SINKS[("CoreRuntime", "call")], "JNI_DB")

        bad_aliased_repo = """
        package com.noop.data
        import com.noop.core.CoreRuntime as CR

        class Writer {
            suspend fun write(): String? {
                return CR.call("health.write", "{}")
            }
        }
        """
        unsafe, repo_v = sg.find_unsafe_suspend_helpers(bad_aliased_repo, "Writer.kt")
        self.assertIn("write", unsafe)
        self.assertEqual(len(repo_v), 1)
        self.assertEqual(repo_v[0].sink, "CoreRuntime.call")

        safe_io = """
        package com.noop.ui
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.withContext
        import com.noop.core.CoreRuntime

        @Composable
        fun GoodScreen() {
            LaunchedEffect(Unit) {
                val res = withContext(Dispatchers.IO) {
                    CoreRuntime.call("health.write", "{}")
                }
            }
        }
        """
        self.assertEqual(sg.analyze_kotlin_source(safe_io, "GoodScreen.kt", assume_ui_file=True), [])

    def test_numeric_underscore_does_not_mask_blocking_call(self) -> None:
        src = """
        import com.noop.core.CoreRuntime

        @Composable
        fun TimeoutScreen() {
            val timeoutMs = 1_000_000L
            val mask = 0xDEAD_BEEF
            val x = CoreRuntime.call("op", "{}")
        }
        """
        tokens = sg.tokenize_kotlin(src)
        numbers = [t.value for t in tokens if t.kind == "NUMBER"]
        self.assertIn("1_000_000L", numbers)
        self.assertIn("0xDEAD_BEEF", numbers)
        v = sg.analyze_kotlin_source(src, "TimeoutScreen.kt", assume_ui_file=True)
        self.assertEqual(len(v), 1)
        self.assertEqual(v[0].sink, "CoreRuntime.call")

    def test_single_pass_shared_cache_reused_across_p07_and_ble(self) -> None:
        cache = sg.KotlinFileCache()
        report = sg.scan_repository_targets(cache=cache)
        self.assertEqual(report["status"], "PASS")
        self.assertEqual(cache.lex_count, len(cache))
        # P07 files overlap with BLE files, and :ble-* files are checked by both visibility and per-file rules
        self.assertGreater(cache.cache_hits, 0)

    def test_extensible_ble_arch_rule_registration_works_via_extra_rules(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "settings.gradle.kts").write_text(
                "\n".join(f'include("{p}")' for p in sorted(sg.BLE_EXPECTED_SETTINGS_PROJECTS)) + "\n",
                encoding="utf-8",
            )
            for proj, deps in sg.BLE_EXPECTED_PROJECT_EDGES.items():
                mod = proj.lstrip(":")
                (root / mod).mkdir(parents=True, exist_ok=True)
                dep_lines = [f'    implementation(project("{d}"))' for d in sorted(deps)]
                (root / mod / "build.gradle.kts").write_text(
                    "dependencies {\n" + "\n".join(dep_lines) + "\n}\n",
                    encoding="utf-8",
                )
            ble_dir = root / "app/src/main/java/com/noop/ble"
            ble_dir.mkdir(parents=True, exist_ok=True)
            (ble_dir / "WhoopBleClient.kt").write_text(
                "package com.noop.ble\nclass WhoopBleClient { internal val assembly = Any() }\n",
                encoding="utf-8",
            )
            custom_file = root / "app/src/main/java/com/noop/ui/Custom.kt"
            custom_file.parent.mkdir(parents=True, exist_ok=True)
            custom_file.write_text("package com.noop.ui\nfun forbiddenApi() = Unit\n", encoding="utf-8")

            custom_rule = sg.KotlinFileRule(
                name="test_r5_custom_rule",
                predicate=lambda rel, _unit: rel.endswith("Custom.kt"),
                check=lambda unit: [
                    sg.Violation(
                        file=unit.file_label,
                        line=tok.line,
                        code="R5_CUSTOM",
                        sink=tok.value,
                        context="custom",
                        message="custom architectural violation",
                    )
                    for tok in unit.tokens
                    if tok.kind == "IDENT" and tok.value == "forbiddenApi"
                ],
            )
            report = sg.scan_ble_targets(android_root=root, extra_rules=(custom_rule,))
            self.assertTrue(any(v["code"] == "R5_CUSTOM" and v["sink"] == "forbiddenApi" for v in report["ble_violations"]))

    def test_source_guard_facade_line_count_ceiling_le_450(self) -> None:
        facade_path = sg.REPO_ROOT / "tools" / "perf" / "source_guard.py"
        line_count = len(facade_path.read_text(encoding="utf-8").splitlines())
        self.assertLessEqual(
            line_count,
            450,
            f"tools/perf/source_guard.py grew to {line_count} lines (ceiling 450)",
        )

    def test_zero_network_zero_subprocess_ast_purity(self) -> None:
        forbidden_modules = {
            "subprocess",
            "socket",
            "ssl",
            "http",
            "urllib",
            "urllib3",
            "requests",
            "httpx",
            "aiohttp",
            "ftplib",
            "smtplib",
            "telnetlib",
            "xmlrpc",
            "asyncio",
            "multiprocessing",
            "pty",
            "os",
        }
        forbidden_calls = {"eval", "exec", "__import__", "compile"}
        targets = [
            sg.REPO_ROOT / "tools" / "perf" / "source_guard.py",
            sg.REPO_ROOT / "tools" / "perf" / "kotlin_lex.py",
            sg.REPO_ROOT / "tools" / "perf" / "p07_main_thread.py",
            sg.REPO_ROOT / "tools" / "architecture" / "ble_guard.py",
        ]
        for path in targets:
            self.assertTrue(path.is_file(), f"Missing target module: {path}")
            tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    for alias in node.names:
                        top = alias.name.split(".", 1)[0]
                        self.assertNotIn(top, forbidden_modules, f"{path} imports forbidden module {alias.name}")
                elif isinstance(node, ast.ImportFrom) and node.module:
                    top = node.module.split(".", 1)[0]
                    self.assertNotIn(top, forbidden_modules, f"{path} imports from forbidden module {node.module}")
                elif isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
                    self.assertNotIn(
                        node.func.id,
                        forbidden_calls,
                        f"{path} calls forbidden builtin {node.func.id}()",
                    )

    def test_cli_json_and_repo_root_flag(self) -> None:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = sg.main(["--json", "--repo-root", str(sg.REPO_ROOT)])
        self.assertEqual(rc, 0)
        data = json.loads(buf.getvalue())
        self.assertEqual(data["schema_version"], "w62-source-guard-v1")
        self.assertEqual(data["status"], "PASS")
        self.assertEqual(data["blocking_db_violation_count"], 0)
        self.assertEqual(data["ble_violation_count"], 0)
        self.assertLessEqual(data["main_activity_line_count"], sg.MAIN_ACTIVITY_LINE_CEILING)


class Round6AntiRegressionGuardTest(unittest.TestCase):
    def test_main_activity_line_ceiling_negative_and_positive(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            ma = Path(td) / "MainActivity.kt"
            ma.write_text("\n".join(["// line"] * 501) + "\n", encoding="utf-8")
            count, v = sg.check_main_activity_size(ma, ceiling=500)
            self.assertEqual(count, 501)
            self.assertEqual(len(v), 1)
            self.assertEqual(v[0].code, "MAIN_ACTIVITY_LINE_CEILING")

            ma.write_text("\n".join(["// line"] * 500) + "\n", encoding="utf-8")
            count_ok, v_ok = sg.check_main_activity_size(ma, ceiling=500)
            self.assertEqual(count_ok, 500)
            self.assertEqual(v_ok, [])

            count_missing, v_missing = sg.check_main_activity_size(Path(td) / "Missing.kt", ceiling=500)
            self.assertEqual(count_missing, 0)
            self.assertEqual(len(v_missing), 1)
            self.assertEqual(v_missing[0].code, "BLE_MISSING_TARGET")

    def test_raw_prefs_and_key_guard_negative_and_positive(self) -> None:
        bad_src = '''
        package com.noop.ble
        import android.content.Context
        private const val ALIAS = "noop_prefs"
        fun bad(ctx: Context) {
            val a = ctx.getSharedPreferences("noop_prefs", Context.MODE_PRIVATE)
            val b = ctx.getSharedPreferences(PuffinExperiment.KEY, Context.MODE_PRIVATE)
            val c = a.getString("noop.lastDeviceAddress", null)
        }
        '''
        v = sg.analyze_raw_prefs_and_key_guard(bad_src, "app/src/main/java/com/noop/ble/BadPrefs.kt")
        codes = {x.code for x in v}
        sinks = {x.sink for x in v}
        self.assertEqual(codes, {"RAW_PREFS_AND_KEY_GUARD"})
        self.assertIn('"noop_prefs"', sinks)
        self.assertIn('getSharedPreferences("noop_prefs")', sinks)
        self.assertIn("getSharedPreferences(PuffinExperiment.KEY)", sinks)
        self.assertIn('"noop.lastDeviceAddress"', sinks)

        # Positive: canonical NoopPrefs.NAME / NoopPrefs.of(ctx) / PuffinExperiment.PREFS / KEY_LAST_DEVICE_ADDR
        # and comments mentioning "noop_prefs" or "noop.lastDeviceAddress" pass cleanly.
        good_src = '''
        package com.noop.ble
        import android.content.Context
        import com.noop.prefs.NoopPrefs
        // Stored in "noop_prefs" with "noop.lastDeviceAddress" and PuffinExperiment.KEY
        private const val LEGACY_ECG_PREFS_MIGRATION_FILE = "noopPuffinExperiments"
        fun good(ctx: Context) {
            val a = NoopPrefs.of(ctx)
            val b = ctx.getSharedPreferences(NoopPrefs.NAME, Context.MODE_PRIVATE)
            val c = ctx.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
            val d = ctx.getSharedPreferences(LEGACY_ECG_PREFS_MIGRATION_FILE, Context.MODE_PRIVATE)
            val e = a.getString(NoopPrefs.KEY_LAST_DEVICE_ADDR, null)
        }
        '''
        self.assertEqual(
            sg.analyze_raw_prefs_and_key_guard(good_src, "app/src/main/java/com/noop/ble/GoodPrefs.kt"),
            [],
        )

        # Positive: NoopPrefs.kt itself is allowed to define NAME = "noop_prefs" and KEY_LAST_DEVICE_ADDR.
        noop_prefs_src = '''
        package com.noop.prefs
        object NoopPrefs {
            const val NAME = "noop_prefs"
            const val KEY_LAST_DEVICE_ADDR = "noop.lastDeviceAddress"
        }
        '''
        self.assertEqual(
            sg.analyze_raw_prefs_and_key_guard(noop_prefs_src, sg.NOOP_PREFS_REL),
            [],
        )

    def test_ble_dead_internal_impl_negative_and_positive(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            gatt_dir = root / "ble-gatt/src/main/java/com/noop/ble/gatt"
            gatt_dir.mkdir(parents=True, exist_ok=True)
            # Dead scaffold with self-referential companion only -> must FAIL
            (gatt_dir / "DeadScaffold.kt").write_text(
                """
                package com.noop.ble.gatt
                internal class DeadScaffold {
                    companion object {
                        fun unused(): DeadScaffold = DeadScaffold()
                    }
                }
                """,
                encoding="utf-8",
            )
            # Live impl referenced by sibling class in same file (like BleScanBudget -> BudgetedScan) -> must PASS
            (gatt_dir / "LiveImpl.kt").write_text(
                """
                package com.noop.ble.gatt
                internal class LiveImpl
                class PublicWrapper internal constructor(private val impl: LiveImpl)
                """,
                encoding="utf-8",
            )
            # Unused import alone in another file must NOT rescue DeadScaffold
            app_dir = root / "app/src/main/java/com/noop/ble"
            app_dir.mkdir(parents=True, exist_ok=True)
            (app_dir / "UnusedImporter.kt").write_text(
                """
                package com.noop.ble
                import com.noop.ble.gatt.DeadScaffold
                // DeadScaffold in comment does not count either
                fun noop() = Unit
                """,
                encoding="utf-8",
            )
            reqs = {"ble-gatt": (("class", "DeadScaffold"), ("class", "LiveImpl"))}
            v = sg.check_ble_dead_internal_impls(root, required_impls=reqs)
            self.assertEqual(len(v), 1)
            self.assertEqual(v[0].code, "BLE_DEAD_INTERNAL_IMPL")
            self.assertEqual(v[0].sink, "DeadScaffold")

            # Add a real production caller -> passes cleanly
            (gatt_dir / "Caller.kt").write_text(
                "package com.noop.ble.gatt\ninternal fun make() = DeadScaffold()\n",
                encoding="utf-8",
            )
            self.assertEqual(sg.check_ble_dead_internal_impls(root, required_impls=reqs), [])

    def test_dead_scaffolds_removed_from_required_internal_impls(self) -> None:
        self.assertNotIn(("class", "GattConnection"), sg.BLE_REQUIRED_INTERNAL_IMPLS["ble-gatt"])
        self.assertNotIn(("class", "OffloadTimers"), sg.BLE_REQUIRED_INTERNAL_IMPLS["ble-offload"])


class Round7AntiRegressionGuardTest(unittest.TestCase):
    def test_no_simple_date_format_daykey_negative_and_positive(self) -> None:
        bad_src = '''
        package com.noop.ui
        import java.text.SimpleDateFormat
        import java.text.SimpleDateFormat as SDF
        import java.util.Locale
        fun bad() {
            val a = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val b = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val c = SDF("yyyy-MM-dd", Locale.US)
            val d = SimpleDateFormat(pattern = "yyyy-MM-dd", Locale.US)
        }
        '''
        v = sg.analyze_no_simple_date_format_daykey(bad_src, "app/src/main/java/com/noop/ui/BadDay.kt")
        self.assertEqual(len(v), 4)
        self.assertEqual({x.code for x in v}, {"NO_SIMPLE_DATE_FORMAT_DAYKEY"})

        # Positive: DayKey, other patterns ("yyyy-MM-dd HH:mm", "d MMM yyyy"), and comments pass cleanly.
        good_src = '''
        package com.noop.ui
        import com.noop.core.DayKey
        import java.text.SimpleDateFormat
        import java.util.Locale
        // Never use SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fun good(ms: Long): String {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(ms)
            val pretty = SimpleDateFormat("d MMM yyyy", Locale.US).format(ms)
            return DayKey.format(ms) + ts + pretty
        }
        '''
        self.assertEqual(
            sg.analyze_no_simple_date_format_daykey(good_src, "app/src/main/java/com/noop/ui/GoodDay.kt"),
            [],
        )

    def test_suspend_run_catching_hits_and_ratchet_negative_and_positive(self) -> None:
        src = """
        package com.noop.data
        import com.noop.core.runCatchingCancellable
        import kotlin.runCatching as rawCatch

        class Repo {
            suspend fun badBlock(): Int {
                val a = runCatching { 1 }.getOrDefault(0)
                val b = rawCatch { 2 }.getOrDefault(0)
                val ok = runCatchingCancellable { 3 }.getOrDefault(0)
                return a + b + ok
            }

            suspend fun badExpr() = runCatching { 42 }

            fun nonSuspendAllowed(): Int {
                suspend fun nestedLocal(): Int = runCatching { 7 }.getOrDefault(0)
                return runCatching { 99 }.getOrDefault(0)
            }
        }
        """
        hits = sg.find_suspend_run_catching_hits(src, "app/src/main/java/com/noop/data/Repo.kt")
        self.assertEqual(len(hits), 4)
        self.assertEqual([fn for _, fn in hits], ["badBlock", "badBlock", "badExpr", "nestedLocal"])

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            repo_dir = root / "app/src/main/java/com/noop/data"
            repo_dir.mkdir(parents=True, exist_ok=True)
            (repo_dir / "Repo.kt").write_text(src, encoding="utf-8")

            # Ratchet fails when observed count (4) exceeds ceiling (3)
            count_fail, v_fail = sg.check_suspend_run_catching_ratchet(root, ceiling=3)
            self.assertEqual(count_fail, 4)
            self.assertEqual(len(v_fail), 1)
            self.assertEqual(v_fail[0].code, "SUSPEND_RUN_CATCHING")

            # Ratchet passes when observed count (4) is at or below ceiling (4)
            count_ok, v_ok = sg.check_suspend_run_catching_ratchet(root, ceiling=4)
            self.assertEqual(count_ok, 4)
            self.assertEqual(v_ok, [])

        # Live repository ceiling must be <= 100 and strictly enforced
        self.assertLessEqual(sg.SUSPEND_RUN_CATCHING_CEILING, 100)
        report = sg.scan_repository_targets()
        self.assertEqual(report["status"], "PASS")
        self.assertLessEqual(report["suspend_run_catching_count"], sg.SUSPEND_RUN_CATCHING_CEILING)

    def test_decl_token_span_private_constructor_does_not_rescue_dead_impl(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            gatt_dir = root / "ble-gatt/src/main/java/com/noop/ble/gatt"
            gatt_dir.mkdir(parents=True, exist_ok=True)
            # Round 6 L1 regression test: visibility modifier on primary constructor must NOT
            # terminate _decl_token_span early and let companion self-refs rescue a dead class.
            (gatt_dir / "DeadPrivateCtor.kt").write_text(
                """
                package com.noop.ble.gatt
                internal class DeadPrivateCtor private constructor() {
                    companion object {
                        fun unused(): DeadPrivateCtor = DeadPrivateCtor()
                    }
                }
                """,
                encoding="utf-8",
            )
            reqs = {"ble-gatt": (("class", "DeadPrivateCtor"),)}
            v = sg.check_ble_dead_internal_impls(root, required_impls=reqs)
            self.assertEqual(len(v), 1)
            self.assertEqual(v[0].code, "BLE_DEAD_INTERNAL_IMPL")
            self.assertEqual(v[0].sink, "DeadPrivateCtor")

            # External caller rescues it cleanly
            (gatt_dir / "LiveCaller.kt").write_text(
                "package com.noop.ble.gatt\ninternal fun make() = DeadPrivateCtor.unused()\n",
                encoding="utf-8",
            )
            self.assertEqual(sg.check_ble_dead_internal_impls(root, required_impls=reqs), [])


class Round9LayerBoundaryGuardTest(unittest.TestCase):
    def test_no_non_ui_to_forge_import_negative_and_positive(self) -> None:
        bad_src = '''
        package com.noop.core
        import com.noop.ui.forge.dismissedTrainingWorkouts
        import com.noop.ui.forge.ForgeTrainingScreen as FTS
        import com.noop.ui.forge.*

        fun bad(ctx: Any): String {
            val a = com.noop.ui.forge.dismissedTrainingWorkouts(ctx)
            return "${com.noop.ui.forge.ForgeTheme.name}:$a"
        }
        '''
        v = sg.analyze_no_non_ui_to_forge_import(
            bad_src, "app/src/main/java/com/noop/core/CoreCoach.kt"
        )
        codes = {x.code for x in v}
        sinks = {x.sink for x in v}
        self.assertEqual(codes, {"NO_NON_UI_TO_FORGE_IMPORT"})
        self.assertEqual(len(v), 5)
        self.assertIn("import:com.noop.ui.forge.dismissedTrainingWorkouts", sinks)
        self.assertIn("import:com.noop.ui.forge.ForgeTrainingScreen", sinks)
        self.assertIn("import:com.noop.ui.forge.*", sinks)
        self.assertIn("com.noop.ui.forge.dismissedTrainingWorkouts", sinks)
        self.assertIn("com.noop.ui.forge.ForgeTheme.name", sinks)

        # Positive: clean prefs import + comments/plain strings mentioning com.noop.ui.forge pass.
        good_src = '''
        package com.noop.core
        import com.noop.prefs.ProfileStore
        import com.noop.prefs.dismissedTrainingWorkouts
        // Previously imported com.noop.ui.forge.dismissedTrainingWorkouts
        fun good(ctx: Any): String {
            val label = "migrated out of com.noop.ui.forge"
            val d = dismissedTrainingWorkouts(ctx)
            return "$label:$d"
        }
        '''
        self.assertEqual(
            sg.analyze_no_non_ui_to_forge_import(
                good_src, "app/src/main/java/com/noop/core/CoreCoach.kt"
            ),
            [],
        )

        # Scope predicate: non-UI packages match; UI packages do not.
        self.assertTrue(sg.is_non_ui_app_file("app/src/main/java/com/noop/core/CoreCoach.kt"))
        self.assertTrue(sg.is_non_ui_app_file("app/src/main/java/com/noop/prefs/UnitPrefs.kt"))
        self.assertTrue(sg.is_non_ui_app_file("app/src/main/java/com/noop/ble/StrapLogArchive.kt"))
        self.assertFalse(sg.is_non_ui_app_file("app/src/main/java/com/noop/ui/AppViewModel.kt"))
        self.assertFalse(sg.is_non_ui_app_file("app/src/main/java/com/noop/ui/forge/ForgeToday.kt"))

    def test_non_ui_to_ui_import_ratchet_negative_and_positive(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            core_dir = root / "app/src/main/java/com/noop/core"
            core_dir.mkdir(parents=True, exist_ok=True)
            (core_dir / "SampleCore.kt").write_text(
                """
                package com.noop.core
                import com.noop.prefs.ProfileStore
                import com.noop.ui.AppLanguagePrefs
                import com.noop.ui.JournalCatalogItem as JCI
                // import com.noop.ui.CommentedOut
                fun ok() = "import com.noop.ui.InString"
                """,
                encoding="utf-8",
            )
            notif_dir = root / "app/src/main/java/com/noop/notif"
            notif_dir.mkdir(parents=True, exist_ok=True)
            (notif_dir / "SampleNotif.kt").write_text(
                """
                package com.noop.notif
                import com.noop.ui.appLaunchIntent
                fun launch() = Unit
                """,
                encoding="utf-8",
            )
            # UI file importing another UI symbol must NOT count toward non-UI ratchet.
            ui_dir = root / "app/src/main/java/com/noop/ui/goose"
            ui_dir.mkdir(parents=True, exist_ok=True)
            (ui_dir / "SampleGoose.kt").write_text(
                """
                package com.noop.ui.goose
                import com.noop.ui.AppViewModel
                fun ui() = Unit
                """,
                encoding="utf-8",
            )

            # 3 total non-UI -> com.noop.ui.* imports: ceiling 2 must FAIL, ceiling 3 must PASS.
            count_fail, v_fail = sg.check_non_ui_to_ui_import_ratchet(root, ceiling=2)
            self.assertEqual(count_fail, 3)
            self.assertEqual(len(v_fail), 1)
            self.assertEqual(v_fail[0].code, "NON_UI_TO_UI_IMPORT")

            count_ok, v_ok = sg.check_non_ui_to_ui_import_ratchet(root, ceiling=3)
            self.assertEqual(count_ok, 3)
            self.assertEqual(v_ok, [])

        # Live repository assertions: 0 non-UI -> ui.forge leaks and non-UI -> ui locked at ceiling.
        report = sg.scan_repository_targets()
        self.assertEqual(report["status"], "PASS")
        self.assertEqual(report["non_ui_to_ui_import_count"], sg.NON_UI_TO_UI_IMPORT_CEILING)
        self.assertLessEqual(report["non_ui_to_ui_import_count"], 42)
        self.assertFalse(
            any(v["code"] == "NO_NON_UI_TO_FORGE_IMPORT" for v in report["ble_violations"])
        )

    def test_link_handshake_wrapper_deleted_and_removed_from_guards(self) -> None:
        self.assertNotIn(("class", "LinkHandshake"), sg.BLE_REQUIRED_INTERNAL_IMPLS["ble-link"])
        self.assertNotIn("LinkHandshake", sg.BLE_ALLOWED_PUBLIC_API["ble-link"])
        handshake_path = (
            sg.REPO_ROOT
            / "noop-android/android/ble-link/src/main/java/com/noop/ble/link/LinkHandshake.kt"
        )
        self.assertFalse(handshake_path.exists())



class R602aGooseOpMainThreadGuardTest(unittest.TestCase):
    """R6 §2.4: `goose.*` snapshot ops never run on main; the bench op never ships in production sources."""

    def _codes(self, src: str, **kw: object) -> list:
        return [v.code for v in sg.p07.analyze_goose_ops(src, "app/src/main/java/com/noop/ui/goose/X.kt", **kw)]

    def test_negative_goose_op_in_composable_fails(self) -> None:
        src = """
        import com.noop.core.CoreRuntime
        @Composable
        fun Today() {
            val json = CoreRuntime.call("goose.today", "{}")
            Text(json ?: "")
        }
        """
        self.assertEqual(self._codes(src), ["GOOSE_OP_ON_MAIN"])

    def test_negative_goose_op_in_remember_and_with_context_main_fails(self) -> None:
        src = """
        import com.noop.core.CoreRuntime as CR
        @Composable
        fun Doses() { val s = remember { CR.call("goose.substances", "{}") } }
        class VM {
            suspend fun load() = withContext(Dispatchers.Main) { SwiftCore.call("goose.doseDetail", "{}") }
            fun refresh() { viewModelScope.launch(Dispatchers.Main.immediate) { CoreRuntime.call("goose.trends", "{}") } }
        }
        """
        self.assertEqual(self._codes(src), ["GOOSE_OP_ON_MAIN"] * 3)

    def test_negative_helper_holding_goose_op_called_from_composable_fails(self) -> None:
        helper = sg.kl.lex_kotlin('fun loadFood(day: String) = CoreRuntime.call("goose.food", day)\n')
        self.assertEqual(sg.p07.goose_op_helpers(helper), {"loadFood"})
        src = """
        @Composable
        fun Food(day: String) { val rows = loadFood(day) }
        """
        self.assertEqual(self._codes(src, helpers={"loadFood"}), ["TRANSITIVE_GOOSE_OP_ON_MAIN"])

    def test_negative_bench_op_in_production_fails(self) -> None:
        src = """
        suspend fun bench() = withContext(Dispatchers.IO) { CoreRuntime.call("goose.benchSnapshot", "{}") }
        """
        self.assertEqual(self._codes(src), ["GOOSE_BENCH_OP_IN_PRODUCTION"])
        self.assertEqual(self._codes(src, production=False), [])

    def test_positive_goose_op_off_main_passes(self) -> None:
        src = """
        import com.noop.core.CoreRuntime
        @Composable
        fun Today(vm: VM) {
            LaunchedEffect(Unit) { val s = withContext(Dispatchers.IO) { CoreRuntime.call("goose.today", "{}") } }
            val trends by produceState(initialValue = "") {
                value = withContext(Dispatchers.Default) { CoreRuntime.call("goose.trends", "{}") ?: "" }
            }
            val other = remember { CoreRuntime.call("read.sleepEpochs", "{}") }  // not a goose op: P07's own scan
        }
        class VM {
            fun refresh() { ioScope.launch { CoreRuntime.call("goose.substances", "{}") } }
            suspend fun detail() = withContext(Dispatchers.IO) { CoreRuntime.call("goose.doseDetail", "{}") }
            fun worker() = Thread { CoreRuntime.call("goose.food", "{}") }
        }
        """
        self.assertEqual(self._codes(src), [])

    def test_scan_covers_every_module_main_and_skips_android_test(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            main = root / "biohack-core/src/main/java/com/noop/x"
            test = root / "app/src/androidTest/java/com/noop/core"
            main.mkdir(parents=True)
            test.mkdir(parents=True)
            (main / "Leak.kt").write_text(
                '@Composable\nfun Leak() { CoreRuntime.call("goose.today", "{}") }\n', encoding="utf-8")
            (test / "Bench.kt").write_text(
                'fun bench() = CoreRuntime.call("goose.benchSnapshot", "{}")\n', encoding="utf-8")
            files, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual(files, ["biohack-core/src/main/java/com/noop/x/Leak.kt"])
            self.assertEqual([v.code for v in violations], ["GOOSE_OP_ON_MAIN"])

    def test_live_repository_has_no_goose_op_on_main_and_bench_only_in_android_test(self) -> None:
        report = sg.scan_repository_targets()
        self.assertEqual(report["status"], "PASS")
        self.assertFalse(any("GOOSE" in v["code"] for v in report["blocking_db_violations"]))
        bench = (sg.REPO_ROOT / "noop-android/android/app/src/androidTest/java/com/noop/core"
                 / "GooseSnapshotLatencyBenchTest.kt")
        self.assertTrue(bench.is_file())
        self.assertIn('"goose.benchSnapshot"', bench.read_text(encoding="utf-8"))

class R602bGooseOpIndirectionGuardTest(unittest.TestCase):
    """D42-1 (review F-1): the `goose.*` guard follows the core façade idiom, op constants, suspend helpers and helper
    chains, and still passes helpers that only ever run inside an IO/Default boundary."""

    LABEL = "app/src/main/java/com/noop/ui/goose/X.kt"

    def _codes(self, src: str, **kw: object) -> list:
        return [v.code for v in sg.p07.analyze_goose_ops(src, self.LABEL, **kw)]

    def test_negative_same_file_call_wrapper_fails(self) -> None:
        src = """
        object CoreGoose {
            private fun call(op: String, args: String): String? = CoreRuntime.call(op, args)
            fun today(): String? = call("goose.todayCore", "{}")
        }
        @Composable
        fun Today() {
            val a = CoreGoose.today()
            val b = call("goose.trends", "{}")
        }
        """
        self.assertEqual(self._codes(src), ["TRANSITIVE_GOOSE_OP_ON_MAIN", "GOOSE_OP_ON_MAIN"])

    def test_negative_wrapper_probe_across_files_fails_the_scan(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            core = root / "ble-native/src/main/java/com/noop/core"
            ui = root / "app/src/main/java/com/noop/ui/biohack"
            core.mkdir(parents=True)
            ui.mkdir(parents=True)
            (core / "CoreGooseProbe.kt").write_text(
                "object CoreGooseProbe {\n"
                "    private fun call(op: String, args: String) = SwiftCore.call(op, args)\n"
                '    fun today() = call("goose.todayCore", "{}")\n'
                "}\n", encoding="utf-8")
            (ui / "Screen.kt").write_text(
                "@Composable\nfun Screen() { val json = CoreGooseProbe.today() }\n", encoding="utf-8")
            files, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertIn("app/src/main/java/com/noop/ui/biohack/Screen.kt", files)
            self.assertEqual([(v.code, Path(v.file).name) for v in violations],
                             [("TRANSITIVE_GOOSE_OP_ON_MAIN", "Screen.kt")])

    def test_negative_const_op_through_owner_and_wrapper_fails(self) -> None:
        src = """
        private const val OP_TODAY = "goose.todayCore"
        object GooseOps { const val TRENDS: String = "goose.trends" }
        private fun call(op: String, args: String) = CoreRuntime.call(op, args)
        @Composable
        fun Today() {
            val a = CoreRuntime.call(OP_TODAY, "{}")
            val b = SwiftCore.call(GooseOps.TRENDS, "{}")
            val c = call(OP_TODAY, "{}")
        }
        """
        self.assertEqual(self._codes(src), ["GOOSE_OP_ON_MAIN"] * 3)
        self.assertEqual(sg.p07.goose_op_constants(sg.kl.lex_kotlin(src)),
                         {"OP_TODAY": "goose.todayCore", "TRENDS": "goose.trends"})

    def test_negative_const_defined_in_another_file_fails_the_scan(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            pkg = root / "app/src/main/java/com/noop/ui/goose"
            pkg.mkdir(parents=True)
            (pkg / "GooseOps.kt").write_text('object GooseOps { const val FOOD = "goose.foodDay" }\n', encoding="utf-8")
            (pkg / "Food.kt").write_text(
                '@Composable\nfun Food() { val s = CoreRuntime.call(GooseOps.FOOD, "{}") }\n', encoding="utf-8")
            _, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual([(v.code, Path(v.file).name) for v in violations], [("GOOSE_OP_ON_MAIN", "Food.kt")])

    def test_negative_suspend_helper_without_dispatcher_from_launched_effect_fails(self) -> None:
        src = """
        suspend fun loadToday(): String? = CoreRuntime.call("goose.todayCore", "{}")
        @Composable
        fun Today() {
            LaunchedEffect(Unit) { val s = loadToday() }
        }
        class VM { fun refresh() { viewModelScope.launch(Dispatchers.Main) { loadToday() } } }
        @Composable
        fun Direct() { val s = remember { loadToday() } }
        """
        self.assertEqual(sg.p07.goose_op_helpers(sg.kl.lex_kotlin(src)), {"loadToday"})
        self.assertEqual(self._codes(src), ["TRANSITIVE_GOOSE_OP_ON_MAIN"] * 3)

    def test_negative_two_level_helper_chain_fails(self) -> None:
        src = """
        fun fetchSnapshot(day: String) = CoreRuntime.call("goose.substancesCore", day)
        fun buildScreen(day: String) = parse(fetchSnapshot(day))
        @Composable
        fun Substances(day: String) { val model = buildScreen(day) }
        """
        unit = sg.kl.lex_kotlin(src)
        self.assertEqual(sg.p07.goose_op_helpers(unit), {"fetchSnapshot"})
        self.assertEqual(sg.p07.goose_op_helpers(unit, {"fetchSnapshot"}), {"fetchSnapshot", "buildScreen"})
        self.assertEqual(self._codes(src), ["TRANSITIVE_GOOSE_OP_ON_MAIN"])

    def test_negative_two_level_chain_across_files_fails_the_scan(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            core = root / "ble-native/src/main/java/com/noop/core"
            ui = root / "app/src/main/java/com/noop/ui/trends"
            core.mkdir(parents=True)
            ui.mkdir(parents=True)
            (core / "CoreGoose.kt").write_text('fun trendsJson() = CoreRuntime.call("goose.trends", "{}")\n',
                                               encoding="utf-8")
            (ui / "TrendsModel.kt").write_text("fun trendsModel() = decode(trendsJson())\n", encoding="utf-8")
            (ui / "TrendsScreen.kt").write_text("@Composable\nfun Trends() { val m = trendsModel() }\n",
                                                encoding="utf-8")
            _, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual([(v.code, Path(v.file).name) for v in violations],
                             [("TRANSITIVE_GOOSE_OP_ON_MAIN", "TrendsScreen.kt")])

    def test_positive_helpers_only_inside_worker_boundaries_pass(self) -> None:
        src = """
        private const val OP_TODAY = "goose.todayCore"
        private fun call(op: String, args: String) = CoreRuntime.call(op, args)
        fun loadToday() = call(OP_TODAY, "{}")
        fun loadTrends() = CoreRuntime.call("goose.trends", "{}")
        fun twoLevel() = loadTrends()
        suspend fun safeFood() = withContext(Dispatchers.IO) { CoreRuntime.call("goose.foodDay", "{}") }
        private suspend fun safeCall(op: String) = withContext(Dispatchers.Default) { SwiftCore.call(op, "{}") }
        @Composable
        fun Today() {
            LaunchedEffect(Unit) {
                val a = withContext(Dispatchers.IO) { loadToday() }
                val b = withContext(Dispatchers.Default) { twoLevel() }
                val c = safeFood()
                val d = safeCall("goose.doseDetailCore")
            }
            val e by produceState(initialValue = "") { value = withContext(Dispatchers.IO) { loadTrends() ?: "" } }
        }
        class VM { fun refresh() { ioScope.launch { loadToday(); twoLevel() } } }
        """
        unit = sg.kl.lex_kotlin(src)
        self.assertEqual(sg.p07.goose_op_helpers(unit), {"loadToday", "loadTrends"})
        self.assertEqual(self._codes(src), [])


class SprawlGuardTest(unittest.TestCase):
    def scan(self, rel: Path, text: str) -> list[tuple[str, str, int]]:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / rel
            path.parent.mkdir(parents=True)
            path.write_text(text, encoding="utf-8")
            kotlin_root = root / sg.KOTLIN_ROOT.relative_to(sg.REPO_ROOT)
            return [(v.code, v.file, v.line) for v in sg._check_sprawl(root, kotlin_root, sg.KotlinFileCache())]

    def test_retired_fallback_analytics_cannot_return(self) -> None:
        analytics = sg.KOTLIN_ROOT.relative_to(sg.REPO_ROOT) / "analytics"
        for name in ("AnalyticsEngine.kt", "IntelligenceEngine.kt", "SleepStager.kt", "SleepStagerV2.kt", "NightlyVitals.kt"):
            with self.subTest(file=name):
                rel = analytics / name
                self.assertEqual(self.scan(rel, "package com.noop.analytics\n"),
                                 [("SPRAWL_LINE_LIMIT", rel.as_posix(), 1)])

    def test_core_sql_cannot_add_one_line(self) -> None:
        rel = sg._CORE_SQL
        body = (sg.REPO_ROOT / rel).read_text(encoding="utf-8")
        self.assertEqual(self.scan(rel, body), [])
        self.assertEqual(self.scan(rel, body + "\n"),
                         [("SPRAWL_LINE_LIMIT", rel.as_posix(), sg._CORE_SQL_LINE_CEILING + 1)])
        self.assertEqual(self.scan(rel, body.replace("\n\n", "\n", 1)), [])

    def test_core_sql_cannot_trade_a_line_for_stream_write_opcode(self) -> None:
        rel = sg._CORE_SQL
        body = (sg.REPO_ROOT / rel).read_text(encoding="utf-8")
        body = body.replace("\n\n", '\nlet op = "streamWrite"\n', 1)
        line = next(i for i, text in enumerate(body.splitlines(), 1) if 'let op = "streamWrite"' in text)
        self.assertEqual(self.scan(rel, body), [("CORE_SQL_BYPASS", rel.as_posix(), line)])

    def test_core_dao_cannot_restore_raw_hr_or_rr_inserts(self) -> None:
        rel = sg.KOTLIN_ROOT.relative_to(sg.REPO_ROOT) / "data" / "CoreWhoopDao.kt"
        for sql in ("INSERT INTO hrSample", "insert or ignore into `hrSampleAlt`",
                    "INSERT INTO main.[rrInterval]", "REPLACE INTO rrInterval"):
            with self.subTest(sql=sql):
                self.assertEqual(self.scan(rel, f'val sql = """{sql} VALUES (?)"""\n'),
                                 [("CORE_SQL_BYPASS", rel.as_posix(), 1)])
        self.assertEqual(self.scan(rel, '// INSERT INTO hrSample\nval sql = "SELECT * FROM hrSample"\n'), [])


class P1E2RecoveryReadAndPurePkCounterexampleTest(unittest.TestCase):
    def test_recovery_read_of_protects_io_lambda_while_unprotected_direct_calls_fail(self) -> None:
        protected_src = """
        import com.noop.core.CoreRead
        import com.noop.ui.recovery.RecoveryRead

        @Composable
        fun Sessions(ctx: Any, day: String, metric: Any) {
            LaunchedEffect(day) {
                val ok = RecoveryRead.of {
                    CoreRead.open(ctx)
                    val row = CoreRead.day(day)
                    val pts = CoreRead.series(metric, "2026-09-01", day)
                    row to pts
                }
            }
        }
        """
        self.assertEqual(sg.analyze_kotlin_source(protected_src, "SessionsScreen.kt", assume_ui_file=True), [])

        unprotected_src = """
        import com.noop.core.CoreRead
        import com.noop.ui.recovery.RecoveryRead
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.withContext

        @Composable
        fun BadSessions(ctx: Any, day: String, metric: Any) {
            LaunchedEffect(day) {
                val ok = RecoveryRead.of { CoreRead.day(day) }
                CoreRead.open(ctx)
                val leakedDay = CoreRead.day(day)
                val leakedSeries = CoreRead.series(metric, "2026-09-01", day)
                val mainFlip = RecoveryRead.of {
                    withContext(Dispatchers.Main) { CoreRead.day(day) }
                }
            }
        }
        """
        v = sg.analyze_kotlin_source(unprotected_src, "BadSessionsScreen.kt", assume_ui_file=True)
        self.assertEqual(
            [(x.code, x.sink) for x in v],
            [
                ("MAIN_THREAD_BLOCKING_SINK", "CoreRead.open"),
                ("MAIN_THREAD_BLOCKING_SINK", "CoreRead.day"),
                ("MAIN_THREAD_BLOCKING_SINK", "CoreRead.series"),
                ("MAIN_THREAD_BLOCKING_SINK", "CoreRead.day"),
            ],
        )

    def test_strain_and_workout_read_helpers_pass_inside_recovery_read_of_and_fail_outside(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            kotlin = root / "com" / "noop"
            (kotlin / "data").mkdir(parents=True)
            (kotlin / "data" / "WhoopRepository.kt").write_text("package com.noop.data\n", encoding="utf-8")
            (kotlin / "NoopApplication.kt").write_text("package com.noop\nclass NoopApplication\n", encoding="utf-8")
            ui_strain = kotlin / "ui" / "strain"
            ui_strain.mkdir(parents=True)
            (kotlin / "ui" / "MainActivity.kt").write_text("package com.noop.ui\nclass MainActivity\n", encoding="utf-8")
            (kotlin / "ui" / "AppViewModel.kt").write_text("package com.noop.ui\nclass AppViewModel\n", encoding="utf-8")
            (kotlin / "ui" / "AutomationsScreen.kt").write_text("package com.noop.ui\n", encoding="utf-8")

            (ui_strain / "StrainDayData.kt").write_text(
                "package com.noop.ui.strain\n"
                "import com.noop.core.CoreRead\n"
                "internal data class StrainDay(val d: String) {\n"
                "    companion object {\n"
                "        suspend fun read(ctx: Any, d: String): StrainDay {\n"
                "            CoreRead.open(ctx)\n"
                "            CoreRead.day(d)\n"
                "            CoreRead.series(d, d, d)\n"
                "            return StrainDay(d)\n"
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (ui_strain / "WorkoutDetailLoad.kt").write_text(
                "package com.noop.ui.strain\n"
                "import com.noop.core.CoreRead\n"
                "internal data class WorkoutRead(val d: String) {\n"
                "    companion object {\n"
                "        suspend fun read(ctx: Any, d: String): WorkoutRead {\n"
                "            CoreRead.open(ctx)\n"
                "            CoreRead.day(d)\n"
                "            return WorkoutRead(d)\n"
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (ui_strain / "ProtectedScreens.kt").write_text(
                "package com.noop.ui.strain\n"
                "import com.noop.ui.recovery.RecoveryRead\n"
                "@Composable\n"
                "fun ProtectedScreens(ctx: Any, d: String) {\n"
                "    LaunchedEffect(d) {\n"
                "        val a = RecoveryRead.of { StrainDay.read(ctx, d) }\n"
                "        val b = RecoveryRead.of { WorkoutRead.read(ctx, d) }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )

            ok_report = sg.scan_p07_targets(kotlin, repo_root=root, android_root=root)
            self.assertEqual(ok_report["status"], "PASS", ok_report["blocking_db_violations"])
            self.assertEqual(ok_report["blocking_db_violation_count"], 0)

            # Unprotected counterexample: calling StrainDay.read / WorkoutRead.read outside RecoveryRead.of MUST fail
            (ui_strain / "UnprotectedCaller.kt").write_text(
                "package com.noop.ui.strain\n"
                "@Composable\n"
                "fun UnprotectedCaller(ctx: Any, d: String) {\n"
                "    LaunchedEffect(d) {\n"
                "        val bad1 = StrainDay.read(ctx, d)\n"
                "        val bad2 = WorkoutRead.read(ctx, d)\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            bad_report = sg.scan_p07_targets(kotlin, repo_root=root, android_root=root)
            self.assertEqual(bad_report["status"], "FAIL")
            self.assertEqual(
                [(v["code"], v["sink"]) for v in bad_report["blocking_db_violations"]],
                [
                    ("TRANSITIVE_MAIN_THREAD_BLOCKING_SINK", "StrainDay.read"),
                    ("TRANSITIVE_MAIN_THREAD_BLOCKING_SINK", "WorkoutRead.read"),
                ],
            )

    def test_call_pure_local_pk_consts_override_global_biohack_consts_and_isolate_helper_closure(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            native_dir = root / "ble-native/src/main/java/com/noop/core"
            app_core = root / "app/src/main/java/com/noop/core"
            app_ui = root / "app/src/main/java/com/noop/ui"
            native_dir.mkdir(parents=True)
            app_core.mkdir(parents=True)
            app_ui.mkdir(parents=True)

            (native_dir / "CoreRuntime.kt").write_text(
                "package com.noop.core\n"
                "object BiohackAdmission {\n"
                "    fun validate(op: String) = Unit\n"
                "}\n"
                "object CoreRuntime {\n"
                "    fun call(op: String, args: String): String? { BiohackAdmission.validate(op); return null }\n"
                '    fun callPure(op: String, json: String): String = "{}"\n'
                "}\n",
                encoding="utf-8",
            )
            (app_core / "CoreBiohack.kt").write_text(
                "package com.noop.core\n"
                "object CoreBiohack {\n"
                '    const val CAFFEINE_AT_BEDTIME = "biohack.caffeineAtBedtime"\n'
                '    fun journalHasEntries(p: String) = CoreRuntime.call("biohack.journalHasEntries", p)\n'
                "}\n"
                "object DoseArchive {\n"
                "    fun validate(p: String) = CoreBiohack.journalHasEntries(p)\n"
                "}\n",
                encoding="utf-8",
            )
            (app_core / "CorePk.kt").write_text(
                "package com.noop.core\n"
                "object CorePk {\n"
                '    const val CAFFEINE_AT_BEDTIME = "pk.caffeineAtBedtime"\n'
                "    private fun ask(op: String, args: String) = CoreRuntime.callPure(op, args)\n"
                '    fun caffeineAtBedtime() = ask(CAFFEINE_AT_BEDTIME, "{}")\n'
                "}\n",
                encoding="utf-8",
            )
            (app_ui / "GoodScreen.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CorePk\n"
                "@Composable\n"
                "fun GoodScreen() { val c = CorePk.caffeineAtBedtime() }\n",
                encoding="utf-8",
            )

            _, ok_violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual(ok_violations, [])

            (app_ui / "BadScreen.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CoreRuntime\n"
                "import com.noop.core.DoseArchive\n"
                "@Composable\n"
                "fun BadScreen() {\n"
                '    val a = DoseArchive.validate("x")\n'
                '    val b = CoreRuntime.callPure("biohack.caffeineAtBedtime", "{}")\n'
                '    val c = CoreRuntime.call("pk.curve", "{}")\n'
                "}\n",
                encoding="utf-8",
            )
            _, bad_violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual(
                [(v.code, Path(v.file).name) for v in bad_violations],
                [
                    ("TRANSITIVE_GOOSE_OP_ON_MAIN", "BadScreen.kt"),
                    ("NON_PURE_OP_IN_CALL_PURE", "BadScreen.kt"),
                    ("PK_OP_VIA_BLOCKING_CALL_ON_MAIN", "BadScreen.kt"),
                ],
            )


class P1E21ExpressionBodyFunScopeTest(unittest.TestCase):
    """P1-E2.1 D-K21-E2: Local expression-body `fun` scope termination and local helper Main-thread detection."""

    def test_protected_io_with_multiline_chained_local_expression_fun_passes(self) -> None:
        # (a) Positive: `withContext(Dispatchers.IO)` wrapping a multiline chained `fun encode() = ...`
        # (including `.put(...)`, `?.let { ... }`, `.apply { ... }`, and a nested IO-only local helper)
        # followed by `timed(LEVEL_CHOICE, { encode() }, { CoreRuntime.call(LEVEL_CHOICE, it) })` -> 0 violations.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            app_core = root / "app/src/main/java/com/noop/core"
            app_ui = root / "app/src/main/java/com/noop/ui"
            app_core.mkdir(parents=True)
            app_ui.mkdir(parents=True)

            (app_core / "CoreBiohack.kt").write_text(
                "package com.noop.core\n"
                "import kotlinx.coroutines.Dispatchers\n"
                "import kotlinx.coroutines.withContext\n"
                "import org.json.JSONObject\n"
                "object CoreBiohack {\n"
                '    const val LEVEL_CHOICE = "biohack.levelChoice"\n'
                "    private inline fun <T> timed(op: String, enc: () -> JSONObject, call: (String) -> String?, dec: (String?) -> T): T =\n"
                "        dec(call(enc().toString()))\n"
                "    suspend fun levelChoice(moment: Long?, figure: String?): String = withContext(Dispatchers.IO) {\n"
                "        fun encode() = JSONObject()\n"
                '            .put("a", 1)\n'
                "            ?.let { it }\n"
                '            .apply { moment?.let { put("momentEpochSec", it) }; figure?.let { put("figureCompoundId", it) } }\n'
                "        fun ioOnlyWarmup() = CoreRuntime.call(LEVEL_CHOICE, \"{}\")\n"
                "        ioOnlyWarmup()\n"
                "        timed(LEVEL_CHOICE, { encode() }, { CoreRuntime.call(LEVEL_CHOICE, it) }) { o ->\n"
                "            fun ids(key: String) = o.orEmpty()\n"
                '            ids("drawn")\n'
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (app_ui / "TodayScreen.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CoreBiohack\n"
                "@Composable\n"
                "fun TodayScreen() {\n"
                "    LaunchedEffect(Unit) {\n"
                '        val c = CoreBiohack.levelChoice(100L, "caffeine")\n'
                "    }\n"
                "}\n",
                encoding="utf-8",
            )

            _, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual(violations, [])

    def test_unprotected_helper_with_local_expression_fun_fails_on_main(self) -> None:
        # (b) Negative 1: Same helper structure WITHOUT `withContext(Dispatchers.IO)` -> FAIL!
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            app_core = root / "app/src/main/java/com/noop/core"
            app_ui = root / "app/src/main/java/com/noop/ui"
            app_core.mkdir(parents=True)
            app_ui.mkdir(parents=True)

            (app_core / "CoreBiohack.kt").write_text(
                "package com.noop.core\n"
                "import org.json.JSONObject\n"
                "object CoreBiohack {\n"
                '    const val LEVEL_CHOICE = "biohack.levelChoice"\n'
                "    private inline fun <T> timed(op: String, enc: () -> JSONObject, call: (String) -> String?, dec: (String?) -> T): T =\n"
                "        dec(call(enc().toString()))\n"
                "    suspend fun levelChoiceUnprotected(moment: Long?): String {\n"
                "        fun encode() = JSONObject()\n"
                '            .put("a", 1)\n'
                '            .apply { moment?.let { put("momentEpochSec", it) } }\n'
                "        return timed(LEVEL_CHOICE, { encode() }, { CoreRuntime.call(LEVEL_CHOICE, it) }) { it.orEmpty() }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (app_ui / "BadScreen.kt").write_text(
                "package com.noop.ui\n"
                "import com.noop.core.CoreBiohack\n"
                "@Composable\n"
                "fun BadScreen() {\n"
                "    LaunchedEffect(Unit) {\n"
                "        CoreBiohack.levelChoiceUnprotected(100L)\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )

            _, violations = sg.p07.scan_goose_ops(root, repo_root=root)
            self.assertEqual(
                [(v.code, v.sink, Path(v.file).name, v.line) for v in violations],
                [("TRANSITIVE_GOOSE_OP_ON_MAIN", "levelChoiceUnprotected()", "BadScreen.kt", 6)],
            )

    def test_sink_after_with_context_io_block_ends_fails(self) -> None:
        # (c) Negative 2: Sink placed AFTER `withContext(Dispatchers.IO) { fun encode() = ... }` closes -> FAIL at post-IO sink!
        src = (
            "package com.noop.ui\n"
            "import kotlinx.coroutines.Dispatchers\n"
            "import kotlinx.coroutines.withContext\n"
            "import org.json.JSONObject\n"
            'private const val OP = "biohack.levelChoice"\n'
            "@Composable\n"
            "fun PostIoSinkScreen() {\n"
            "    LaunchedEffect(Unit) {\n"
            "        withContext(Dispatchers.IO) {\n"
            '            fun encode() = JSONObject().put("a", 1)\n'
            "            CoreRuntime.call(OP, encode().toString())\n"
            "        }\n"
            '        CoreRuntime.call(OP, "{}")\n'
            "    }\n"
            "}\n"
        )
        violations = sg.p07.analyze_goose_ops(src, "app/src/main/java/com/noop/ui/PostIoSinkScreen.kt")
        self.assertEqual(
            [(v.code, v.sink, v.line) for v in violations],
            [('BIOHACK_OP_ON_MAIN', 'CoreRuntime.call("biohack.levelChoice")', 13)],
        )

    def test_local_helper_invoked_on_main_and_post_io_sink_both_reported(self) -> None:
        # (d) Negative 3: `@Composable fun Bad() { fun local() = CoreRuntime.call(OP, "{}"); local() }`
        # combined with a post-IO sink (Negative 2) and an IO-protected local helper -> BOTH offending Main sites reported!
        standalone_semicolon = (
            "package com.noop.ui\n"
            'private const val OP = "goose.todayCore"\n'
            "@Composable\n"
            'fun Bad() { fun local() = CoreRuntime.call(OP, "{}"); local() }\n'
        )
        semi_violations = sg.p07.analyze_goose_ops(standalone_semicolon, "app/src/main/java/com/noop/ui/Bad.kt")
        self.assertEqual(
            [(v.code, v.sink, v.line, v.context) for v in semi_violations],
            [("TRANSITIVE_GOOSE_OP_ON_MAIN", "local()", 4, "@Composable")],
        )

        combined_src = (
            "package com.noop.ui\n"
            "import kotlinx.coroutines.Dispatchers\n"
            "import kotlinx.coroutines.withContext\n"
            "import org.json.JSONObject\n"
            'private const val OP = "goose.todayCore"\n'
            "@Composable\n"
            "fun CombinedBadScreen() {\n"
            "    LaunchedEffect(Unit) {\n"
            "        withContext(Dispatchers.IO) {\n"
            '            fun encode() = JSONObject().put("a", 1)\n'
            "            fun safeIoLocal() = CoreRuntime.call(OP, encode().toString())\n"
            "            safeIoLocal()\n"
            "        }\n"
            '        CoreRuntime.call(OP, "{}")\n'
            "    }\n"
            '    fun local() = CoreRuntime.call(OP, "{}")\n'
            "    local()\n"
            "}\n"
        )
        combined_violations = sg.p07.analyze_goose_ops(combined_src, "app/src/main/java/com/noop/ui/CombinedBadScreen.kt")
        self.assertEqual(
            [(v.code, v.sink, v.line, v.context) for v in combined_violations],
            [
                ("GOOSE_OP_ON_MAIN", 'CoreRuntime.call("goose.todayCore")', 14, "Dispatchers.Main/compose scope"),
                ("TRANSITIVE_GOOSE_OP_ON_MAIN", "local()", 17, "@Composable"),
            ],
        )


if __name__ == "__main__":
    unittest.main()
