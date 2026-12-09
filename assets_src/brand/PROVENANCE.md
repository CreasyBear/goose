# Goose logo source

| File | Origin | Role |
| :--- | :--- | :--- |
| `goose-logo.png` | First-party: `CreasyBear/goose` `docs/screenshots/goose-logo.png` at `e2c8a3f8e1b6e88303f4d7724c2f701a16380b33` (256 x 256 RGBA, sha256 `bbb03455493208e06f7ba1299886d5c0041c76de1a2047a667ac066ebfb04573`) | The brand mark the app icons are traced from |

`python3 tools/build_goose_brand_icons.py` traces it into the launcher foreground, the themed-icon mask, the
status-bar icon and the in-app `goose_logo_mark`; `--check` fails when any of them is stale.
