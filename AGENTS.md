# AGENTS.md

Start here. Read only the documents your task needs; the code and build manifests own exact rosters.

## Where to Look

- **[ARCHITECTURE.md](ARCHITECTURE.md)** — Subsystem codemap, one-way dependency flow, and the 7 non-negotiable invariants.
- **[docs/public/README.md](docs/public/README.md)** — User-facing product overview, hardware/firmware notes, and installation contracts.
- **[docs/architecture/](docs/architecture/)** — ADRs (`ADR-001`, `ADR-002`), data system, design system, PK models, state machines, and invariants.
- **[spec/](spec/)** — Single-source design tokens (`design-tokens.json`), clinical PK catalog (`compounds.json`), sample profile, and golden snapshots.
- **[docs/UPSTREAM.md](docs/UPSTREAM.md)** — Donor pins, PolyForm NC 1.0.0 `Required Notice:` lines, and architectural divergences.

## Fastest Targeted Commands

Always run the smallest test covering your change before wider suites:

- **SwiftPM single suite (seconds, no Xcode):**
  ```sh
  swift test --package-path core --disable-automatic-resolution --filter CorePkTests
  ```
- **iOS Simulator single suite:**
  ```sh
  (cd ios && xcodegen generate --spec GooseiOS.yml) && \
  xcodebuild test -project ios/Goose.xcodeproj -scheme GooseiOS \
    -destination 'platform=iOS Simulator,name=iPhone 16 Pro' \
    -only-testing:GooseiOSTests/GooseTodayStateTests
  ```
- **Android offline single JVM suite (no NDK):**
  ```sh
  source ~/.local/share/whoop-viewer-tools/env.sh && \
  (cd android && ./gradlew --offline -Pnoop.swiftCore=false :biohack-core:test --tests '*PharmacokineticsTest*')
  ```
- **Rebuild Android `libgoose_core.so` (arm64):**
  ```sh
  source ~/.local/share/whoop-viewer-tools/env.sh && \
  bash android/swift-core/build-swift-core.sh android/app/build/swift-core/jniLibs
  ```
- **Repo check entry points:**
  ```sh
  ./scripts/check pr               # fast offline static, legal, hygiene, and Python tool checks
  ./scripts/check fast             # adds swift-core, calibration, mac-bridge, Android lint, and offline JVM unit suites
  ./scripts/check network          # dual-observer zero-outbound-network emulator gate (0 0 0 0)
  ./scripts/check release-hygiene  # privacy, secret, binary, and archive leak scanner
  ```

## Hard Prohibitions

- **No personal data in git or docs:** Never commit or quote personal WHOOP exports, strap serials, MAC addresses, emails, tokens, signing keys, or host `/Users/` paths.
- **Never bypass BLE write gates:** All strap writes go through `GooseBleSendPolicy` / `CheckedBleWriter` (iOS) or `CommandSendPolicy` (Android). Never enable ACK `23` or setting writes by default, and never unblock the 18 forbidden opcodes.
- **No brittle regex policing scripts:** Enforce structural boundaries in Swift/Kotlin types, module visibility, and build graphs — never add bespoke source-grepping scripts or code-mirroring JSON rosters.
- **No remote pushes, tags, or releases without explicit owner approval:** Keep all work local until the owner reviews and approves publishing.
