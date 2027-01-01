# Goose Android Design System — C → A → B Progressive Precision

> **Status:** Locked (Item #26 UI Craft Overhaul)  
> **Scope:** `noop-android/android/app/src/main/java/com/noop/ui/goose/*`  
> **Governance:** 100% clean-room Jetpack Compose + SIL OFL 1.1 open fonts (`res/font/inter.ttf` + system tabular monospace). Zero network calls, zero proprietary assets, zero functional regressions.

---

## 1. Architectural Philosophy: Three-Layer Progressive Precision

Goose separates **calm morning readability** from **athletic at-a-glance synthesis** and **scientific instrument inspection**. Every surface belongs to an explicit layer so the app feels like a quiet bedside timepiece at first glance and transforms cleanly into a Braun / Leica telemetry instrument on drill-down.

```text
Layer C (Editorial Dawn)         — Calm obsidian shell, atmospheric wash, monumental light hero, floating pill dock
  └─ Layer A (Obsidian Athletic) — Inline summary inside C: whisper meters, 3-col autonomic strip, precision charts
       └─ Layer B (Braun / Leica)— Drill-down telemetry grid: #090A0B, 0.5dp rules, monospace readouts, 20-tick bars, oscilloscopes
```

### Screen-to-Layer Map

| Surface | Primary Layer | Composition & Role |
|---|---|---|
| `GooseRoot` (Shell & Dock) | **Layer C** | Edge-to-edge `#080809` canvas, solid sticky `#080809` top bar with hairline scroll divider, clipped tab viewport, opaque-bottom vertical gradient dock scrim, floating high-opacity `#F5141518` pill dock (`Today`, `Sleep`, `Trends`, `More`) with Option C warm-glass active tab highlight (`0x22F2EFE9` + `0.5dp` `0x38F2EFE9` rim). |
| `GooseTodayScreen` | **Layer C + A** | Top recovery-tinted atmospheric wash + monumental `3.5dp` editorial Recovery dial (`48sp` Light) + 1-line guidance; embedded Layer A quiet slab (Sleep & Strain meters with optimal target band ticks), 3-col hairline autonomic strip (`HRV \| RHR \| Resp` with explicit units), Today-only contextual rhythm strip (collapsed when inside optimal target band), hairline day list, quiet provenance footer. |
| `GooseTelemetryGridScreen` | **Layer B** | 1-tap drill-down from Today (`GRID` or `Telemetry Grid · 24h cardiac trace`). 3-column `REC / SLP / STR` hairline grid with 10-tick chronograph bars, calibrated 24h Cardiac Trace oscilloscope (Y-axis BPM ticks, differentiated Sleep/Activity bands, `00:00`–`24:00` ticks, visual swatch legend), Autonomic Biometrics mono table, Protocols & Sessions mono table with `NAVIGATE` divider, footer provenance. |
| `GooseRecoveryDetailScreen` | **Layer B** | Mono recovery hero + 20-segment chronograph micro-tick bar + 7d Recovery oscilloscope envelope with Y-axis `%` ticks, active point readout & 30d mean band + weighted contributors mono table + `Score Breakdown` trigger. |
| `GooseSleepScreen` | **Layer C + A → B** | Steel-blue atmospheric wash + monumental light `Sleep Performance` hero + `Edit Sleep` hairline trigger + Layer A horizontal stage bars + Layer B overnight hypnogram (omitted cleanly when per-epoch data is absent) & 4-factor hairline grid + Wake Window / Smart Alarm row. |
| `GooseStrainDetailScreen` & `GooseDayTimelineScreen` | **Layer B** | Mono strain readout + optimal band + oscilloscope 24h HR scrubber + 5-zone 20-tick chronograph bars + recorded activities mono table + native 24h day timeline. |
| `GooseTrendsHealthScreen` (Trends) | **Layer C + A** | Solid sticky underline tabs (`Trends \| Health Monitor`, exact label-width `2dp` indicator) over clipped viewport, quiet bone-white inline timeframe switcher (`1W  1M  6M  ALL`), three hairline-separated Layer A Precision Telemetry Charts with `AVG` readouts, drawn inline legend marks, left-edge HRV calibration ticks, collision-proof `Hours Asleep` target line, and `0 / 10 / 21` `Daily Strain` optimal band. |
| `GooseTrendsHealthScreen` (Health Monitor) & `GooseEcgScreen` | **Layer B** | 5-metric baseline range instrument grid (`VS 30D RANGE`, normalized en-dashes & explicit unit deltas), factual idle live HR strip (`— bpm` / `LIVE HR · IDLE`), native Layer B `GooseEcgScreen` (Lead-I archive & waveform viewer replacing legacy `ForgeEcg`), Biomarker Vault & offline export entries. |
| `GooseLabScreen` | **Layer B** | Hairline phase bar (`HYPOTHESIS · BASELINE · ACTIVE · WASHOUT · VERDICT`), bone-white primary CTA (`Log Taken`), mono adherence/washout grid, hairline 2-tap stack toggles, caffeine decay & meal cutoff telemetry, Evidence Ledger forest plot with 95% MBB CI whiskers and dashed zero-line. |
| `GooseSailingBiomarkersScreen` | **Layer B** | Underline switcher (`Sailing Telemetry \| Biomarker Vault`), tack-burst oscilloscope trace, hairline 2×2 on-water physiology grid, ACWR mono readout, bloodwork optimal-vs-standard instrument table. |
| `GooseMoreScreen` | **Layer C** | Full-bleed obsidian list with bare `18dp` monochrome icons and `0.5dp` hairline dividers. Zero rounded card wrapper, zero colored icon squares. |
| `GooseStrapHubScreen` | **Layer B** | Explicit `SM-01`–`SM-04` link state, hardware telemetry strip (`BATTERY / VOLTAGE / WRIST`), safe ACK-23 gate, background connection control, monochrome utility rows, monospace BLE Link Ledger. |
| `GooseSettingsScreen` & `GooseLocalBackupScreen` | **Layer C → B** | Hairline-separated groups; `System Health` rendered in sharp Layer B instrument styling (DB/free-space mono telemetry, status dots, `Run Check`, `Arm Local Backup`, `Allow Unrestricted Battery`); Safe Mode recovery banner; 900-day WHOOP CSV bridge; `.noopbak`, Biohack Vault `.json`, WHOOP CSV, and Scheduled Folder sections. |
| `GooseActionFlows` (`+` Sheet, Journal, Live HR) | **Layer C → B** | Calm obsidian bottom sheet with bare monochrome icons; tri-state Yes/No/Skip journal rows without neon blobs; Layer B Live HR & R-R beat readout. |

---

## 2. Color Tokens — Two-Layer Token Contract (`GoosePrimitives` → `GooseTokens` / `LocalGooseTokens`)

Goose enforces a strict **two-layer token architecture** in `ui/designsystem/` (`GooseTokenDefinitions.kt`, `Tokens.kt`) so neither humans nor AI agents can scatter raw hex values across screens:

1. **Layer 1 — Primitives (`private object GoosePrimitives`):** Holds every raw `Color(0x...)` value under purely neutral scale names (`Obsidian950`, `Obsidian920`, `Bone50`, `Bone400`, `WhiteAlpha08`, `Emerald500`, `Cobalt500`, etc.) with **zero semantic meaning**. Marked `private` inside `GooseTokenDefinitions.kt` so no other file can reference it.
2. **Layer 2 — Semantic Tokens (`@Immutable data class GooseTokens` / `LocalGooseTokens`):** Role-based tokens (`surfaceCanvas`, `surfaceScrimBottomMid`, `contentPrimary`, `contentTertiary`, `borderHairline`, `trackSubtle`, `trackMicroTickUnlit`, `signalRecoveryMid`, `chartSwatchSleep`, `zoneColors`, etc.) mapped from `GoosePrimitives` in `GooseDarkTokens`, supplied via `CompositionLocalProvider(LocalGooseTokens provides tokens)` in `GooseTheme(tokens = ...)`, and consumed via `GooseTheme.tokens`. `GooseColors` exists solely as a pure semantic delegation facade backed by `GooseDarkTokens` (zero raw hex literals or primitive references).
3. **Automatic Theme Switching:** Future themes (e.g., high-contrast daylight sailing mode) swap primitive mappings behind a second `GooseTokens` instance passed into `GooseTheme(tokens = ...)` with **zero per-screen `if (dark)` branches**.
4. **Automated CI Guardrail (`GooseTokenBoundaryTest`):** A JVM unit test scans `src/main/java/com/noop/ui/goose/*.kt` on every `./scripts/check unit` / `./scripts/check fast` run and fails the build if:
   - Any `.kt` file other than the token definitions file (`GooseTokenDefinitions.kt`) contains `Color(0x` or `GoosePrimitives`.
   - The token definitions file is missing `private object GoosePrimitives` or `LocalGooseTokens`, or contains any `Color(0x` literal outside the `GoosePrimitives` block.

| Semantic Token (`GooseTheme.tokens` / `GooseColors`) | Dark Primitive Value | Layer / Usage |
|---|---|---|
| `surfaceCanvas` (`Canvas`) | `#080809` | Layer C / A root obsidian background |
| `surfaceInstrument` (`CanvasInstrument`) | `#090A0B` | Layer B matte instrument canvas |
| `surfaceSlab` (`Slab`) | `#111214` | Whisper-quiet borderless matte surface (Layer A inline summary) |
| `surfaceSlabWash` (`SlabWash`) | `0x0AFFFFFF` | Subtle translucent surface wash / 30-day chart baseline band |
| `surfaceElevated` (`SlabElevated`) | `#17191C` | Elevated sheet / control fill |
| `surfaceDock` (`DockFrosted`) | `0xF5141518` | Floating frosted pill dock fill |
| `surfaceScrimBottomMid` / `surfaceScrimBottomSolid` | `0xF0080809` / `#080809` | Vertical bottom dock scrim gradient stops |
| `borderHairline` (`Hairline`) | `0x14FFFFFF` | `0.5dp` divider for Layer C & A |
| `borderGridRule` (`GridRule`) | `0x1EECEEEB` | `0.5dp` structural rule for Layer B telemetry grids |
| `trackSubtle` / `trackMicroTickUnlit` | `0x18FFFFFF` / `0x20ECEEEB` | Dial base track & unlit chronograph micro-tick segments |
| `contentPrimary` (`Bone`) | `#F2EFE9` | Primary warm bone-white ink |
| `surfaceActionPrimary` / `contentOnActionPrimary` (`ButtonStone` / `ButtonOnStone`) | `#E5E1D8` / `#0A0B0D` | Primary CTA stone surface & high-contrast ink |
| `contentSecondary` (`Muted`) | `#A59F94` | Secondary warm stone ink |
| `contentTertiary` (`Tertiary`) | `#6F6A62` | Quiet metadata, axis ticks, provenance captions |
| `contentOnPrimarySurface` (`OnBone`) | `#080809` | High-contrast ink on `Bone` surfaces (WCAG AAA) |
| `signalRecoveryHigh` (`RecoveryHigh`) | `#22D968` | Restrained green recovery signal (≥ 67%) |
| `signalRecoveryMid` (`RecoveryMed`) | `#E5B952` | Restrained amber/gold recovery signal (34–66%) |
| `signalRecoveryLow` (`RecoveryLow`) | `#E5484D` | Restrained crimson recovery signal (< 34%) |
| `signalSleep` (`Sleep`) | `#8FB2CC` | Steel-blue sleep & restorative signal |
| `signalStrain` (`Strain`) | `#4A9EE8` | Calm athletic cobalt strain signal |
| `signalLabActive` (`LabActive`) | `#35C989` | Restrained lab / active protocol indicator |
| `signalWarning` (`Warning`) | `#E08B3C` | Caution, confounders, ACK-23 / Safe Mode alerts |
| `chartSwatchSleep` / `chartSwatchActivity` | `#4D6B8E @ 70%` / `#5899E2 @ 80%` | Oscilloscope legend swatches paired with `chartBandSleep` / `chartBandActivity` |

### Semantic Restraint Rules
1. **Color encodes physiology or state, never decoration.** Navigation icons, section headers, and settings rows use `Bone`, `Muted`, and `Tertiary`.
2. **Primary action buttons use `Bone` (`#F2EFE9`) with `OnBone` (`#080809`) ink** — never neon mint/green blobs.
3. **Atmospheric wash** is a soft radial top gradient tinted at `0.10f–0.14f` alpha by the active state (`Recovery` tier on Today, `Sleep` steel blue on Sleep), fading smoothly to `Canvas` (`#080809`).

---

## 3. Typography & Font Voice

- **Sans Voice (`Inter`, SIL OFL 1.1):** Loaded from bundled `res/font/inter.ttf` variable font with real optical weights `300` (Light) through `700` (Bold) via `FontVariation.Settings(FontVariation.weight(w))`. Zero `FontFamily.SansSerif` Roboto fallback.
- **Instrument Voice (`Monospace`):** Tabular monospace (`FontFamily.Monospace`, `fontFeatureSettings = "tnum"`) for all Layer B telemetry readouts, grid headers, time axes, and key-value tables.

| Style (`GooseType`) | Layer | Family / Weight | Size / Line | Tracking | Features |
|---|---|---|---|---|---|
| `HeroLight` | C | Inter Light (300) | 48sp / 52sp | `-1.5sp` | `tnum` |
| `HeroMedium` | C / A | Inter Regular (400) | 34sp / 38sp | `-0.8sp` | `tnum` |
| `DisplaySmall` | A | Inter SemiBold (600) | 22sp / 26sp | `-0.4sp` | `tnum` |
| `MetricNumber` | A | Inter SemiBold (600) | 19sp / 23sp | `-0.3sp` | `tnum` |
| `Title` / `CardTitle` | C / A | Inter Medium (500) | 15sp / 20sp | `-0.1sp` | — |
| `Body` | C / A | Inter Regular (400) | 14sp / 20sp | `0sp` | — |
| `Caption` | C / A | Inter Regular (400) | 12sp / 16sp | `0.1sp` | — |
| `Overline` | C / A | Inter Medium (500) | 10sp / 14sp | `1.2sp` | — |
| `TabularSmall` | A | Inter Medium (500) | 13sp / 16sp | `0sp` | `tnum` |
| `MonoHero` | B | Monospace Medium | 36sp / 40sp | `-0.8sp` | `tnum` |
| `MonoMetric` | B | Monospace SemiBold | 20sp / 24sp | `-0.3sp` | `tnum` |
| `MonoValue` | B | Monospace Medium | 13sp / 17sp | `0sp` | `tnum` |
| `MonoLabel` | B | Monospace Medium | 10sp / 14sp | `1.1sp` | `tnum` |
| `MonoCaption` | B | Monospace Regular | 11sp / 15sp | `0.2sp` | `tnum` |

---

### 3.1 Spacing (`GooseSpacing`, `ui/designsystem/Tokens.kt`)

The scale already in use, named with today's values: `S4 S6 S8 S10 S12 S14 S16` (dp), plus `PanelGap` (12) and `PanelInsetH`/`PanelInsetV` (16/14) as applied by `GooseInstrumentPanel`. New and touched code uses the names; raw `n.dp` literals are replaced page by page. Date labels come from `formatDayLabel` / `formatShortDayLabel` (`domain/GooseDomainModels.kt`), not a hand-built formatter.

## 4. Instrument & Visualization Anatomy

### 4.1 Layer C Monumental Editorial Dial (`GooseEditorialDial`)
- Diameter `188dp`, open-bottom `270°` sweep (`startAngle = 135f`).
- Hair-thin `3.5dp` stroke width with `StrokeCap.Round`; subtle `Color(0x16FFFFFF)` track (dashed when calibrating); sweep-gradient active arc with quiet luminous endpoint dot.
- Inside: `HeroLight` (`48sp`) tabular score, quiet uppercase status kicker (`CHARGE` / tier), zero surrounding card frame.

### 4.2 Layer A Quiet Meter (`GooseQuietMeter`)
- Single-line header: muted label on left, tabular readout + secondary unit on right.
- `3dp` rounded track (`Color(0x14FFFFFF)`) with exact fractional semantic fill below.

### 4.3 Layer A Precision Telemetry Chart (`GooseTelemetryChart`)
- Translucent shaded reference / 30-day baseline band (`Color(0x0AFFFFFF)`).
- `0.5dp` dashed horizontal guide hairlines + right-aligned micro Y-axis labels.
- Slim bars (`8–12dp` width, `2dp` top corner radius): prior days at `0.42f` alpha, latest/active day at `1.0f` full semantic color with exact numeric value drawn directly above the bar.
- Optional overlaid continuous spline curve (e.g., HRV over Recovery, or dashed Sleep Need target line) with solid active endpoint dot.
- Crisp weekday (`M T W T F S S`) or short date ticks along the baseline.

### 4.4 Layer B Chronograph Micro-Tick Bar (`GooseMicroTickBar`)
- `10` or `20` discrete vertical segments (`2dp` width, `2dp–3dp` gap).
- Active segments rendered slightly taller (`100%` height) in semantic color; inactive segments rendered at `70%` height in `Color(0x1FFFFFFF)`.

### 4.5 Layer B Oscilloscope Trace (`GooseOscilloscopeTrace`)
- Continuous `1.5dp` hairline polyline over `#090A0B` canvas with optional shaded sleep/activity vertical windows (`Color(0x128FB2CC)` / `Color(0x124A9EE8)`).
- Horizontal dashed baseline mean line (`0.5dp`).
- Hollow circular markers (`3dp` radius, `#090A0B` fill, `1.2dp` stroke) on discrete series + solid active endpoint dot.
- Monospace time/value ticks (`00:00`, `12:00`, `NOW`).

---


### 4.6 Shared chart (`GooseScrubbableChart`, `GooseChartSeries`)
Every daily chart is a `GooseChartSeries`. Mark types: `BAR`, `SIGNED_BAR`, `LINE`, `LINE_WITH_DOTS`, `STEP`, `DOTS`, `AREA` (line with a faint fill to the axis), `RANGE_BAR` (floating min-to-max bar with a value tick). `overlaySeries` (`ChartOverlaySeries`) draws any number of extra lines on the primary x/y axes, never one lane each; the y domain covers all of them; default empty. Overlays are drawn in the cached static layer (`drawWithCache`); only the crosshair is drawn in the scrub layer, and the scrub readout stays on the primary series.

## 5. Banned Anti-Slop Rules

The following patterns are **explicitly banned** across all Goose UI files:

1. **Zero Box-in-Box Border Soup:** Never nest bordered rounded cards inside bordered cards or wrap every list item in a `1dp` stroked rectangle. Use `0.5dp` hairlines (`GooseColors.Hairline` / `GooseColors.GridRule`) and negative space to separate sections.
2. **Zero Tinted Icon Badge Squares:** Never wrap icons in `36–40dp` tinted rounded squares (`accent.copy(alpha = 0.14f)`). Use bare `18dp` monochrome vector icons (`Bone` / `Muted` / restrained semantic tint when conveying status).
3. **Zero Neon `+` Circular FAB & Neon CTA Blobs:** Never place a `#00F19F` circular FAB in the bottom dock or paint large primary buttons neon mint. Bottom navigation is a floating frosted pill (`Today · Sleep · Trends · More`); `+` Quick Log lives cleanly in the top header; primary buttons are warm `Bone` (`#F2EFE9`) with `#080809` ink.
4. **Zero Chunky Unlabelled Lego-Block Bar Charts:** Every bar/series chart must include baseline context (band or dashed target), horizontal guides, slim bar geometry, highlighted active day, and crisp axis ticks.
5. **Zero Loud Bordered Provenance Pills on Primary Headers:** Provenance (`WHOOP CSV baseline · Local`, `MG Live · Local`) renders as a quiet tertiary inline caption with a `5dp` dot — never a bright colored border badge competing with hero scores.
6. **Zero Raw Roboto (`FontFamily.SansSerif`):** Every text style uses `GooseType` backed by bundled `Inter` variable font or tabular `Monospace`.

---

## 6. Design-Skill Enforcement & Before / After Craft Upgrades

Every Goose Compose surface is audited against four concrete craft disciplines:

### 6.1 `rams-design-audit` (The Removal Test)
- **Rule:** Audit every border, background slab, icon, shadow, badge, and pill — if removing it costs zero understanding or action, delete it. Keep icons strictly where they aid scanning, and reserve at most **one strong color moment per screen** (the live biometric signal).
- **Applied:** Stripped decorative footer shield/rotation icons, removed redundant `B-MODE` row badges, unified all secondary navigation row icons to bare monochrome `Muted` (`#A59F94`), and restricted strong semantic color to each surface's primary physiological signal.

### 6.2 `emil-design-eng` + `apple-design` (Tactile Feel, Interruptible Springs & Zero Layout Shift)
- **Rule:** Touch response registers immediately on press-down via `Modifier.goosePressable` (`MutableInteractionSource` + `animateFloatAsState` spring scale `0.97f`, `Spring.DampingRatioNoBouncy`). Transitions use interruptible `spring()` / `FastOutSlowInEasing` (`0.96f` scale + fade — never scale from `0`, never sluggish ease-in). All changing numbers use `fontFeatureSettings = "tnum"`, and repeated rows use fixed leading slots and constant height to eliminate vertical/horizontal jitter.
- **Applied:** Added `GooseMotion` + `Modifier.goosePressable` across buttons, hero dials, floating dock tabs, top bar controls, quiet meters, pillar cells, journal segments, and tappable rows; added interruptible `AnimatedContent` tab & drill-down transitions in `GooseRoot`; animated hero arc sweeps (`GooseEditorialDial`), quiet meters (`GooseQuietMeter`, `StageMeterRow`), and chronograph bars (`GooseMicroTickBar`) via springs; locked fixed `28dp` leading slots, `58dp` min row height, `42dp` min strap status width, and constant 3-line `GooseAutonomicStrip` height.

### 6.3 `craft-states` (All Real States, Single-Line Row Titles)
- **Rule:** Non-happy-path states (offline strap, calibrating/missing baseline, empty activities, empty lab protocols, empty biomarkers, Safe Mode recovery) share one restrained obsidian grammar (`GooseStatusStrip` / `GooseSafeModeBanner`) with a clear next action — never dead boxes or shouty whole-screen banners. Every repeated row enforces single-line titles (`maxLines = 1, TextOverflow.Ellipsis`) with details on line 2 for uniform scan rhythm.
- **Applied:** Unified offline/sync, calibrating baseline, empty workout, empty N-of-1 protocol, empty evidence ledger, empty sailing/biomarker, and live R-R waiting states onto `GooseStatusStrip` with crisp single-tap next actions; enforced `maxLines = 1, Ellipsis` across `GooseHairlineRow`, `GooseInstrumentKvRow`, `GooseVitalRow`, `SystemHealth` rows, and protocol headers.

### 6.4 Before / After Craft Audit

| Surface / Dimension | Before (Legacy Goose Shell) | After (`C → A → B` + Craft Enforcement) |
|---|---|---|
| **Core Shell & Navigation** | Heavy `#161E24` bottom chrome + radioactive `#00F19F` circular `+` FAB + bordered grey date pill | Floating frosted pill dock (`Today · Sleep · Trends · More`) with spring-animated bone highlight; minimalist top bar with `< Date >`, `GRID`, quiet `MG` dot, and hairline `+` quick-log |
| **Today Hero & Summary** | 3 equal dials trapped inside a bordered `#151B20` card + loud bordered provenance badge + multi-colored icon squares | Layer C atmospheric wash + monumental `3.5dp` spring-animated Recovery dial (`48sp` Inter Light) + Layer A whisper slab (Sleep/Strain meters) + 3-col hairline autonomic strip + hairline list |
| **Drill-Down Inspection** | Nested rounded cards with generic Roboto labels and chunky Lego-block bars | Full Layer B Braun/Leica mode (`#090A0B`, `0.5dp` grid rules, monospace `tnum`, 10/20-tick chronograph bars, oscilloscope traces, dashed KV tables, new 1-tap `GooseTelemetryGridScreen`) |
| **Charts & Data Density** | Unlabelled chunky rounded bars with no baseline band, guides, or active value callout | `GooseTelemetryChart` with shaded 30d/optimal bands, dashed horizontal guides + Y labels, slim muted history bars + vivid active day value callout, weekday ticks, and smooth HRV spline overlay |
| **Color Discipline** | Competing neon `#00F19F` buttons, lime `CLEAR` pills, and rainbow tinted icon boxes across every screen | Warm `Bone` (`#F2EFE9`) primary CTAs, strictly monochrome navigation icons, and at most one strong semantic biometric color moment per screen |
| **Motion & Layout Stability** | Hard instant cuts between tabs/routes, no press-down feedback, shifting row heights on missing deltas | Immediate `0.97f` spring press feedback (`goosePressable`), interruptible `0.96f + fade` `AnimatedContent` transitions, spring-animated arcs/meters, fixed leading slots, and `tnum` everywhere |
| **Empty, Offline & Safe Mode States** | Plain unstyled text dead-ends or bright warning boxes | Unified restrained obsidian `GooseStatusStrip` & `GooseSafeModeBanner` with status dot, single-line title, concise detail, and clear next action |

---

## 7. Behavioral Architecture (Pass 3)

### 7.1 Eye-Flow Pyramid (3s / 15s / 2m)
1. **3-Second Glance (Layer C — Above the Fold):** State-tinted atmospheric wash + monumental `3.5dp` Recovery dial (`CHARGE`) + 1-line human readiness guidance. Immediate morning orientation without reading tables.
2. **15-Second Synthesis (Layer A — Inline Spine):** Whisper-quiet borderless slab (`Sleep Performance` & `Day Strain` horizontal meters) → 3-column hairline autonomic strip (`HRV | RHR | Resp` with 7d deltas) → **one** 24-hour contextual rhythm strip (`Morning` / `Daytime` / `Evening`) → hairline Today list.
3. **2-Minute Deep Inspection (Layer B — Drill-Downs):** 1-tap transition from Today into `GooseTelemetryGridScreen`, `RecoveryDetail`, `StrainDetail`, `DayTimeline`, `HealthMonitor`, `BiohackLab`, and `SailingBiomarkers` on `#090A0B` matte grids with monospace tabular readouts, 10/20-tick bars, and oscilloscope traces.

### 7.2 Spatial Transition & Navigation Grammar (`GooseRoot.kt`)

| Transition | Motion Spec | Behavioral Rule |
|---|---|---|
| **Peer Tab Switch** (`Today`, `Sleep`, `Trends`, `More`) | `fadeIn(160ms) togetherWith fadeOut(120ms)` (`FastOutSlowInEasing`) | Equal-altitude crossfade — **never** slide horizontally between peer bottom tabs. |
| **Drill-Down Push** (`Layer C/A → Layer B`) | `slideInHorizontally(+w/12, 210ms) + fadeIn(210ms) + scaleIn(0.985f, 210ms)` togetherWith `fadeOut(150ms)` | Communicates intentional spatial descent into instrument mode. |
| **Drill-Down Pop** (`Layer B → Layer C/A`) | `fadeIn(160ms)` togetherWith `slideOutHorizontally(+w/10, 160ms) + fadeOut(160ms)` | Closing is always snappier than opening (`160ms` vs `210ms`). |
| **Per-Tab Scroll Continuity** | Independent `ScrollState` per tab + tap-active-tab `animateScrollTo(0)` | Switching tabs never resets scroll; re-tapping the active pill scrolls smoothly to top. |
| **Date Stepping (`< Date >` + Swipe)** | Horizontal swipe on header date strip + `0.78f` opacity hold while querying | Zero blank flicker: previous day stays visible until the new date snapshot resolves. |
| **Consistent 1-Tap Drill-Downs from Today** | Dial → `RecoveryDetail`; Sleep meter → `Sleep`; Strain meter → `StrainDetail`; `HRV/RHR` → `TelemetryGrid`; `Resp` → `HealthMonitor`; `GRID` / row → `TelemetryGrid` | Every summary primitive on Today maps directly to its Layer B instrument counterpart. |

**Routes.** One back stack: `GooseRoute` in `ui/presenter/GooseRouter.kt`, with a string encode/decode and a round-trip arm in `GooseRouteRoundTripTest`. A page that needs its own sub-page (food meal/item/week, strength progression) is a route, not an in-page stack with its own Back handler. `StrengthProgression` and `FoodDay(FoodFrame)` are the first; the page lanes move the remaining in-page stacks onto routes.

### 7.3 24-Hour User Rhythm (`GooseDailyRhythm`)
Directly below Today's autonomic strip sits **one** calm contextual prompt driven by local wall-clock time without shifting the core vertical spine:

| Window | State Condition | Contextual Prompt & 1-Tap Exit |
|---|---|---|
| **Morning** (`05:00–10:59`) | `journalCount == 0` | `"Morning check-in · Log 10-second journal"` → `JOURNAL ›` |
| **Morning** (`05:00–10:59`) | `journalCount > 0` | Concise readiness lock + optimal strain target band (no nag button) |
| **Daytime** (`11:00–19:59`) | Always | Live Strain vs optimal target window (`e.g. 11.8 of 10.0–14.0 target`) → `LOG ACTIVITY ›` |
| **Evening** (`20:00–04:59`) | Active N-of-1 trial unlogged today | Pre-bed protocol dose reminder + Sleep Need + Caffeine-at-bedtime → `LOG DOSE ›` |
| **Evening** (`20:00–04:59`) | Logged / no active trial | Sleep Need (`e.g. 7h 29m needed`) + `Caffeine CLEAR` (or residual mg) → `SLEEP ›` |

### 7.4 Unified Behavioral Banner Priority Matrix (`GooseBehavioralBannerResolver`)
At most **one** calm inline state strip renders at the top of Today, strictly priority-ordered and vanishing completely when healthy:

| Priority | State | Trigger | Calm Surface & 1-Tap Way Out |
|---|---|---|---|
| **1** | `SafeModeActive` | `CrashLoopGuard` triggered (`>=3` crashes / 60s) | `GooseSafeModeBanner` (`Local Backup`, `Crash Log`, `Exit Safe Mode`) |
| **2** | `DayZeroEmpty` | `storedDayCount == 0 && !hasPairedStrap && !isDemo` | `GooseEmptyState` obsidian onboarding (`Import WHOOP Export` + `Pair WHOOP MG`) |
| **3** | `BluetoothOff` | Paired strap exists & Bluetooth adapter off | `GooseStatusStrip` (`Bluetooth is off · Strap link paused`) → `STRAP HUB ›` |
| **4** | `StaleSync` | Paired strap exists & `> 12h` since last sync | `GooseStatusStrip` (`Last synced Xh ago`) → `SYNC NOW ›` |
| **5** | `BatteryRestricted` | Paired strap exists & Android battery optimization active | `GooseStatusStrip` (`Background sync restricted`) → `ALLOW ›` |
| **6** | `Healthy` | None of the above | Renders nothing (only active live backfill progress if syncing). |

### 7.5 Rams / Emil / Craft-States Enforcement Checklist
- [x] **Removal Test (`rams-design-audit`):** Zero decorative footer icons, zero tinted icon squares, zero redundant badges, monochrome secondary navigation icons, at most one strong biometric color moment per screen.
- [x] **Tactile & Interruptible Motion (`emil-design-eng` + `apple-design`):** `Modifier.goosePressable` (`0.97f` spring on press-down), equal-altitude peer tab crossfade, directional push/pop drill-downs, spring-animated dials/meters/micro-ticks, fixed leading slots, `tnum` on every changing numeral.
- [x] **No State Without a Way Out (`craft-states`):** Unified `GooseEmptyState` / `GooseStatusStrip` across Today, Sleep, Trends, Health Monitor, Lab, Sailing/Biomarkers, Strap Hub, and Safe Mode; calibrating nights show dashed dial + honest copy; single-line titles (`maxLines = 1, Ellipsis`) on all repeated rows.


