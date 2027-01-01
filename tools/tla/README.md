# Goose TLA+ checks

```sh
TLA_JAR=/path/to/tla2tools.jar bash tools/tla/check.sh
```

Use Java and a local [`tla2tools.jar`](https://github.com/tlaplus/tlaplus/releases); the jar is not vendored. Without `TLA_JAR`, the runner checks `$XDG_DATA_HOME/tla` (default `~/.local/share/tla`), `/usr/share/java`, `/usr/local/share/java`, and `/opt/homebrew/share/java`. TLC runs offline with one worker and a fixed fingerprint in a temporary directory. The [runner](check.sh) lists the exact expected results: ten configs must complete successfully; 23 controls must exit with TLC's invariant-violation status and the named invariant, not merely any failure.

| Module | Boundary exercised |
| --- | --- |
| `WireCapture` | Two stop epochs, three OFF replies, ten quiet ticks and the capture/history lease. No counter rollover or backing-store rollback model. |
| `WireHistory` | Two W5 chunks, Android/iOS ACK dispatch, 0/4/8 payload bytes and durable evidence. Controls cover short tokens, reject caps and optimistic markers. |
| `StoreReplay` | One owner/second and two HR origins across hot/cold replay. The alternate-origin loss is a counterexample, not a guarantee of retention. |
| `StoreDirty` | One day; revision-fenced fingerprint publication and retirement as inputs change. |
| `BeatJoin` | Bounded history/live beat promotion across DB publication and Android Today revision. |
| `OxygenJoin` | Daily winner, staleness, carry, and export ledger across consumers. `OxygenJoinSeed` also runs the safety checks with prior export state. |
| `WakeJoin` | Two captures and a prior day; capture-offset versus dose/wake clocks and ethanol exclusion. Historical model literals include the unit mismatch; canonical mass is mg. |
| `AppleRead` | Two modes, current and past-day publication, synchronous `presentBundle`/`writing` admission, one meal plus caffeine, and a caffeine-only retry after a partial commit. Four read serials bound the race. The control deliberately retargets a write after admission; PR #302 pins it instead. |
| `ApplePin` | 21/90-day windows and bidirectional selection, reset, or follow-today. The `SameDate` control reproduces the live index rebinding in [`TrendsScreen.swift` line 37](../../noop-android/GooseiOS/Screens/Trends/TrendsScreen.swift#L37): a new end day does not clear the stored index. |

The seven unchanged models are the retained bounded checks from the architecture atlas audit; `AppleRead` and `ApplePin` are aligned to PR #302. Controls include live gaps, historical failure modes, and deliberate false claims used to show reachability. They are not all current product bugs. See [system invariants](../../docs/architecture/INVARIANTS.md) for production anchors and unmodeled guards.
