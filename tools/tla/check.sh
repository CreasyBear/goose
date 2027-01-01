#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

root=$(cd -- "$(dirname -- "$0")" && pwd -P)
jar=${TLA_JAR:-}
if [[ -z $jar ]]; then
  for candidate in "${XDG_DATA_HOME:-$HOME/.local/share}/tla/tla2tools.jar" \
    /usr/share/java/tla2tools.jar /usr/local/share/java/tla2tools.jar /opt/homebrew/share/java/tla2tools.jar; do
    if [[ -f $candidate && -r $candidate ]]; then jar=$candidate; break; fi
  done
fi
if [[ ! -f $jar || ! -r $jar ]]; then
  printf 'Set TLA_JAR to a readable tla2tools.jar (see tools/tla/README.md).\n' >&2
  exit 2
fi
case $jar in /*) ;; *) jar=$PWD/$jar ;; esac
command -v java >/dev/null || { printf 'Java is required to run TLC.\n' >&2; exit 2; }

work=$(mktemp -d "${TMPDIR:-/tmp}/goose-tlc.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cp "$root"/*.tla "$root"/*.cfg "$work/"
cd "$work"
shopt -s nullglob
positive=0 negative=0 failed=0
for cfg in *.cfg; do
  case_name=${cfg%.cfg}
  case $case_name in
    ApplePin|AppleRead|BeatJoin|OxygenJoin|OxygenJoinSeed|StoreDirty|StoreReplay|WakeJoin|WireCapture|WireHistory) expected= ;;
    ApplePinControl) expected=SameDate ;;
    AppleReadControl) expected=ScreenEqualsDestination ;;
    BeatJoinComplete) expected=CurrentCompletion ;;
    BeatJoinHeld) expected=NoHeldOld ;;
    BeatJoinLate) expected=NoMissedPromotion ;;
    BeatJoinReach) expected=NoEndToEnd ;;
    OxygenJoinCarry) expected=SameCarry ;;
    OxygenJoinLedger) expected=NoLedgerGap ;;
    OxygenJoinLow) expected=NoLowExport ;;
    OxygenJoinMirror) expected=Mirror ;;
    OxygenJoinWinner) expected=CommonWinner ;;
    StoreDirtyStale) expected=AlwaysCurrent ;;
    StoreReplayLoss) expected=BothOriginsSurvive ;;
    WakeJoinBoth) expected=OwnWakeWhenBoth ;;
    WakeJoinDate) expected=EveryPlotDate ;;
    WakeJoinDuring) expected=NoDuring ;;
    WakeJoinLate) expected=FreshTarget ;;
    WakeJoinMatch) expected=EachOwnWake ;;
    WakeJoinSplit) expected=NoPreviewSplit ;;
    WireCaptureControl) expected=RepliesImplyQuiet ;;
    WireHistoryCap) expected=AllRejectsDurable ;;
    WireHistoryMarker) expected=MarkerMeansSubmission ;;
    WireHistoryShort) expected=NoSyntheticToken ;;
    *) printf 'FAIL %s: undeclared config\n' "$case_name" >&2; ((failed += 1)); continue ;;
  esac
  for module in *.tla; do
    [[ $case_name == "${module%.tla}"* ]] && break
  done
  if [[ $case_name != "${module%.tla}"* ]]; then
    printf 'FAIL %s: module not found\n' "$case_name" >&2
    ((failed += 1))
    continue
  fi
  rc=0
  java -Xmx256m -XX:+UseParallelGC -Dutil.ExecutionStatisticsCollector.id=NO_STATISTICS \
    "-Djava.io.tmpdir=$work" "-Duser.home=$work" -cp "$jar" tlc2.TLC \
    -workers 1 -fp 0 -metadir "states-$case_name" -config "$cfg" "$module" >tlc.log 2>&1 || rc=$?
  errors=$(awk '/^Error:/ && $0 != "Error: The behavior up to this point is:"' tlc.log)
  if [[ -z $expected && $rc == 0 && -z $errors ]] &&
    grep -Fxq 'Model checking completed. No error has been found.' tlc.log; then
    printf 'PASS %s\n' "$case_name"
    ((positive += 1))
  elif [[ -n $expected && $rc == 12 && $errors == "Error: Invariant $expected is violated." ]]; then
    printf 'PASS %s: caught %s\n' "$case_name" "$expected"
    ((negative += 1))
  else
    printf 'FAIL %s: exit %s, expected %s\n' "$case_name" "$rc" "${expected:-success}" >&2
    cat tlc.log >&2
    ((failed += 1))
  fi
done
printf '%d positive, %d negative controls, %d failed\n' "$positive" "$negative" "$failed"
[[ $positive == 10 && $negative == 23 && $failed == 0 ]]
