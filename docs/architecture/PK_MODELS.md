# Clean-Room Pharmacokinetics Mathematical Specification & Compound Ledger (`RC-H9`)

- **Module Target:** `:biohack-core` (`package com.noop.biohack.pk`, pure Kotlin JVM specification & parity oracle); runtime `pk.*` math is owned by Swift `GooseCore` over JNI — see [`ADR-002-pure-pk-jni-seam.md`](./ADR-002-pure-pk-jni-seam.md).
- **Companion ADRs:** [`ADR-001-clean-room-pharmacokinetics.md`](./ADR-001-clean-room-pharmacokinetics.md) · [`ADR-002-pure-pk-jni-seam.md`](./ADR-002-pure-pk-jni-seam.md)
- **Licence Hygiene:** 100% clean-room textbook pharmacokinetics equations + public-domain / primary clinical literature parameter ledger (FDA DailyMed Prescribing Information, PubChem, peer-reviewed clinical pharmacology). Zero code, schemas, or parameter rows copied from `GPL-3.0` (`piru`) or `CC BY-SA` sources.
- **Compounds Specified:** 20 curated profiles across Nutrition/Timing (3), GLP-1s/Incretins (4), and Supplements/Nootropics (13)
- **Numerical Reference Test Vectors:** 12 hand-verified test vectors (`V01`–`V12`) computed in IEEE-754 double precision

---

## 1. Notation & Physical Units

All kinetic time calculations operate in **elapsed hours** $t = (T_{\text{eval}} - T_{\text{dose}}) / 3600.0$ where $T_{\text{eval}}, T_{\text{dose}} \in \mathbb{Z}$ are UTC Unix epoch seconds (immune to DST shifts).

| Symbol | Meaning | Canonical Unit |
|---|---|---|
| $D$ | Administered dose quantity (canonicalized within its `UnitFamily`) | `mg` (for `MASS`), `g` (for Ethanol), `IU` (`ACTIVITY`), `mL` (`VOLUME`) |
| $F \in (0, 1]$ | Absolute (or relative reference) bioavailability | dimensionless |
| $t_{1/2} > 0$ | Apparent terminal elimination half-life | `h` |
| $k_e = \ln(2) / t_{1/2}$ | First-order elimination rate constant | `h⁻¹` |
| $T_{\max} \ge 0$ | Time from absorption start to peak systemic amount | `h` |
| $k_a > 0$ | First-order absorption rate constant from GI or SC depot | `h⁻¹` |
| $t_{\text{lag}} \ge 0$ | Absorption lag time (e.g., fed gastric delay or enteric delay) | `h` |
| $\tau > 0$ | Regular dosing interval (e.g., `168.0 h` weekly, `24.0 h` daily) | `h` |
| $A_{\text{central}}(t)$ | Estimated bioavailable amount in central/systemic compartment | canonical mass (`mg`) |
| $A_{\text{depot}}(t)$ | Unabsorbed bioavailable amount remaining in GI/SC depot | canonical mass (`mg`) |
| $A_{\text{total}}(t)$ | Total bioavailable body burden: $A_{\text{depot}}(t) + A_{\text{central}}(t)$ | canonical mass (`mg`) |
| $C(t)$ | Estimated blood alcohol concentration (Ethanol model only) | `g/dL` |

> **Why `A_central(t)` (amount in mg) instead of plasma concentration `C_p(t)` (ng/mL)?**
> Converting bioavailable amount $A_{\text{central}}(t)$ to plasma concentration $C_p(t) = A_{\text{central}}(t) / V_d$ requires an individual apparent volume of distribution $V_d$, which varies widely with body composition and is unreported for most supplements. Reporting **estimated systemic bioavailable amount (`mg` / `µg`)** is mathematically exact up to the scale factor $1/V_d$, preserves exact peak timing, accumulation ratios, steady-state percentages, and washout fractions, and avoids fabricating unmeasured plasma ng/mL values. The sole exception is **Ethanol**, where Widmark's body-water volume $V_d = W \cdot r$ is clinically well-established and required to express capacity-limited ADH saturation ($K_m$ in `g/dL`).

---

## 2. Exact Mathematical Models

### 2.1 One-Compartment Bateman Oral / Subcutaneous Depot Model

#### Differential System
For a single dose $D$ with bioavailability $F$, absorption lag $t_{\text{lag}} \ge 0$, absorption rate $k_a$, and elimination rate $k_e = \ln(2)/t_{1/2}$, let effective elapsed time be $t_e = t - t_{\text{lag}}$:

$$\frac{dA_{\text{depot}}}{dt_e} = -k_a A_{\text{depot}}, \qquad A_{\text{depot}}(0) = D F$$

$$\frac{dA_{\text{central}}}{dt_e} = k_a A_{\text{depot}} - k_e A_{\text{central}}, \qquad A_{\text{central}}(0) = 0$$

#### Closed-Form Systemic Amount $A_{\text{central}}(t)$ (Bateman Equation)

For $t_e \le 0$: $A_{\text{central}}(t) = 0$.

For $t_e > 0$ and $|k_a - k_e| \ge 10^{-6}$:

$$A_{\text{central}}(t) = D F \frac{k_a}{k_a - k_e} \left(e^{-k_e t_e} - e^{-k_a t_e}\right)$$

#### L'Hôpital Singular Limit ($k_a \to k_e$)
When $|k_a - k_e| < 10^{-6}\text{ h}^{-1}$, direct subtraction causes catastrophic cancellation. Applying L'Hôpital's rule with $k = \frac{1}{2}(k_a + k_e)$:

$$\lim_{k_a \to k_e} A_{\text{central}}(t) = D F \, k \, t_e \, e^{-k t_e}$$

Peak occurs at $t_e^* = 1/k$ with exact peak value $A_{\text{central}}(1/k) = D F e^{-1} \approx 0.36787944 \, D F$.

#### Instantaneous / Intravenous Boundary ($T_{\max} = 0$)
When $T_{\max} = 0$ ($k_a \to +\infty$):

$$A_{\text{central}}(t) = A_{\text{total}}(t) = \begin{cases} 0 & t < 0 \\ D F \, e^{-k_e t} & t \ge 0 \end{cases}$$

#### Exact Total Body Remaining $A_{\text{total}}(t) = A_{\text{depot}}(t) + A_{\text{central}}(t)$
Because $A_{\text{depot}}(t) = D F e^{-k_a t_e}$ for $t_e > 0$ (and $D F$ for $0 \le t \le t_{\text{lag}}$):

For $t < 0$: $A_{\text{total}}(t) = 0$.
For $0 \le t \le t_{\text{lag}}$: $A_{\text{total}}(t) = D F$.
For $t_e > 0$ and $|k_a - k_e| \ge 10^{-6}$:

$$A_{\text{total}}(t) = D F \, e^{-k_a t_e} + D F \frac{k_a}{k_a - k_e}\left(e^{-k_e t_e} - e^{-k_a t_e}\right) = D F \frac{k_a e^{-k_e t_e} - k_e e^{-k_a t_e}}{k_a - k_e}$$

L'Hôpital limit for $|k_a - k_e| < 10^{-6}\text{ h}^{-1}$:

$$\lim_{k_a \to k_e} A_{\text{total}}(t) = D F (1 + k t_e) e^{-k t_e}$$

#### Mass Conservation & Monotonicity Invariants (Property Tests)
1. $0 \le A_{\text{central}}(t) \le A_{\text{total}}(t) \le D F$ for all $t \ge 0$.
2. $A_{\text{total}}(t)$ is strictly non-increasing for $t \ge 0$ (since $dA_{\text{total}}/dt = -k_e A_{\text{central}}(t) \le 0$).
3. Cumulative eliminated mass $A_{\text{elim}}(t) = D F - A_{\text{total}}(t)$ satisfies $\lim_{t \to \infty} A_{\text{elim}}(t) = D F$.
4. Total Area Under the Curve is invariant to $k_a$ and $t_{\text{lag}}$:
   $$\text{AUC}_{0 \to \infty} = \int_0^\infty A_{\text{central}}(t)\,dt = \frac{D F}{k_e}$$

---

### 2.2 Exact Safeguarded Newton-Raphson Solver for $k_a$ Given $(T_{\max}, t_{1/2})$

Differentiating $A_{\text{central}}(t)$ and setting $dA_{\text{central}}/dt_e = 0$ yields the transcendental peak-time relation:

$$T_{\max} = \frac{\ln(k_a / k_e)}{k_a - k_e}$$

#### Log-Ratio Reparameterization (Guaranteed Convergence)
Let $r = k_a / k_e > 0$, $u = \ln(r) \in (-\infty, +\infty)$, and dimensionless target $\alpha = k_e T_{\max} > 0$. Then:

$$g(u) \equiv \frac{u}{e^u - 1} = \alpha$$

Properties of $g(u)$:
- Strictly decreasing and $C^\infty$ on all of $(-\infty, +\infty)$.
- Removable singularity at $u = 0$: $g(0) = 1$, $g'(0) = -\frac{1}{2}$, Taylor series $g(u) = 1 - \frac{u}{2} + \frac{u^2}{12} - \frac{u^4}{720} + O(u^6)$ for $|u| < 10^{-8}$.
- $\lim_{u \to +\infty} g(u) = 0^+$ (fast absorption, $k_a \gg k_e$, $\alpha < 1$).
- $\lim_{u \to -\infty} g(u) = +\infty$ (flip-flop kinetics, $k_a < k_e$, $\alpha > 1$).

| Regime | Condition | Root Location | Physical Interpretation |
|---|---|---|---|
| **Instantaneous / IV** | $T_{\max} = 0$ | $k_a = +\infty$ | Immediate bolus ($e^{-k_e t}$); bypass solver |
| **Normal Absorption** | $0 < \alpha < 1 - 10^{-9}$ | Unique $u^* > 0 \implies k_a > k_e$ | Standard oral / SC depot (all 20 ledger compounds) |
| **Singular Limit** | $|\alpha - 1| \le 10^{-9}$ | $u^* = 0 \implies k_a = k_e$ | Triggers L'Hôpital branch directly |
| **Flip-Flop Kinetics** | $\alpha > 1 + 10^{-9}$ | Unique $u^* < 0 \implies 0 < k_a < k_e$ | Absorption slower than elimination (e.g., custom depot) |

#### Algorithm (Safeguarded Newton-Bisection in $u$)
1. Compute $k_e = \ln(2) / t_{1/2}$ and $\alpha = k_e T_{\max}$. Validate $t_{1/2} > 0$ and $T_{\max} \ge 0$.
2. Handle $T_{\max} == 0$ (IV) and $|\alpha - 1| \le 10^{-9}$ ($k_a = k_e$).
3. Initial guess & certified bracket $[u_{\text{lo}}, u_{\text{hi}}]$:
   - If $\alpha < 1$: $u_0 = \max(10^{-3}, -\ln(\alpha) + \ln(\max(1, -\ln(\alpha))))$; bracket $u_{\text{lo}} = 0$, $u_{\text{hi}} = \max(50, 4 u_0)$ (doubled if $g(u_{\text{hi}}) > \alpha$).
   - If $\alpha > 1$: $u_0 = -\min(50, 2(\alpha - 1))$; bracket $u_{\text{hi}} = 0$, $u_{\text{lo}} = \min(-50, 4 u_0)$ (doubled if $g(u_{\text{lo}}) < \alpha$).
4. Iterate up to 64 steps (typically converges in **4–6 iterations** to $10^{-12}$):
   - Evaluate $f(u) = g(u) - \alpha$ and $f'(u) = \frac{(e^u - 1) - u e^u}{(e^u - 1)^2}$ (using Taylor form when $|u| < 10^{-8}$).
   - Shrink bracket: if $f(u) > 0$ set $u_{\text{lo}} = u$, else set $u_{\text{hi}} = u$.
   - Stop if $|f(u)| < 10^{-12}$.
   - Compute Newton step $u_{\text{next}} = u - f(u) / f'(u)$. If $u_{\text{next}} \notin (u_{\text{lo}}, u_{\text{hi}})$, fall back to bisection $u_{\text{next}} = \frac{1}{2}(u_{\text{lo}} + u_{\text{hi}})$.
   - Stop if $|u_{\text{next}} - u| < 10^{-12}$.
5. Return $k_a = k_e e^{u^*}$.

---

### 2.3 Multi-Dose Superposition, Steady-State Accumulation & Adherent Forecast

#### Arbitrary-Timestamp Linear Superposition
Because the 1-compartment Bateman ODE is linear and time-invariant, the systemic and total body burden at any evaluation timestamp $T$ from a confirmed dose history $\{(T_i, D_i, F_i, k_{a,i}, k_{e,i}, t_{\text{lag},i})\}_{i=1}^N$ is the exact sum:

$$A_{\text{central}}(T) = \sum_{i : T_i \le T} A_{\text{central},i}\!\left(\frac{T - T_i}{3600.0}\right), \qquad A_{\text{total}}(T) = \sum_{i : T_i \le T} A_{\text{total},i}\!\left(\frac{T - T_i}{3600.0}\right)$$

> **Lookback Window Rule:** When rendering a chart over $[T_{\text{start}}, T_{\text{end}}]$, callers MUST query doses over `[T_start - lookbackSec, T_end]` where `lookbackSec = ceil(max(45.0 * 86400.0, 6.0 * maxHalfLifeHours * 3600.0))` so slow-clearing GLP-1 depots dosed prior to the chart window contribute accurately at $T_{\text{start}}$.

#### Analytical Steady-State Metrics (Fixed Dose $D$, Interval $\tau$)
- **Accumulation Ratio:** $R_{\text{acc}} = \frac{1}{1 - e^{-k_e \tau}}$
- **Steady-State Systemic Profile** for $t \in [0, \tau)$:
  $$A_{\text{ss}}(t) = D F \frac{k_a}{k_a - k_e} \left(\frac{e^{-k_e t}}{1 - e^{-k_e \tau}} - \frac{e^{-k_a t}}{1 - e^{-k_a \tau}}\right)$$
  (with L'Hôpital derivative limit when $|k_a - k_e| < 10^{-6}$).
- **Steady-State Time to Peak:**
  $$T_{\max,\text{ss}} = \frac{1}{k_a - k_e} \ln\!\left(\frac{k_a / (1 - e^{-k_a \tau})}{k_e / (1 - e^{-k_e \tau})}\right)$$
- **Steady-State Trough & Peak:** $A_{\text{ss,trough}} = A_{\text{ss}}(0)$, $A_{\text{ss,peak}} = A_{\text{ss}}(T_{\max,\text{ss}})$.
- **Time to Steady-State Fractions:**
  - 90%: $3.32193 \times t_{1/2}$ · 95%: $4.32193 \times t_{1/2}$ · 97%: $5.05889 \times t_{1/2}$.
- **Exact Bateman Total-Body Washout:** Solved numerically via bisection on $A_{\text{total}}(t) / (D F) = \theta$ (default $\theta = 0.03$) for $t \ge T_{\max}$.

#### Confirmed History vs. Optional 14-Day Adherent Forecast Tail
- Historical curves (`epochSec <= asOfEpochSec`) strictly evaluate **confirmed logged doses only**.
- Optional future forecast (`PkForecast.projectAdherentTail`) evaluates confirmed history plus planned schedule doses over `(asOfEpochSec, asOfEpochSec + horizonDays * 86400L]` (default `14` days), returning explicitly tagged forecast points (`isProjected = true`, label `"Projected if adherent"`) never merged into confirmed history.

---

### 2.4 Zero-Order & Michaelis-Menten Saturable Elimination (Ethanol)

**Ethanol explicitly has NO half-life (`halfLifeHours = null`).**

#### Step 1 — Widmark Distribution Volume
$$r = \begin{cases} 0.68 & \text{male} \\ 0.55 & \text{female} \\ 0.615 & \text{nonbinary / unspecified} \end{cases}, \qquad V_d = W \cdot r \text{ (L)} = 10 \cdot W \cdot r \text{ (dL)}$$

One US standard drink = `14.0 g` pure ethanol. Single bolus increment: $\Delta C_0 = \frac{M}{10 \cdot W \cdot r}\text{ g/dL}$.

#### Step 2 — Dual Elimination Modes & Conservative Clearance Bound
1. **Widmark Zero-Order:** $\frac{dC}{dt} = -\beta$ ($\beta = 0.015\text{ g/dL/h}$); $C_{\text{ZO}}(t) = \max(0, C_0 - \beta t)$; $t_{\text{clear,ZO}} = C_0 / \beta$.
2. **Holford (1987) Michaelis-Menten:** $\frac{dC}{dt} = -\frac{V_{\max,C} C}{K_m + C}$, where $V_{\max,\text{mass}} = 8.5 \cdot (W/70.0)\text{ g/h}$, $V_{\max,C} = \frac{V_{\max,\text{mass}}}{10 \cdot W \cdot r} = \frac{0.01214286}{r}\text{ g/dL/h}$, $K_m = 0.009\text{ g/dL}$, $C_{\text{th}} = 0.005\text{ g/dL}$:
   $$t_{\text{clear,MM}}(C_0 \to C_{\text{th}}) = \frac{(C_0 - C_{\text{th}}) + K_m \ln(C_0 / C_{\text{th}})}{V_{\max,C}}$$
3. **Sequential Multi-Drink Evolution (Non-Linear):** Drinks are propagated chronologically; `clearedByEpochSec` is projected as the conservative `max(t_clear_ZO, t_clear_MM)` accompanied by `"Population estimate — not a sobriety or driving test."`.

---

### 2.5 Extended / Bimodal Release & Fed-vs-Fasted Meal Lag

#### Bimodal Release (Immediate + Delayed Zero-Order Infusion)
For dual-phase formulations splitting bioavailable fraction into $f_{\text{IR}} \in [0, 1]$ immediate Bateman release and $f_{\text{ER}} = 1 - f_{\text{IR}}$ zero-order sustained release over $T_{\text{rel}} > 0$ starting at $t_{\text{lag}} \ge 0$ with $R_0 = \frac{D F f_{\text{ER}}}{T_{\text{rel}}}$:

$$A_{\text{central,bimodal}}(t) = A_{\text{Bateman}}(D f_{\text{IR}}, F, k_{a,\text{IR}}, k_e, t) + A_{\text{ER}}(t)$$

$$A_{\text{ER}}(t) = \begin{cases}
0 & t \le t_{\text{lag}} \\
\dfrac{R_0}{k_e}\left(1 - e^{-k_e (t - t_{\text{lag}})}\right) & t_{\text{lag}} < t \le t_{\text{lag}} + T_{\text{rel}} \\
\dfrac{R_0}{k_e}\left(1 - e^{-k_e T_{\text{rel}}}\right) e^{-k_e (t - t_{\text{lag}} - T_{\text{rel}})} & t > t_{\text{lag}} + T_{\text{rel}}
\end{cases}$$

Total $\text{AUC}_{0\to\infty} = \frac{D F}{k_e}$ (exact mass conservation).

#### Fed-vs-Fasted Absorption Lag (`CoreFood` Integration)
When `fedState == FedState.AUTO`, any meal timestamp within `[takenAtEpochSec - 7200L, takenAtEpochSec + 1800L]` activates the compound's `FedEffectSpec(tmaxMultiplier, lagHours, note)`, scaling $T_{\max,\text{fed}} = T_{\max} \times \text{tmaxMultiplier}$ and shifting onset by `lagHours` while conserving total AUC $D F / k_e$.

---

### 2.6 Tissue Saturation, Non-Kinetic Refusal & Personal Half-Life Override

1. **Tissue Saturation (`KineticModel.TissueSaturation` — Creatine Monohydrate):** Daily step saturation $S(d) \in [0, 1]$ with $\Delta S_{\text{up}} = \min(0.18, \text{doseG} / 140.0)$ and washout decay $\Delta S_{\text{down}} = -1/35$ per missed day; `halfLifeHours = null`, `recommendedWashoutDays = 30`.
2. **Homeostatic Intake (`KineticModel.HomeostaticIntake` — Electrolytes, Magnesium):** `halfLifeHours = null`; returns `PkCurveResult.NonKinetic` with optional absorption window / telemetry link.
3. **Tissue-Stored Micronutrient (`KineticModel.TissueStore` — Vitamin D3, Omega-3 EPA/DHA):** `halfLifeHours = null`; returns `PkCurveResult.NonKinetic` linked to `BiomarkerVault`.
4. **Optional Per-Compound `USER_OVERRIDE` Half-Life:** Callers may supply an explicit positive `overrideHalfLifeHours` on a kinetic compound or dose (e.g., personal caffeine `t½`), tagged `PkProvenanceTier.USER_OVERRIDE` — never computed via fabricated CYP fold multipliers.

---

### 2.7 Unit-Family Type Safety

- `UnitFamily`: `MASS` (`MCG`, `MG`, `G` → canonical `mg`), `VOLUME` (`ML` → `mL`), `ACTIVITY` (`IU` → `IU`).
- Cross-family addition (`MG + IU`, `MG + ML`) throws `IllegalArgumentException`.
- Multi-compound 24h overlay renders exact units when 1 kinetic compound is active and switches to non-stacked normalized `% of Peak` (`0..100%`) when 2+ compounds are active.

---

## 3. Hand-Verified Numerical Reference Test Vectors (`V01`–`V12`)

All reference values below are verified in IEEE-754 double precision (`tol = 1e-4` for mg / g/dL and `1e-6` for rate constants in `PkReferenceVectorsTest`).

### V01 — Single-Dose Oral Caffeine (Bateman vs. Legacy Instantaneous)
- **Inputs:** $D = 200.0\text{ mg}$, $F = 0.99$, $T_{\max} = 0.75\text{ h}$, $t_{1/2} = 5.5\text{ h}$, $t_{\text{lag}} = 0.0\text{ h}$.
- **Solved Rates:** $k_e = 0.12602676\text{ h}^{-1}$, $k_a = 5.04577698\text{ h}^{-1}$.

| $t$ (h) | $A_{\text{central}}(t)$ (mg) | $A_{\text{total}}(t)$ (mg) | $A_{\text{depot}}(t)$ (mg) | Legacy `0.5^(t/5.5)` (mg) |
|---:|---:|---:|---:|---:|
| `0.00` | `0.0000` | `198.0000` | `198.0000` | `200.0000` |
| `0.25` | `139.2546` | `195.3370` | `56.0824` | `193.7969` |
| `0.75` ($T_{\max}$) | `180.1423` | `184.6416` | `4.4994` | `181.9619` |
| `2.00` | `157.8198` | `157.8280` | `0.0082` | `155.4406` |
| `5.50` ($1 \times t_{1/2}$) | `101.5360` | `101.5360` | `0.0000` | `100.0000` |
| `12.00` | `44.7566` | `44.7566` | `0.0000` | `44.0796` |
| `27.50` ($5 \times t_{1/2}$) | `6.3460` | `6.3460` | `0.0000` | `6.2500` |

### V02 — Stacked Multi-Dose Oral Caffeine & Bedtime Clearance
- **Inputs:** Dose 1: `150 mg` at `08:00` ($t = 0\text{ h}$); Dose 2: `120 mg` at `14:00` ($t = 6.0\text{ h}$); Bedtime `23:00` ($t = 15.0\text{ h}$).
- **Expected:** `14:00⁻` $A_{\text{central}} = 71.5015\text{ mg}$; `14:00⁺` $A_{\text{total}} = 190.3015\text{ mg}$; `14:45` $A_{\text{central}} = 173.1381\text{ mg}$, $A_{\text{total}} = 175.8377\text{ mg}$; `23:00` $A_{\text{central}} = 62.1925\text{ mg}$ (`MODERATE`); `< 50 mg` at `t = 16.7315 h`; `< 10 mg` at `t = 29.5021 h`.

### V03 — Weekly SC Semaglutide Multi-Week Accumulation & Steady State
- **Inputs:** $D = 0.5\text{ mg}$ weekly ($\tau = 168\text{ h}$), $F = 0.89$, $T_{\max} = 48.0\text{ h}$, $t_{1/2} = 168.0\text{ h}$.
- **Solved:** $k_e = 0.00412588\text{ h}^{-1}$, $k_a = 0.05984377\text{ h}^{-1}$, $R_{\text{acc}} = 2.000000$, $T_{\max,\text{ss}} = 35.5605\text{ h}$, $A_{\text{ss,trough}} = 0.477931\text{ mg}$, $A_{\text{ss,peak}} = 0.768548\text{ mg}$.
- **Checkpoints:** W1 Peak (`48h`): `0.365049 / 0.390217`; W1 Trough (`168h⁻`): `0.238955 / 0.238975`; W4 Trough (`504h⁻`): `0.418187 / 0.418207`; W4 Peak (`539.56h`): `0.716957 / 0.769944`; W4 Day 23 (`552h`): `0.708119 / 0.733288`; W6 Trough (`840h⁻`): `0.462995 / 0.463015`; W6 Peak (`875.56h`): `0.755650 / 0.808637`.

### V04 — Weekly SC Tirzepatide 4-Week Titration Step (2.5 mg → 5.0 mg)
- **Inputs:** $F = 0.80$, $T_{\max} = 24.0\text{ h}$, $t_{1/2} = 120.0\text{ h}$, $\tau = 168.0\text{ h}$. W1–W4 `2.5 mg`, W5–W8 `5.0 mg`.
- **Solved (5.0 mg):** $k_e = 0.00577623\text{ h}^{-1}$, $k_a = 0.13800791\text{ h}^{-1}$, $R_{\text{acc}} = 1.610122$, $T_{\max,\text{ss}} = 20.3979\text{ h}$, $A_{\text{ss,trough}} = 2.547096\text{ mg}$, $A_{\text{ss,peak}} = 5.724650\text{ mg}$.
- **Checkpoints:** W1 Peak (`24h`): `1.741101 / 1.813974`; W1 Trough (`168h⁻`): `0.790964`; W4 Trough (`672h⁻`): `1.247291`; W5 Peak (`692.40h`): `4.569314 / 4.808916`; W5 Day 1 (`696h`): `4.568032 / 4.713777`; W8 Trough (`1176h⁻`): `2.476374`; W8 Peak (`1196.40h`): `5.661789 / 5.901391`.

### V05 — Daily SC Liraglutide Steady State
- **Inputs:** $D = 1.8\text{ mg}$ daily ($\tau = 24\text{ h}$), $F = 0.55$, $T_{\max} = 10.0\text{ h}$, $t_{1/2} = 13.0\text{ h}$.
- **Solved:** $k_e = 0.05331901\text{ h}^{-1}$, $k_a = 0.16821255\text{ h}^{-1}$, $R_{\text{acc}} = 1.385296$, $T_{\max,\text{ss}} = 7.3183\text{ h}$, $A_{\text{ss,trough}} = 0.532421\text{ mg}$, $A_{\text{ss,peak}} = 0.928355\text{ mg}$.
- **Checkpoints:** D1 Peak (`10h`): `0.580863`; D1 Trough (`24h⁻`): `0.377554`; D4 Trough (`72h⁻`): `0.520406`; D4 Peak (`79.32h`): `0.920221`.

### V06 — L'Hôpital Singular Limit Stability ($k_a \to k_e$)
- **Inputs:** $D = 100.0\text{ mg}$, $F = 1.0$, $t_{1/2} = 4.0\text{ h}$ ($k_e = 0.1732867951\text{ h}^{-1}$), $T_{\max} = 1/k_e = 5.7707801636\text{ h}$.
- **Analytic:** $A_{\text{central}} = 100 e^{-1} = 36.7879441171\text{ mg}$, $A_{\text{total}} = 200 e^{-1} = 73.5758882343\text{ mg}$; smooth $C^1$ seam across $\varepsilon \in \{0, 10^{-12}, 10^{-7}, 10^{-5}\}$.

### V07 — Zero-Order Widmark & Michaelis-Menten Ethanol Clearance (2 Standard Drinks)
- **Inputs:** `28.0 g` ethanol at `19:00`; $\beta = 0.015\text{ g/dL/h}$, Holford $V_{\max} = 8.5 \cdot (W/70)\text{ g/h}$, $K_m = 0.009\text{ g/dL}$, $C_{\text{th}} = 0.005\text{ g/dL}$.
- **75 kg Male ($r=0.68, V_d=51.0\text{ L}$):** $C_0 = 0.05490$; ZO clear `3.66 h` (`22:40`), MM clear `4.00 h` (`23:00`) → conservative `max = 4.00 h` (`23:00`).
- **60 kg Female ($r=0.55, V_d=33.0\text{ L}$):** $C_0 = 0.08485$; ZO clear `5.66 h` (`00:39`), MM clear `4.77 h` (`23:46`) → conservative `max = 5.66 h` (`00:39`).

### V08 — Immediate-Release vs. Bimodal Extended-Release Melatonin
- **Inputs:** $F = 0.15$, $t_{1/2} = 0.75\text{ h}$, IR $T_{\max} = 0.5\text{ h}$. IR `0.3 mg` vs. Bimodal ER `2.0 mg` ($f_{\text{IR}} = 0.25, f_{\text{ER}} = 0.75, t_{\text{lag}} = 0.5\text{ h}, T_{\text{rel}} = 4.0\text{ h}$).
- **ER Plateau (µg):** `0.5h: 47.25`, `1.0h: 59.73`, `2.0h: 61.34`, `3.0h: 61.07`, `4.5h: 60.92`, `6.0h: 15.23`, `8.0h: 2.40`.

### V09 — Fed-vs-Fasted Absorption Lag (`CoreFood` Meal Integration)
- **Inputs:** `200 mg` Caffeine ($F = 0.99, t_{1/2} = 5.5\text{ h}$). Fasted $T_{\max} = 0.75\text{ h}, t_{\text{lag}} = 0\text{ h}$ vs. Fed $T_{\max,\text{rel}} = 1.50\text{ h}, t_{\text{lag}} = 0.25\text{ h}$ (peak at `1.75 h`).
- **Expected:** `0.25h: 139.2546 vs 0.0000`, `0.75h: 180.1423 vs 119.0223`, `1.75h: 162.8504 vs 163.8951`, `5.5h: 101.5360 vs 109.2084`, `12.0h: 44.7566 vs 48.1419`; identical $\text{AUC}_{0\to\infty} = 1571.0949\text{ mg}\cdot\text{h}$.

### V10 — Exact Bateman Washout for N-of-1 Lab Trials
- Caffeine: `28.0 h` → `2 d` (or `7 d` habit floor) · Liraglutide SC: `72.9 h` → `4 d` · Tirzepatide SC: `614.5 h` → `26 d` · Semaglutide SC: `867.2 h` → `37 d` · Creatine (Tissue): `30 d`.

### V11 — Buccal Nicotine Pouch Repeated Daytime Dosing
- **Inputs:** `4.0 mg` pouch ($F = 0.50, T_{\max} = 0.5\text{ h}, t_{1/2} = 2.0\text{ h}$) at `09:00`, `12:00`, `15:00`.
- **Expected:** `09:30: 1.6818 mg`, `12:30: 2.3124 mg`, `15:30: 2.5353 mg`, `23:00: 0.1960 mg`.

### V12 — Unit-Family Type Safety & Non-Kinetic Refusal Contract
- `500 µg + 0.5 mg == 1.0 mg`; `5.0 g == 5000.0 mg`; `MG + IU` and `MG + ML` throw `IllegalArgumentException`; `vitamin_d3`, `omega_3`, `electrolytes_sodium`, `magnesium_glycinate`, `magnesium_l_threonate` return `PkCurveResult.NonKinetic` with `halfLifeHours == null`.

---

## 4. Cited Clean-Room Compound Parameter Ledger (20 Compounds)

### 4.1 Nutrition & Timing (3 Compounds)

| ID | Compound | Route & Model | Unit Family / Default | $T_{\max}$ (h) [Range] | $t_{1/2}$ (h) [Range] | $F$ | Primary Citation |
|---|---|---|---|---:|---:|---:|---|
| `caffeine` | **Caffeine** | Oral · `Bateman1Comp` (fed lag: $2.0\times T_{\max}, +0.25\text{h}$) | `MASS` · `100 mg` | `0.75` `[0.25–2.0]` | `5.5` `[2.5–10.0]` | `0.99` | Nehlig A. *Pharmacol Rev*. 2018;70(2):384–411; Blanchard & Sawers 1983; PubChem CID 2519 |
| `ethanol` | **Ethanol (Alcohol)** | Oral · `SaturableEthanol` (Widmark + Michaelis-Menten) | `MASS` · `14 g` | `0.5` `[0.3–1.0]` | `null` | `1.0` | Holford NHG. *Clin Pharmacokinet*. 1987;13(5):273–292; Jones AW 2011 |
| `electrolytes_sodium` | **Electrolytes ($\text{Na}^+$)** | Oral · `HomeostaticIntake` | `MASS` · `500 mg` | `null` | `null` | `0.98` | Sawka MN et al. *Med Sci Sports Exerc* (ACSM). 2007;39(2):377–390 |

### 4.2 GLP-1s & Incretin Mimetics (4 Formulations)

| ID | Compound | Route & Model | Titration Cadence | $T_{\max}$ (h) [Range] | $t_{1/2}$ (h) [Range] | $F$ | Primary Citation |
|---|---|---|---|---:|---:|---:|---|
| `semaglutide_sc` | **Semaglutide (SC Weekly)** | SC Depot · `Bateman1Comp` ($\tau = 168\text{ h}$) | `0.25 → 0.5 → 1.0 → 1.7 → 2.4 mg` q4w | `48.0` `[24–72]` | `168.0` `[156–180]` | `0.89` | FDA DailyMed — Ozempic & Wegovy PI §12.2, §12.3 |
| `semaglutide_oral` | **Semaglutide (Oral Daily)** | Oral SNAC · `Bateman1Comp` ($\tau = 24\text{ h}$) | `3 → 7 → 14 mg` q30d | `1.0` `[0.5–1.5]` | `168.0` `[156–180]` | `0.008` | FDA DailyMed — Rybelsus PI §2.1, §12.3 |
| `tirzepatide_sc` | **Tirzepatide (SC Weekly)** | SC Depot · `Bateman1Comp` ($\tau = 168\text{ h}$) | `2.5 → 5.0 → 7.5 → 10.0 → 12.5 → 15.0 mg` q4w | `24.0` `[8–72]` | `120.0` `[110–130]` | `0.80` | FDA DailyMed — Mounjaro & Zepbound PI §12.2, §12.3 |
| `liraglutide_sc` | **Liraglutide (SC Daily)** | SC Depot · `Bateman1Comp` ($\tau = 24\text{ h}$) | `0.6 → 1.2 → 1.8 → 3.0 mg` q1w | `10.0` `[8–12]` | `13.0` `[11–15]` | `0.55` | FDA DailyMed — Victoza & Saxenda PI §12.2, §12.3 |

### 4.3 Supplements, Nootropics & Stimulants (13 Profiles)

| ID | Compound | Route & Model | Unit Family / Default | $T_{\max}$ (h) [Range] | $t_{1/2}$ (h) [Range] | $F$ | Primary Citation |
|---|---|---|---|---:|---:|---:|---|
| `l_theanine` | **L-Theanine** | Oral · `Bateman1Comp` | `MASS` · `200 mg` | `0.75` `[0.5–0.85]` | `1.1` `[0.9–1.25]` | `1.0` | van der Pijl PC et al. *Nutr Res*. 2010; Scheid L et al. *J Nutr*. 2012 |
| `magnesium_glycinate` | **Magnesium Bisglycinate** | Oral · `HomeostaticIntake` | `MASS` · `200 mg` | `2.0` `[1.5–3.0]` *(window)* | `null` | `0.40` | Schuchardt JP, Hahn A. *Curr Nutr Food Sci*. 2017; Blancquaert L et al. 2019 |
| `magnesium_l_threonate` | **Magnesium L-Threonate** | Oral · `HomeostaticIntake` | `MASS` · `144 mg` | `2.0` `[1.5–3.0]` *(window)* | `null` | `0.40` | Schuchardt JP, Hahn A. *Curr Nutr Food Sci*. 2017 |
| `melatonin_ir` | **Melatonin (IR)** | Oral · `Bateman1Comp` | `MASS` · `0.3 mg` (`300 µg`) | `0.5` `[0.33–1.0]` | `0.75` `[0.65–1.0]` | `0.15` | Harpsøe NG et al. *Eur J Clin Pharmacol*. 2015; PubChem CID 896 |
| `melatonin_er` | **Melatonin (ER / Bimodal)** | Oral · `BimodalRelease` | `MASS` · `2.0 mg` | `2.5` `[2.0–3.0]` *(plateau)* | `0.75` `[0.65–1.0]` | `0.15` | EMA Circadin 2 mg Prolonged-Release Tablets EPAR §5.2; Harpsøe NG et al. 2015 |
| `creatine_monohydrate` | **Creatine Monohydrate** | Oral · `TissueSaturation` | `MASS` · `5000 mg` (`5 g`) | `null` | `null` | `0.95` | Hultman E et al. *J Appl Physiol*. 1996; Kreider RB et al. *JISSN*. 2017 |
| `alpha_gpc` | **Alpha-GPC** | Oral · `Bateman1Comp` *(proxy)* | `MASS` · `300 mg` | `1.5` `[1.0–2.0]` | `5.0` `[4.0–6.0]` | `1.0` | Gatti G et al. *Int J Clin Pharmacol Ther Toxicol*. 1992; PubChem CID 305 |
| `l_tyrosine` | **L-Tyrosine** | Oral · `Bateman1Comp` *(proxy)* | `MASS` · `1000 mg` | `1.75` `[1.5–2.0]` | `2.5` `[2.0–3.5]` | `1.0` | Glaeser BS et al. *Life Sci*. 1979; PubChem CID 6057 |
| `rhodiola_rosea` | **Rhodiola rosea (Salidroside)** | Oral · `Bateman1Comp` *(marker)* | `MASS` · `300 mg` | `2.0` `[1.5–2.5]` | `4.0` `[3.0–5.0]` | `1.0` | Panossian A et al. *Phytomedicine*. 2010;17(7):481–493 |
| `ashwagandha` | **Ashwagandha (Withanolides)** | Oral · `Bateman1Comp` *(marker)* | `MASS` · `300 mg` | `2.5` `[2.0–3.0]` | `6.5` `[5.0–7.3]` | `1.0` | Modi MB et al. *J Ethnopharmacol*; Verma N et al. *Front Pharmacol* |
| `nicotine_buccal` | **Nicotine (Gum / Pouch)** | Buccal · `Bateman1Comp` | `MASS` · `4.0 mg` | `0.5` `[0.25–0.6]` | `2.0` `[2.0–3.0]` | `0.50` | Hukkanen J, Jacob P, Benowitz NL. *Pharmacol Rev*. 2005; Lunell E et al. 2020 |
| `vitamin_d3` | **Vitamin D3 (Cholecalciferol)** | Oral · `TissueStore` | `ACTIVITY` · `2000 IU` | `null` | `null` | `0.70` | Jones G. *Am J Clin Nutr*. 2008;88(2):582S–586S; NIH ODS Fact Sheet |
| `omega_3` | **Omega-3 EPA/DHA** | Oral · `TissueStore` | `MASS` · `2000 mg` | `null` | `null` | `0.75` | Flock MR et al. *J Am Heart Assoc*. 2013; Harris WS et al. *Am J Clin Nutr*. 2013 |
