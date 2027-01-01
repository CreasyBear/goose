# Goose Bio-Profile Warehouse, Calibration Suite & Local MCP Bridge (Phase 5A)

Private, **100% offline** Mac analytical brain for Goose. Built exclusively on Python 3 standard library modules (`sqlite3`, `csv`, `json`, `gzip`, `math`, `statistics`, `random`, `pathlib`, `argparse`, `sys`) with **zero external packages** and **zero network sockets**.

## Privacy & Provenance Guarantee

- **Zero network access:** Neither `warehouse.py`, `calibrate.py`, nor `mcp_bridge.py` imports any networking module or opens any socket.
- **Strictly read-only MCP bridge:** `mcp_bridge.py` opens SQLite exclusively via `file:<path>?mode=ro` URI mode over stdio.
- **Personal data stays outside git:** Always store your WHOOP exports and SQLite warehouse outside this repository (for example, `~/Private/goose-bio/warehouse.sqlite`). Repository `.gitignore` and `./scripts/check ignored` block `.csv`, `.zip`, `.gz`, `.jsonl`, `.db`, and `.sqlite*` files from ever being tracked.
- **Explicit provenance tiers:** Every table records `source_tier` (`whoop_csv_import` | `goose_mg_live` | `synthetic`), `ingested_at`, and `source_hash` so imported history and live Goose strap captures never silently mix.

## Components

| File | Purpose |
|---|---|
| `warehouse.py` | Creates/updates local SQLite warehouse with idempotent upserts for WHOOP export folders/ZIPs and Goose Phase 1A `RawBundleExport` bundles (with SHA-256 & schema verification). |
| `calibrate.py` | Weaponized-Curiosity (`E-ID` / `H-ID` / `T-ID`) leakage-free calibration suite: chronological 70/30 holdout Recovery (`T-REC-01`) & Strain (`T-STR-01`), multi-year Drift Decomposition (`T-DRIFT-01`), and prior-30d rolling-median detrended 3-day moving-block bootstrap N-of-1 Leaderboard (`T-NOF1-01`). |
| `mcp_bridge.py` | Local read-only JSON-RPC 2.0 MCP stdio server exposing 6 analytical tools (`bio_snapshot`, `drift_decomposition`, `nof1_leaderboard`, `sailing_telemetry_summary`, `calibration_report`, `raw_coverage_audit`). |

## CLI Usage

### 1. Ingest a WHOOP Export Folder or ZIP (Idempotent)

```sh
python3 tools/bio-profile/warehouse.py ingest-whoop \
  --db ~/Private/goose-bio/warehouse.sqlite \
  --input ~/Private/whoop-export.zip
```

Re-running on the same or an updated export performs idempotent upserts without duplicating cycles, sleeps, workouts, or journal entries.

### 2. Ingest a Goose Phase 1A `RawBundleExport` Bundle

```sh
python3 tools/bio-profile/warehouse.py ingest-bundle \
  --db ~/Private/goose-bio/warehouse.sqlite \
  --input ~/Private/goose-bundles/session-2026-11-24/
```

Verifies `manifest.json` format, SHA-256 digests and byte sizes for `decoded.csv`, `frames.jsonl.gz`, and `schema.json`, 1:1 schema header parity, and per-batch `raw_sha256` digests before writing.

### 3. Run the Weaponized-Curiosity Calibration Suite

```sh
# Markdown report
python3 tools/bio-profile/calibrate.py \
  --db ~/Private/goose-bio/warehouse.sqlite \
  --format md

# Structured JSON report
python3 tools/bio-profile/calibrate.py \
  --db ~/Private/goose-bio/warehouse.sqlite \
  --format json \
  --train-fraction 0.70
```

### 4. Audit Provenance & Coverage

```sh
python3 tools/bio-profile/warehouse.py audit \
  --db ~/Private/goose-bio/warehouse.sqlite
```

### 5. Run the Local Read-Only MCP Bridge

Stdio MCP mode:

```sh
python3 tools/bio-profile/mcp_bridge.py \
  --db ~/Private/goose-bio/warehouse.sqlite
```

One-shot local query mode (for quick terminal checks):

```sh
python3 tools/bio-profile/mcp_bridge.py \
  --db ~/Private/goose-bio/warehouse.sqlite \
  --query bio_snapshot
```

## MCP Client Configuration Example

Add to your local MCP host configuration (e.g., Claude Desktop `claude_desktop_config.json` or Cursor MCP settings):

```json
{
  "mcpServers": {
    "goose-bio-profile": {
      "command": "python3",
      "args": [
        "/ABSOLUTE/PATH/TO/REPO/tools/bio-profile/mcp_bridge.py",
        "--db",
        "/ABSOLUTE/PATH/TO/PRIVATE/goose-bio/warehouse.sqlite"
      ]
    }
  }
}
```

### Exposed MCP Tools

1. `bio_snapshot` — trailing 7d / 30d / 90d / all-time physiological baseline + coverage.
2. `drift_decomposition` — yearly & quarterly HRV/RHR trend alongside strain, sleep, alcohol, sailing, and strength covariates with `E-ID` evidence and ranked competing `H-ID` hypotheses.
3. `nof1_leaderboard` — strictly causal prior-30d rolling-median detrended 3-day moving-block bootstrap journal leaderboard (`CONFIRMED+`, `NEGATIVE-`, `NEUTRAL`, `LOW_N`), excluding fever nights.
4. `sailing_telemetry_summary` — sailing duration, strain, HR zones (`Z1–Z5`), peak bursts, and comparison against strength training volume.
5. `calibration_report` — chronological holdout Recovery (`T-REC-01`) and Strain (`T-STR-01`) backtest metrics.
6. `raw_coverage_audit` — provenance breakdown across `whoop_csv_import` vs `goose_mg_live` tiers plus verified `RawBundleExport` SHA-256 digests.

## Verification

```sh
python3 -m unittest discover -s tools/bio-profile/tests -v
```
