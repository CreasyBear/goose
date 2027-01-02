# Goose Architecture

Goose is a local-first WHOOP 4.0 / 5.0 / MG companion and pharmacokinetics platform for Android and iOS. One shared Swift core owns BLE framing, SQLite storage, sleep/HRV/strain physiology, pharmacokinetics, and view snapshots so both phones agree on every number without a cloud account or background telemetry.

## Codemap

Top-level peers separate the shared Swift core, native shells, cross-platform contracts, and fixtures; the package manifests (`core/Package.swift`, `android/settings.gradle.kts`, `ios/GooseiOS.yml`) are the source of truth for exact target membership.

- **`core/` — Unified Swift Core (`GooseCore`):** Shared domain, storage, analytics, pharmacokinetics, app-state snapshots, and the Android JNI library (`NoopCoreJNI` -> `libgoose_core.so`). Also hosts the zero-core-dependency SwiftUI presentation package (`GoosePresentation`), macOS-only `NoopLocalAccess`, and isolated compiler-wall probes (`ScreenProbe`, `HostProbe`).
- **`ios/` — Native iOS Shell (`ios/GooseiOS.yml`):** SwiftUI app (`GooseiOS`), shared helpers (`GooseiOSShared`), and the single widget / Live Activity extension (`GooseiOSWidgets.appex`), plus unit and UI test bundles.
- **`android/` — Android Shell (`android/settings.gradle.kts`):** Multi-module Kotlin/Compose/Glance app (`:app`), layered BLE stack (`:ble-clock`, `:ble-gatt`, `:ble-os`, `:ble-link`, `:ble-offload`, `:ble-control`, `:ble-native`), isolated UI island (`:readmodel`, `:design`, `:ui`, `:screen-probe`), bridge/data seam (`:core-bridge`, `:data`), and shrink-only legacy Kotlin copies (`:biohack-core`, `:mg-core`).
- **`spec/` & `testdata/` — Cross-Platform Contracts & Fixtures:** Single-source design tokens (`spec/design-tokens.json`), clinical compound catalog (`spec/compounds.json`), synthetic sample profile (`spec/sample-person.json`), golden snapshots (`spec/golden-snapshots/`), and synthetic patients/parity corpora (`testdata/`).
- **`scripts/` & `tools/` — Checks, Packaging & Offline Tooling:** One verification entry point (`scripts/check`), release/sideload packaging, AltStore manifest validation, release hygiene scanning, codegen (`tools/gen_*.py`), calibration, and TLA+ models.
- **`docs/architecture/` & `docs/UPSTREAM.md` — Decisions & Origin:** ADRs, state-machine specs, data-system/PK design docs, donor fact ledger (`docs/donor-facts.md`), and upstream PolyForm NC attribution.

## Dependency Flow (One-Way Only)

```text
WhoopProtocol -> WhoopStore -> StrandAnalytics -> StrandImport -> StrandCore
              -> GooseBiohack -> GooseAppState -> GooseCore -> NoopCoreJNI / iOS & Android shells
```

- **Pure presentation islands:** `GoosePresentation` (`GooseScreenInterfaces -> GooseDesignSystem -> GooseScreens`) on Swift and `:readmodel -> :design -> :ui` on Android carry zero dependencies on GRDB, SQLite, JNI, or BLE.
- **Android BLE layering:** `:ble-clock` is a leaf; `:ble-gatt` and `:ble-os` feed `:ble-link` -> `:ble-offload` (+ `:ble-native`) -> `:ble-control` (+ `:mg-core`). Every `:ble-*` edge uses `implementation`, never `api`.
- **Android bridge seam:** `:ble-native` and `:biohack-core` feed `:core-bridge` -> `:data`; `:app` wires the shell together.

## Invariants (What Must Never Happen)

1. **No UI direct DB, JNI, or BLE access:** Compose screens (`:ui` and app UI) must never touch SQLite, `CoreDb`, `CoreRuntime`, `SwiftCore`, or `RealGattOps` on the Main thread. iOS `@MainActor` types, SwiftUI views, and `GooseiOSWidgets` must never perform synchronous GRDB or `BiohackStore` persistence directly; storage work crosses `async` actor boundaries. Presentation packages (`GoosePresentation`, `:ui`/`:design`/`:readmodel`) never depend on GRDB, SQLite, JNI, or BLE.
2. **No duplicated cross-platform domain math:** Swift `GooseCore` (`StrandAnalytics`, `StrandCore`, `GooseBiohack`) is the single authoritative engine for pharmacokinetics, sleep staging, HRV artefact filtering, strain, recovery/charge, and day-boundary rules. Android `:biohack-core` and `:mg-core` are shrink-only; new physiology or PK rules belong in Swift and cross `:core-bridge` via `libgoose_core.so`.
3. **Hard-blocked BLE opcodes and single write choke point:** `GooseBleSendPolicy` (iOS) and `CommandSendPolicy` (Android) unconditionally block 18 opcodes on every strap family (`25, 29, 32, 33, 36–38, 45, 83, 99, 142–144, 155–159`). History trim ACK (`23`) and persistent setting writes (`77, 119, 120, 140`) default OFF on fresh installs and require explicit opt-in (plus durable chunk persistence for ACK `23`). No iOS code outside `CheckedBleWriter` (and no Android code outside the BLE client write gate) may write to a GATT characteristic.
4. **Zero default network (`0 0 0 0`):** Fresh installs open zero outbound sockets on either platform (`UpdateCheck` disabled, `EmojiCompatInitializer` stripped, `ProjectFeed` cache-only). Runtime `scripts/check network` proves `rxB rxP txB txP = 0 0 0 0` alongside a live `192.0.2.1` negative control.
5. **Data integrity and isolated Sample sandbox:** Existing SQLite stores take a pre-migration `VACUUM INTO` snapshot and pass `PRAGMA integrity_check` before schema changes. Enabling Sample Data must never write to live databases, preferences, notifications, or widgets.
6. **Zero personal data, signing keys, or host paths in git or shipped binaries:** Personal WHOOP exports, serials, MACs, tokens, keystores/provisioning profiles, and host `/Users/` or `/home/` paths must never enter git or release APK/IPA archives (`ConciseMagicFile` and `-file-prefix-map`/`-debug-prefix-map` stay enabled, verified by `scripts/release_hygiene.py`).
7. **SideStore and Android packaging contracts:** iOS bundle IDs and App Group IDs are strictly lowercase ASCII (`io.github.creasybear.goose`), unsigned IPAs are Release-only with zero `get-task-allow` entitlement and at most one extension (`GooseiOSWidgets.appex`). Android app-built 64-bit `.so` libraries (`libgoose_core.so`, `libsqlite3.so`) require `>= 16 KB` ELF `LOAD` alignment, and Release builds refuse `-Pnoop.swiftCore=false`.
