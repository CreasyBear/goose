# Phone-to-Mac Local Analytics & NoopLocalAccess MCP Bridge (`tools/mac_bridge/`)

Pure Python 3 standard-library CLI (`goose_bridge.py`) for staging Android Goose backups (`.noopbak`) and acquisition record exports (`goose-acquisition-export-v1` `.zip`) into a private, immutable, read-only local Mac analytics workspace outside git, and generating local `NoopLocalAccess` MCP configuration snippets.

## Quick Start

```sh
# 1. Stage a .noopbak backup and/or one or more acquisition zips into ~/.local/share/goose-mac-bridge/
python3 tools/mac_bridge/goose_bridge.py ingest \
  --noopbak ~/Downloads/Goose-export.noopbak \
  --acquisition ~/Downloads/goose-acquisition.zip

# 2. Verify the staged workspace (hashes, permissions, integrity, views)
python3 tools/mac_bridge/goose_bridge.py verify

# 3. Inspect redacted aggregate counts and provenance coverage (no literal dates by default; add --dates to opt in)
python3 tools/mac_bridge/goose_bridge.py query-summary

# 4. Generate a local NoopLocalAccess MCP snippet (writes 0600 file inside <snapshot>/mcp/)
python3 tools/mac_bridge/goose_bridge.py mcp-config --format claude-json --binary /path/to/noop-local-access
# Or for Codex TOML:
python3 tools/mac_bridge/goose_bridge.py mcp-config --format codex-toml --binary /path/to/noop-local-access

# 5. Open unified read-only analytics views interactively in sqlite3 (works from any working directory)
sqlite3 -readonly \
  -init ~/.local/share/goose-mac-bridge/snapshots/<id>/open.sql \
  ~/.local/share/goose-mac-bridge/snapshots/<id>/analytics.sqlite
```

## Subcommands

- `ingest [--noopbak PATH] [--acquisition PATH]... [--out DIR] [--allow-oversize] [--quick] [--allow-synced] [--duckdb] [--tz IANA]`
  - Stages SQLite databases (`noop-backup.sqlite` as `core/noop-core.sqlite`, plus optional `goose_biohack.sqlite` and `noop_link_ledger.db`) and verified acquisition exports into a content-addressed immutable snapshot (`snapshots/<16hex>/`).
  - Never stages profile/preference sidecars (`settings.json`, `defaults.plist`, `goose_prefs.json`); records presence and byte size only.
  - Normalises WAL-header staged copies (`PRAGMA journal_mode=DELETE`) inside the private staging directory before sealing (`0400` files, `0500` dirs, `0700` root) so non-immutable read-only openers (`NoopLocalAccess` / GRDB) can open the snapshot cleanly without creating `-shm`/`-wal` sidecars. Both `source_entry_sha256` and `staged_sha256` are recorded in `BRIDGE_MANIFEST.json`; the input archive is opened strictly `O_RDONLY|O_NOFOLLOW` and re-fingerprinted after ingest.
  - Optional `--tz IANA` (stdlib `zoneinfo`) stores the timezone in `bridge_meta` and adds an explicit `local_day` column to `v_acq_hour`; default columns remain UTC-named (`utc_day`, `utc_hour`).
  - Optional `--duckdb` mirrors day-grain views and `acq_sample` via Python `executemany` with DuckDB extension auto-install/auto-load disabled. If `duckdb` is not installed, reports `"duckdb": "unavailable"` and exits `0`.
  - Acquisition-only ingest attaches to `CURRENT` by creating a new immutable snapshot combining prior staged sources with the new export(s). When a new snapshot replaces one that already had an MCP config, `ingest` reports `"mcp_config_stale": true`.
- `verify [--archive PATH [--deep]] | [--out DIR] [--snapshot ID]`
  - `--archive PATH`: zero-write preflight, CRC-32, cap, and manifest/redaction verification (`--deep` runs full SQLite integrity and schema gates in a private temporary directory outside any repository).
  - Workspace mode: re-hashes every staged file against `BRIDGE_MANIFEST.json`, checks permissions (`0400`/`0500`/`0600` in `mcp/`), rejects symlinks and `-wal`/`-shm`/`-journal` sidecars, re-runs SQLite integrity checks, and compiles all views. Exits `3` with `REFUSED: WORKSPACE_TAMPERED` on mismatch.
- `query-summary [--out DIR] [--snapshot ID] [--section all|core|provenance|sleep|charge|trials|acquisition] [--dates]`
  - Emits redacted aggregate JSON counts, schema versions, and W5.2–W5.5 provenance coverage (`w5_5` reported as `"derived_on_read_not_stored"`). Literal `YYYY-MM-DD` dates are omitted by default (`span_days` only) unless `--dates` is passed.
- `mcp-config [--out DIR] [--snapshot ID] [--binary PATH] [--format claude-json|codex-toml] [--device-alias device-N] [--reveal]`
  - Writes the exact `NoopLocalAccess` configuration (`args: ["mcp"]`, `env.NOOP_DB_PATH`, and `env.NOOP_DEVICE_ID` when non-default) to `<snapshot>/mcp/noop.mcp.json` or `noop.codex.toml` (`0600`).
  - Prints only placeholders (`<GOOSE_BRIDGE_SNAPSHOT>/core/noop-core.sqlite`, `<NOOP_LOCAL_ACCESS_BIN>`, `<DEVICE_ID>`) to stdout unless `--reveal` is passed on an interactive TTY.
  - Resolves single `<B>-noop` or default `my-whoop` namespaces automatically; refuses split or multi-`-noop` namespaces with `AMBIGUOUS_DEVICE` until `--device-alias` is supplied.
- `selftest`
  - Runs an end-to-end synthetic round-trip and threat-class falsifier suite in a temporary directory outside the repository.

## Threat Model & Privacy Guarantees

- **Zero network:** Stdlib-only implementation with zero networking or subprocess imports (verified by AST and runtime socket-trap tests). DuckDB extension autoload/autoinstall is explicitly disabled.
- **Untrusted archives:** Enforces exact entry-name matching (no zip-slip, no symlinks, no directory entries, no `*-wal`/`*-shm`/`*-journal` sidecars, no encrypted/exotic entries), entry count and streamed byte caps, free-disk floor, legacy plain-SQLite refusal (`NOT_AN_ARCHIVE`), full SHA-256 + row/invariant + PII leak verification on `goose-acquisition-export-v1`, and honest labelling (`"noopbak_source_digest": "none_in_format"`) for `.noopbak`.
- **Workspace boundaries:** Refuses inputs or outputs inside the repository (`INSIDE_REPO`), outputs inside any git working tree, worktree (`.git` file), or bare repo (`OUT_INSIDE_GIT`), and cloud-synced directories (`~/Library/Mobile Documents`, `~/Library/CloudStorage`, `Dropbox`, `OneDrive`, `Google Drive` — `OUT_CLOUD_SYNCED`, overridable via `--allow-synced`).
- **Redacted output & `OUTPUT_GATE`:** Refusals emit empty stdout and `REFUSED: <CODE>` on stderr (exit `2`, or `3` for `WORKSPACE_TAMPERED`) with zero paths, dates, device IDs, or tracebacks. Success JSON passes through a typed emitter and final `OUTPUT_GATE` leak scanner.

## Verification

```sh
./scripts/check mac-bridge
python3 tools/mac_bridge/goose_bridge.py selftest
```
