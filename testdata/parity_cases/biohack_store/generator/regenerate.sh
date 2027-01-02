#!/bin/bash
# Regenerates the R6-01b-4b golden fixtures one directory up from the real Kotlin sources (no Gradle, no emulator).
# Needs: a JDK 11+ (`java`/`javac`) and, in the Gradle/Maven caches, kotlin-compiler-embeddable 1.9.24 (+ its runtime jars),
# kotlinx-coroutines-core-jvm 1.8.1, robolectric sandbox 4.13, android-all-instrumented 14 (for Android libcore org.json and
# compile-time Android API), and xerial sqlite-jdbc 3.41.2.2. All work happens in a `mktemp -d` that is deleted afterwards.
set -euo pipefail
# JDK 19+ prints shortest-digit doubles (JDK-4511638), which is not what Android's libcore prints: refuse it.
# The version line is not always line 1: JAVA_TOOL_OPTIONS makes the JVM print "Picked up ..." first.
JAVA_MAJOR=$(java -version 2>&1 | grep -m1 'version "' | sed -nE 's/.*version "(1\.)?([0-9]+).*/\2/p')
if [ -z "$JAVA_MAJOR" ] || [ "$JAVA_MAJOR" -lt 11 ] || [ "$JAVA_MAJOR" -ge 19 ]; then
  echo "regenerate.sh needs JDK 11-18 (found major version '${JAVA_MAJOR:-unknown}')" >&2
  exit 1
fi
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(cd "$HERE/.." && pwd)
A=$(cd "$HERE/../../../../android" && pwd)
M="$HOME/.gradle/caches/modules-2/files-2.1"
jar() { find "$M/$1" -name "$2" ! -name '*sources*' | head -1; }
AA=$(find "$HOME/.m2/repository/org/robolectric/android-all-instrumented" -name 'android-all-instrumented-14-*.jar' | head -1)
SQL=$(jar org.xerial/sqlite-jdbc 'sqlite-jdbc-3.41.2.2.jar')
COR=$(jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.8.1 '*.jar')
STD=$(jar org.jetbrains.kotlin/kotlin-stdlib/1.9.24 'kotlin-stdlib-1.9.24.jar')
SBX=$(jar org.robolectric/sandbox/4.13 'sandbox-4.13.jar')
KC="$(jar org.jetbrains.kotlin/kotlin-compiler-embeddable/1.9.24 '*.jar'):$STD:$(jar org.jetbrains.kotlin/kotlin-script-runtime/1.9.24 '*.jar')"
KC="$KC:$(jar org.jetbrains.kotlin/kotlin-reflect/1.9.22 '*.jar'):$(jar org.jetbrains.kotlin/kotlin-daemon-embeddable/1.9.24 '*.jar')"
KC="$KC:$(jar org.jetbrains.intellij.deps/trove4j '*.jar'):$(jar org.jetbrains/annotations/13.0 '*.jar'):$COR"

W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/ksrc" "$W/shimout" "$W/orgjson" "$W/res/com/noop/biohack/pk"
JAVA_FILES=$(find "$HERE/shim" -name '*.java')
# shellcheck disable=SC2086
javac -nowarn -d "$W/shimout" -cp "$SQL" $JAVA_FILES
# Android 14 libcore org.json, run on this JDK (class files relabelled from major 61 to 55; the bytecode uses nothing newer).
(cd "$W/orgjson" && unzip -q "$AA" 'org/json/*')
python3 - "$W/orgjson" <<'PY'
import glob, sys
for f in glob.glob(sys.argv[1] + '/org/json/*.class'):
    b = bytearray(open(f, 'rb').read()); b[6:8] = b'\x00\x37'; open(f, 'wb').write(b)
PY
cp "$A/../Tools/compounds.json" "$W/res/com/noop/biohack/pk/compounds.json"

# Members copied verbatim from the app sources the generator cannot compile whole.
B="$A/app/src/main/java/com/noop"
{ echo 'package com.noop.biohack'; echo 'object PkFoodSyncEngine {'
  sed -n '/internal const val UNRESOLVED/p' "$B/biohack/PkFoodSyncEngine.kt"
  awk '/internal fun protectImportedSource/,/^    }$/' "$B/biohack/PkFoodSyncEngine.kt"; echo '}'; } > "$W/ksrc/PkFoodSyncEngineStub.kt"
{ echo 'package com.noop.stability'; echo 'import android.database.sqlite.SQLiteDatabase'
  sed -n '/^data class DbMaintenanceResult/,/^)/p' "$B/stability/GooseMaintenanceEngine.kt"
  echo 'object SqliteMaintenance { fun run(db: SQLiteDatabase, name: String): DbMaintenanceResult = DbMaintenanceResult(name, true) }'; } > "$W/ksrc/StabilityStub.kt"
{ echo 'package com.noop.core'; echo 'import org.json.JSONArray'; echo 'import org.json.JSONObject'; echo 'import java.io.File'
  echo 'import java.security.MessageDigest'; echo 'object CoreBackupFoodCut {'
  awk '/internal fun journalFoodCut/,/^    }$/' "$B/core/CoreBackup.kt"; echo '}'; } > "$W/ksrc/CoreBackupFoodCut.kt"
{ echo 'package com.noop.prefs'; echo 'object NoopPrefs {'
  grep -E 'const val KEY_(BACKGROUND_CONNECTION|ILLNESS_WATCH|BATTERY_ALERTS|JOURNAL_REMINDER_ENABLED|CYCLE_TRACKING|SPO2_CANDIDATE_DISPLAY|STRUCTURED_EXPERIMENTS) ' "$B/prefs/NoopPrefs.kt"
  echo '}'; } > "$W/ksrc/NoopPrefsStub.kt"
{ echo 'package com.noop.data'; echo 'import com.noop.prefs.NoopPrefs'; echo 'import org.json.JSONObject'
  awk '/^object GooseBackupPrefsCodec/,/^}$/' "$B/data/BackupSettings.kt"; } > "$W/ksrc/GooseBackupPrefsCodecCopy.kt"
cp "$HERE/Gen.kt" "$W/ksrc/"

SRC="$(find "$A/biohack-core/src/main/kotlin" -name '*.kt' | grep -v /concierge/) $B/biohack/BiohackStore.kt $B/biohack/DoseCaptureRecord.kt"
SRC="$SRC $B/biohack/GooseTwinStateJsonCodec.kt $B/biohack/BiohackTrialStoreOps.kt $B/biohack/BiohackJsonCodec.kt"
SRC="$SRC $B/biohack/BiohackStoreValidation.kt $B/biohack/InMemoryBiohackStore.kt $B/biohack/SqliteBiohackStore.kt"
SRC="$SRC $B/biohack/BiohackStoreProvider.kt"
SRC="$SRC $B/biohack/PendingFoodWrite.kt $B/biohack/BiohackMutationSignal.kt $(ls "$W"/ksrc/*.kt)"
# shellcheck disable=SC2086
java -Xmx3g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 11 -nowarn \
  -classpath "$W/shimout:$AA:$COR:$STD:$SBX" -d "$W/kout" $SRC
java -Duser.timezone=UTC -Dfile.encoding=UTF-8 -cp "$W/orgjson:$W/shimout:$W/kout:$W/res:$SQL:$COR:$STD" gen.GenKt "$OUT" "$W/tmp"
