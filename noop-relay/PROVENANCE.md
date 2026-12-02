# PROVENANCE

Imported, unmodified, from the donor relay NOOP Relay.

- Source repository: https://github.com/DX23876/noop-relay
- Source paths: every tracked file at the repository root, placed at `noop-relay/` with the same relative paths: `src/worker.js`, `schema.sql`, `wrangler.toml`, `test/worker.test.mjs`, `LICENSE`, `README.md`, `.gitignore`.
- Commit: f4adcfe566387986e5b5c57581b17b6ec83f3c37
- Licence: see `LICENSE` (the donor has no separate NOTICE file; the licence is unaltered)
- Divergences from the pin: none
- Vendored, not deployed: no deploy, secret or `wrangler` publish step is added. `wrangler.toml` is the donor's file and names the donor's Cloudflare resources; nothing here uses them.

`scripts/check provenance` verifies every file under `noop-relay/` other than this one against the manifest below (git blob hash, no extra, no missing).

## Manifest

Format: `<git blob sha1>  <path relative to noop-relay/, identical to the donor path>`.

```manifest
5d555b54e925b0cd3b3b88e2a002c298c49cd911  .gitignore
abb6d913f4667199ebb9e908063debc5393a0735  LICENSE
4dfec567e623916aa69a331571fbcb326fa44175  README.md
57a646c9f275c00f9f4ea8d1db920539a357a45d  schema.sql
4a65ea06ec21818fa0c65a2c381210fa13a2ea4c  src/worker.js
9fa48ffd9f6fed65b41189bbba9cca338a1f2eb5  test/worker.test.mjs
9b5fc2bbda1ffe7ad1082af75ad7c164ede7757d  wrangler.toml
```
