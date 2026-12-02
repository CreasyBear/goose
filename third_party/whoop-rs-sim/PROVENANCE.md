# PROVENANCE

Imported, unmodified, from the donor whoop-rs, the simulated strap only.

- Source repository: https://github.com/eugenehp/whoop-rs
- Source paths: `src/sim.rs` (the simulated strap), `LICENSE`, `DISCLAIMER.md`, placed at `third_party/whoop-rs-sim/` with the same relative paths.
- Commit: 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221
- Licence: Apache-2.0, see `LICENSE` (unaltered). The donor has no NOTICE file; `NOTICE` here is added and records the origin.
- Divergences from the pin: none
- Not built: `sim.rs` uses the donor crate's `history`, `platform`, `protocol`, `types` and `whoop_client` modules, which are not imported. Nothing here compiles, runs or sends anything.

`scripts/check provenance` verifies every file under `third_party/whoop-rs-sim/` other than this one against the manifest below (git blob hash, no extra, no missing).

## Manifest

Format: `<git blob sha1>  <path relative to third_party/whoop-rs-sim/, identical to the donor path>`.

```manifest
d12eb2f3ce16d3c34b0a547414ce36330f98beda  DISCLAIMER.md
1fd2c4c2c8492a656f41c5433b0f76fb69570704  LICENSE
9bb7cb4077c28e9f5f4a2c2ad91106ad11892f74  src/sim.rs
```

## Added

Files under `third_party/whoop-rs-sim/` that are not in the donor; `scripts/check provenance` requires each to exist and exempts it from the manifest.

```added
NOTICE
```
