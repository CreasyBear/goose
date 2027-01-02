# Upstream Provenance & Divergences

Goose builds on local-first WHOOP companion foundations and keeps all upstream license and notice files intact at repo root (`LICENSE`, `NOTICE`, `ATTRIBUTION.md`, `DISCLAIMER.md`) and under `third_party/whoop-rs-sim/{LICENSE,NOTICE}`.

## Donor Pins

| Component | Source Repository | Pinned Commit | License | Location |
| --- | --- | --- | --- | --- |
| NOOP / NOOP Forge | `https://github.com/DX23876/noop` | `6bb6c1d75bdfcce074b9dc10459e78dedecc76e9` | PolyForm Noncommercial 1.0.0 | Flattened from `noop-android/` to root peers (`core/`, `ios/`, `android/`, `spec/`, `testdata/`) |
| NOOP Relay (undeployed reference) | `https://github.com/DX23876/noop-relay` | `f4adcfe566387986e5b5c57581b17b6ec83f3c37` | PolyForm Noncommercial 1.0.0 | `third_party/noop-relay/` |
| `whoop-rs` simulated strap (uncompiled reference) | `https://github.com/eugenehp/whoop-rs` | `36e5be95e67e4f9eb78a1af062ee3fa26bdd8221` | Apache-2.0 | `third_party/whoop-rs-sim/` |

Additional clean-room pattern references and their licenses are tracked row by row in [docs/donor-facts.md](donor-facts.md).

## PolyForm Noncommercial 1.0.0 Required Notices

Both required notice lines are preserved verbatim in root `LICENSE` and `NOTICE` and verified by `./scripts/check licence`:

```required-notice
Required Notice: Copyright 2026 NoopApp
Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop
```

## Major Architectural Divergences from Donor Pin

- **Identity & zero-network posture:** Rebranded package/bundle identity to `io.github.creasybear.goose` (`goose`), removed in-repo release signing config, disabled `UpdateCheck` and `ProjectFeed` network fetches, and stripped `EmojiCompatInitializer` so fresh installs emit `0 0 0 0` outbound traffic.
- **Hardware & BLE safety gates:** Hard-blocked 18 destructive/firmware/undocumented opcodes across `GooseBleSendPolicy` (iOS) and `CommandSendPolicy` (Android), defaulted history trim ACK (`23`) and persistent setting writes (`77, 119, 120, 140`) to OFF with explicit opt-in, and introduced typed BLE state machines, write-response watchdogs, monotonic clocks, and durability-first `RawOutbox` / offload ledgers.
- **Unified Swift `GooseCore` across Android & iOS:** Consolidated physiology (`StrandAnalytics`, `StrandCore`), clean-room pharmacokinetics (`GooseBiohack`), design tokens & snapshots (`GooseAppState`), and Android JNI (`NoopCoreJNI` -> `libgoose_core.so`) behind one Swift core with DST-safe IANA timezone plumbing, timestamp-source provenance (`v92-ts-source`), nightly HRV/RHR shadows, and charge provenance replay.
- **Native iOS client & SideStore packaging:** Added `GooseiOS`, `GooseiOSShared`, `GooseiOSWidgets` (single extension within SideStore's 2 App ID ceiling), `GoosePresentation`, unsigned Release-only IPA packaging (`scripts/ios_package_unsigned.sh`), and AltStore/SideStore manifest validation (`altstore-source.json`).
- **Pharmacokinetics, offline food & N-of-1 analytics:** Added the offline clinical + CC0 dose.wiki compound catalog, USDA + BLS offline food databases, 4-tab `Today · Journal · Trends · More` OLED dark shell with isolated Sample Data sandbox, transactional `.noopbak` backup/restore, opt-in WHOOP MG Clasp ECG & Raw IMU capture, and opt-in Apple Health / Health Connect sync.
- **Modularized Android shell & compiler boundaries:** Split Android into 16 Gradle modules (layered `:ble-*`, pure `:readmodel`/`:design`/`:ui` presentation island, `:core-bridge`/`:data` seam) and replaced brittle per-file SHA-1 lockfiles and regex source-greppers with compiler visibility, typed ops, and real runtime/release-hygiene checks.
