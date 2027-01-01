package gen

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.*
import com.noop.biohack.pk.*
import com.noop.core.CoreBackupFoodCut
import com.noop.data.GooseBackupPrefsCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// R6-01b-4b golden-fixture generator. Runs the real Kotlin BiohackStore.kt / BiohackJsonCodec / CoreBackup.journalFoodCut /
// GooseBackupPrefsCodec on Android libcore org.json and SQLite (xerial, with Android CursorWindow getString semantics).

fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun sha(s: String) = sha(s.toByteArray(Charsets.UTF_8))

val canonMethod = BiohackJsonCodec::class.java.getDeclaredMethod("canonicalizeJsonValue", Any::class.java).apply { isAccessible = true }
fun canonical(v: Any?) = canonMethod.invoke(BiohackJsonCodec, v) as String
val quoteMethod = BiohackJsonCodec::class.java.getDeclaredMethod("jsonQuote", String::class.java).apply { isAccessible = true }
fun quote(s: String) = quoteMethod.invoke(BiohackJsonCodec, s) as String

val PIECES = listOf("a", "dose", "Caffeine", "/", "a/b", "https://ex.example/x/y?q=1", "é", "日本", "😀", "\"q\"", "\\", "\n", "\t",
    "\u0001", "</tag>", " ", "Mg", "100%", "naïve", "ß", " ", "Ω", "x/", "/y", "")
val CATALOG = listOf("caffeine", "melatonin", "l_theanine", "magnesium_glycinate", "creatine")

class Gen(seed: Long) {
    val r = Random(seed)
    fun str(maxPieces: Int = 2): String = (0 until 1 + r.nextInt(maxPieces)).joinToString("") { PIECES[r.nextInt(PIECES.size)] }
    fun id(p: String) = p + "-" + Integer.toHexString(r.nextInt(0xFFFFF))
    fun dbl(): Double = when (r.nextInt(12)) {
        0 -> (1 + r.nextInt(500)).toDouble()
        1 -> r.nextInt(100000) / 100.0
        2 -> (1 + r.nextInt(999)) * Math.pow(10.0, -(4 + r.nextInt(6)).toDouble())
        3 -> 1e7 + r.nextInt(1_000_000_000) + r.nextInt(1000) / 1000.0
        4 -> (1 + r.nextInt(99)) * Math.pow(10.0, (19 + r.nextInt(4)).toDouble())
        5 -> (1e16 + (r.nextLong() ushr 1) % 9_000_000_000_000_000_000L).toDouble()
        6 -> r.nextDouble() * Math.pow(10.0, (r.nextInt(30) - 12).toDouble())
        7 -> 0.1 + 0.2
        8 -> 1.0 / 3.0
        9 -> r.nextDouble()
        10 -> 2.5
        else -> 1e7 * (1 + r.nextInt(9))
    }
    fun posDbl(): Double { var d = dbl(); if (d <= 0.0) d = 1.0; return d }
    fun epoch() = 1_600_000_000L + r.nextInt(300_000_000)
}

fun versionKeys(v: Int): Set<String> {
    val v1 = setOf("stack", "doses", "protocols", "observations", "evidenceLedger", "metabolicLogs", "sailingSessions", "biomarkerPanels")
    val v2 = v1 + setOf("schedules", "customCompounds", "compoundOverrides")
    val v3 = v2 + setOf("doseNotes", "foodSuppressions")
    val v4 = v3 + setOf("presets", "inventory")
    return when (v) { 1 -> v1; 2 -> v2; 3 -> v3; 4 -> v4; else -> v4 + setOf("doseCaptures", "recoveries") }
}

fun envelope(version: Int, exportedAtMs: Long, payload: JSONObject): String {
    val c = canonical(payload)
    val format = if (version == 5) "goose-biohack-vault-v5" else "goose-biohack-vault-v$version"
    return "{\n  \"format\": ${quote(format)},\n  \"schemaVersion\": $version,\n  \"exportedAtMs\": $exportedAtMs,\n" +
        "  \"sha256\": ${quote(sha(c))},\n  \"payload\": $c\n}\n"
}

fun populate(g: Gen, store: BiohackStore) {
    fun attempt(block: () -> Unit) { try { block() } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { } }
    repeat(g.r.nextInt(2)) {
        attempt { store.upsertStackCompound(StackCompound(g.id("s"), g.str(), g.posDbl(), g.posDbl(), g.str(), g.r.nextBoolean())) }
    }
    val compounds = mutableListOf<String>()
    if (g.r.nextInt(3) == 0) {
        val cid = CATALOG[g.r.nextInt(CATALOG.size)]
        attempt { store.upsertInventory(PkInventoryItem(cid, g.str(2), g.posDbl() * 1000, g.posDbl(), g.epoch())); compounds.add(cid) }
    }
    if (g.r.nextInt(4) == 0) {
        val cid = CATALOG[g.r.nextInt(CATALOG.size)]
        attempt {
            store.upsertPreset(PkPreset(g.id("p"), cid, g.str(2), PkPresetMode.CAPSULE_TABLET, unitStrengthMg = g.posDbl(),
                defaultCountOrDose = (1 + g.r.nextInt(4)).toDouble(), createdAtEpochSec = g.epoch()))
        }
    }
    if (g.r.nextInt(4) == 0) {
        attempt { store.upsertCompoundOverride(PkCompoundOverride(CATALOG[g.r.nextInt(CATALOG.size)], 0.5 + g.r.nextInt(400) / 7.0, g.str(), g.epoch())) }
    }
    if (g.r.nextInt(5) == 0) {
        attempt {
            store.upsertSchedule(DoseSchedule(g.id("sch"), CATALOG[g.r.nextInt(CATALOG.size)], g.epoch(), g.r.nextBoolean(),
                listOf(TitrationStep(0, DoseQuantity(g.posDbl(), DoseUnit.MG), 12.0 + g.r.nextInt(12), 1 + g.r.nextInt(30), g.str(2))),
                note = g.str()))
        }
    }
    val doseIds = mutableListOf<String>()
    val manualIds = mutableListOf<String>()
    repeat(g.r.nextInt(3)) {
        val food = g.r.nextInt(4) == 0
        val cid = if (compounds.isNotEmpty() && g.r.nextBoolean()) compounds[0] else CATALOG[g.r.nextInt(CATALOG.size)]
        val mg = g.posDbl()
        val e = DoseEvent(
            id = g.id("d"), compoundId = cid, compoundName = g.str(2), doseMg = mg, takenAtEpochSec = g.epoch(), halfLifeHours = g.posDbl(),
            note = g.str(), sourceKind = if (food) listOf(DoseSourceKind.FOOD_LOG_MEASURED, DoseSourceKind.FOOD_LOG_ESTIMATED)[g.r.nextInt(2)] else DoseSourceKind.MANUAL,
            externalRefId = if (food) "food:" + g.id("f") + ":" + g.r.nextInt(3) else null,
            overrideHalfLifeHours = if (g.r.nextInt(5) == 0) g.posDbl() else null,
            utcOffsetSeconds = if (g.r.nextBoolean()) 900 * (g.r.nextInt(57) - 28) else null,
        )
        attempt { if (food) store.upsertFoodDerivedDose(e) else { store.logDose(e); manualIds.add(e.id) }; doseIds.add(e.id) }
    }
    for (d in doseIds) if (g.r.nextInt(3) == 0) {
        attempt {
            store.insertDoseNote(DoseSessionNote(g.id("n"), d, g.epoch(), DoseNoteMood.values()[g.r.nextInt(DoseNoteMood.values().size)],
                1 + g.r.nextInt(5), listOf(g.str(1), g.str(1)), g.str()))
        }
    }
    // Only manual doses: removing a food dose stamps its suppression with the wall clock, which would make the file irreproducible.
    if (manualIds.isNotEmpty() && g.r.nextInt(4) == 0) attempt { store.deleteDoseForUndo(manualIds[0], g.id("op")) }
    if (g.r.nextInt(4) == 0) attempt { store.suppressExternalRef("food:" + g.id("f") + ":1", "USER_DELETED", g.epoch()) }
    if (g.r.nextInt(3) == 0) {
        attempt {
            store.saveMetabolicLog(MetabolicDayLog("2026-%02d-%02d".format(1 + g.r.nextInt(12), 1 + g.r.nextInt(28)), g.epoch(), null,
                g.dbl(), g.dbl(), if (g.r.nextBoolean()) g.dbl() else null, setOf(ConfounderType.values()[g.r.nextInt(ConfounderType.values().size)]), g.str()))
        }
    }
    if (g.r.nextInt(3) == 0) {
        attempt {
            val date = "2026-%02d-%02d".format(1 + g.r.nextInt(12), 1 + g.r.nextInt(28))
            store.saveBiomarkerPanel(BiomarkerPanel(g.id("bp"), date, g.str(2),
                listOf(BiomarkerReading("ldl", g.str(1), g.dbl(), "mg/dL", date, g.str(1), ""))))
        }
    }
    if (g.r.nextInt(5) == 0) store.saveRecovery(g.id("rec"), """{"kind":"x","v":${g.r.nextInt(9)}}""")
}

fun vaults(out: File, tmp: File) {
    val g = Gen(0x60075E)
    val arr = JSONArray()
    val texts = mutableListOf<String>()
    var sqliteChecked = 0
    for (i in 0 until 1000) {
        val store = InMemoryBiohackStore()
        populate(g, store)
        if (i % 50 == 4) {
            // A v5 vault whose capture `applied` is an integral double in [1e7, 2^63): it stays a Double (not re-parsed), so
            // canonicalization must keep Java's E-notation (`8.0E7`) instead of collapsing it to a long. No RNG draw here.
            val big = listOf(8.0E7, 1.0E18, 1.2345678E16, 5.2362980303875492E18)[(i / 50) % 4]
            store.upsertInventory(PkInventoryItem("creatine", "mg", 9.0E18, 0.0, 1_700_000_000L))
            store.logDose(DoseEvent(id = "big-$i", compoundId = "creatine", compoundName = "Creatine", doseMg = big,
                takenAtEpochSec = 1_700_000_000L, halfLifeHours = 5.5, utcOffsetSeconds = 0))
        }
        val nowMs = 1_700_000_000_000L + g.r.nextInt(1_000_000_000)
        val v5 = store.exportBackupJson(nowMs)
        val version = 1 + i % 5
        val text = if (version == 5) v5 else {
            val p = JSONObject(v5).getJSONObject("payload")
            val keep = versionKeys(version)
            p.keys().asSequence().toList().filter { it !in keep }.forEach { p.remove(it) }
            envelope(version, nowMs, p)
        }
        val parsed = BiohackJsonCodec.parseAndVerifyVaultJson(text)
        check(parsed.schemaVersion == version)
        val root = JSONObject(text)
        val entry = JSONObject().put("i", i).put("version", version).put("sha256", root.getString("sha256"))
        // Kotlin import -> export with a fixed clock, in memory and (every fourth vault) on SQLite.
        val reMem = InMemoryBiohackStore().apply { importBackupJson(text) }.exportBackupJson(1_800_000_000_000L)
        entry.put("reimportSha256", JSONObject(reMem).getString("sha256"))
        if (i % 4 == 0) {
            val dir = File(tmp, "v$i").apply { mkdirs() }
            val sq = SqliteBiohackStore(Context(dir))
            sq.importBackupJson(text)
            entry.put("reimportSqliteSha256", JSONObject(sq.exportBackupJson(1_800_000_000_000L)).getString("sha256"))
            sq.close(); dir.deleteRecursively(); sqliteChecked++
        }
        arr.put(entry)
        texts.add(text)
    }
    // Java Double.toString (OpenJDK FloatingDecimal, the algorithm Android libcore ships) for quirk-prone doubles.
    val d = JSONArray()
    val dr = Random(0x60075E + 1)
    val fixed = listOf(5.2362980303875492E18, 2e23, 1e23, 9.007199254740993E15, 1e7, 1.0E-3, 9.999999999999999E-4, 1e-5,
        Double.MIN_VALUE, Double.MAX_VALUE, 4.9e-324, 2.2250738585072014E-308, 0.1 + 0.2, 1.0 / 3.0, 100.0, 123456789.0,
        1.2345678E7, 9999999.999999998, 5.4907352801620476E19, 2.82879384806159E17, -0.0, 0.0)
    val all = fixed.toMutableList()
    for (k in 0 until 800) all.add(when (k % 6) {
        0 -> java.lang.Double.longBitsToDouble(dr.nextLong())
        1 -> Math.pow(10.0, dr.nextDouble() * 44 - 22)
        2 -> ((dr.nextLong() ushr 1) % 9_200_000_000_000_000_000L).toDouble()
        3 -> Math.round(dr.nextDouble() * 1e9) / Math.pow(10.0, dr.nextInt(12).toDouble())
        4 -> java.lang.Double.longBitsToDouble((dr.nextLong() ushr 12) or (dr.nextInt(2046) + 1).toLong().shl(52))
        else -> dr.nextDouble() * Math.pow(2.0, (dr.nextInt(200) - 100).toDouble())
    })
    for (x in all) if (x.isFinite()) d.put(JSONArray().put(java.lang.Long.toHexString(java.lang.Double.doubleToRawLongBits(x))).put(x.toString()))
    val head = JSONObject()
        .put("generator", "R6-01b-4b Kotlin/JVM (BiohackStore.kt exportBackupJson, Android libcore org.json, SQLite)")
        .put("seed", "0x60075E").put("count", arr.length()).put("sqliteReimportChecked", sqliteChecked)
        .put("reimportExportedAtMs", 1_800_000_000_000L).put("zone", "UTC").put("javaDoubleToString", d).toString()
    // Each vault is embedded as its exact export text (valid JSON), not as an escaped string, to keep the file compact.
    val sb = StringBuilder(head.dropLast(1)).append(",\"vaults\":[\n")
    for (k in 0 until arr.length()) {
        val e = arr.getJSONObject(k).toString()
        sb.append(e.dropLast(1)).append(",\"vault\":").append(texts[k].trimEnd()).append("}")
        sb.append(if (k + 1 < arr.length()) ",\n" else "\n")
    }
    sb.append("]}\n")
    JSONObject(sb.toString())
    out.writeText(sb.toString())
}

// ── Schema ────────────────────────────────────────────────────────────────────────────────────────────────

val V1_SQL = listOf(
    "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
    "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)",
    "CREATE INDEX idx_doses_takenAt ON dose_logs(takenAt)",
    "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
    "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
    "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
    "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)",
    "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)",
    "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('legacy-1', 1700000000, '{\"id\":\"legacy-1\",\"compoundId\":\"caffeine\",\"compoundName\":\"Caffeine\",\"doseMg\":100,\"takenAtEpochSec\":1700000000,\"halfLifeHours\":5.5}')",
    "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('legacy-2', 1700003600, '{\"id\":\"legacy-2\",\"compoundId\":\"melatonin\",\"compoundName\":\"Melatonin / ER\",\"doseMg\":0.5,\"takenAtEpochSec\":1700003600,\"halfLifeHours\":1,\"doseAmount\":500,\"doseUnit\":\"MCG\",\"route\":\"SUBLINGUAL\",\"note\":\"a/b\"}')",
    "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('legacy-bad', 1700007200, 'not json')",
    "INSERT INTO stack_items (id, payload) VALUES ('caffeine', '{\"id\":\"caffeine\",\"name\":\"Caffeine\",\"defaultDoseMg\":100,\"halfLifeHours\":5.5,\"timingLabel\":\"AM\"}')",
)

fun rows(db: SQLiteDatabase, sql: String): JSONArray {
    val out = JSONArray()
    db.rawQuery(sql, null).use { c ->
        while (c.moveToNext()) {
            val row = JSONArray()
            for (i in 0 until c.columnCount) row.put(if (c.isNull(i)) JSONObject.NULL else c.getString(i))
            out.put(row)
        }
    }
    return out
}

fun dump(file: File): JSONObject {
    val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    try {
        val master = rows(db, "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name")
        val info = JSONObject()
        val tables = rows(db, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
        for (i in 0 until tables.length()) {
            val t = tables.getJSONArray(i).getString(0)
            info.put(t, rows(db, "SELECT cid, name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('$t') ORDER BY cid"))
        }
        val indexes = JSONObject()
        val idx = rows(db, "SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%' ORDER BY name")
        for (i in 0 until idx.length()) {
            val n = idx.getJSONArray(i).getString(0)
            indexes.put(n, rows(db, "SELECT seqno, cid, name FROM pragma_index_info('$n') ORDER BY seqno"))
        }
        return JSONObject().put("userVersion", db.version).put("sqliteMaster", master).put("tableInfo", info).put("indexInfo", indexes)
            .put("doseRows", rows(db, "SELECT id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, schedule_id, " +
                "dose_unknown, note, override_half_life_hours, source_kind, external_ref_id, user_modified FROM dose_logs ORDER BY id"))
    } finally { db.close() }
}

fun seedStatements(file: File): JSONArray {
    val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    try {
        val out = JSONArray()
        // Tables first (creation order), then indexes, then every row as a literal INSERT.
        val master = rows(db, "SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY CASE type WHEN 'table' THEN 0 ELSE 1 END, rowid")
        val tables = mutableListOf<String>()
        for (i in 0 until master.length()) {
            val m = master.getJSONArray(i)
            out.put(m.getString(2))
            if (m.getString(0) == "table") tables.add(m.getString(1))
        }
        for (t in tables) {
            val cols = rows(db, "SELECT name FROM pragma_table_info('$t') ORDER BY cid")
            val names = (0 until cols.length()).map { cols.getJSONArray(it).getString(0) }
            val quoted = names.joinToString(" || ', ' || ") { "quote(\"$it\")" }
            val vals = rows(db, "SELECT $quoted FROM \"$t\" ORDER BY rowid")
            for (i in 0 until vals.length()) out.put("INSERT INTO $t (${names.joinToString(", ")}) VALUES (${vals.getJSONArray(i).getString(0)})")
        }
        return out
    } finally { db.close() }
}

fun schema(out: File, tmp: File) {
    val dir = File(tmp, "schema").apply { mkdirs() }
    val ctx = Context(dir)
    val helperClass = Class.forName("com.noop.biohack.SqliteBiohackStore\$OpenHelper")
    val helper = helperClass.getDeclaredConstructor(Context::class.java, String::class.java).apply { isAccessible = true }.newInstance(ctx, "unused")
    fun step(name: String, db: SQLiteDatabase) = helperClass.getDeclaredMethod(name, SQLiteDatabase::class.java).apply { isAccessible = true }.invoke(helper, db)

    val result = JSONObject()
    // Fresh create.
    SqliteBiohackStore(ctx, "fresh.sqlite").use { it.listStack() }
    result.put("fresh", JSONObject().put("seedVersion", 0).put("seed", JSONArray()).put("expected", dump(File(dir, "fresh.sqlite"))))
    // Legacy seeds v1..v4: v1 by hand (the Kotlin migration tests' DDL), each later seed by the real private upgrade step.
    var prev: File? = null
    for (v in 1..4) {
        val f = File(dir, "seed_v$v.sqlite")
        if (prev == null) {
            SQLiteDatabase.openOrCreateDatabase(f, null).apply { V1_SQL.forEach(::execSQL); version = 1; close() }
        } else {
            prev.copyTo(f)
            SQLiteDatabase.openOrCreateDatabase(f, null).apply {
                beginTransaction()
                when (v) { 2 -> step("upgradeV1ToV2", this); 3 -> step("upgradeV2ToV3", this); 4 -> step("createV4PkTablesAndIndexes", this) }
                version = v; setTransactionSuccessful(); endTransaction(); close()
            }
        }
        val seed = seedStatements(f)
        val opened = File(dir, "open_v$v.sqlite")
        f.copyTo(opened)
        SqliteBiohackStore(ctx, opened.name).use { it.listStack() }
        result.put("fromV$v", JSONObject().put("seedVersion", v).put("seed", seed).put("expected", dump(opened)))
        prev = f
    }
    val root = JSONObject().put("generator", "R6-01b-4b Kotlin/JVM SqliteBiohackStore.OpenHelper (onCreate/onUpgrade/onOpen) on SQLite")
        .put("zone", "UTC").put("dbVersion", 5).put("cases", result)
    out.writeText(root.toString() + "\n")
}

// ── Food cut + prefs + Android-shaped .noopbak ─────────────────────────────────────────────────────────────

val FOOD_DDL = listOf(
    "CREATE TABLE \"foodLogEntry\" (\"id\" TEXT NOT NULL PRIMARY KEY, \"loggedAt\" INTEGER NOT NULL, \"day\" TEXT NOT NULL, \"meal\" TEXT, " +
        "\"foodId\" TEXT, \"name\" TEXT NOT NULL, \"brand\" TEXT, \"grams\" DOUBLE, \"portionLabel\" TEXT, \"per100g\" TEXT, \"totals\" TEXT NOT NULL, " +
        "\"origin\" TEXT NOT NULL, \"recipeId\" TEXT, \"healthId\" TEXT, \"createdAt\" INTEGER NOT NULL, \"updatedAt\" INTEGER NOT NULL, \"estimatedKeys\" TEXT, \"photoId\" TEXT)",
)

fun sqlLit(s: String?) = if (s == null) "NULL" else "'" + s.replace("'", "''") + "'"

fun foodCase(g: Gen, name: String, dir: File, foodIds: List<String>, coreIds: List<String>, extraJournalOnly: Boolean): Pair<JSONObject, Pair<File, File>> {
    val jDir = File(dir, name).apply { mkdirs() }
    val ctx = Context(jDir)
    val store = SqliteBiohackStore(ctx)
    val prefixes = listOf(DoseSourceKind.FOOD_LOG_MEASURED, DoseSourceKind.FOOD_LOG_ESTIMATED)
    for ((k, fid) in foodIds.withIndex()) {
        store.upsertFoodDerivedDose(DoseEvent(id = "fd-$name-$k", compoundId = "caffeine", compoundName = "Coffee / espresso", doseMg = 60.0 + k,
            takenAtEpochSec = 1_750_000_000L + k * 600, halfLifeHours = 5.5, sourceKind = prefixes[k % 2], externalRefId = "food:$fid:${k % 3}", utcOffsetSeconds = 0))
    }
    if (extraJournalOnly) {
        // Not food-cut members: a manual dose, and a FOOD_LOG dose whose ref is not food:.
        store.logDose(DoseEvent(id = "m-$name", compoundId = "caffeine", compoundName = "Caffeine", doseMg = 100.0, takenAtEpochSec = 1_750_100_000L, halfLifeHours = 5.5, utcOffsetSeconds = 0))
        store.upsertFoodDerivedDose(DoseEvent(id = "x-$name", compoundId = "caffeine", compoundName = "Tea", doseMg = 30.0, takenAtEpochSec = 1_750_200_000L,
            halfLifeHours = 5.5, sourceKind = DoseSourceKind.FOOD_LOG_MEASURED, externalRefId = "healthkit:abc/def", utcOffsetSeconds = 0))
    }
    val journal = File(jDir, "journal.sqlite")
    check(store.snapshotTo(journal))
    store.close()
    val payloads = JSONArray()
    SQLiteDatabase.openDatabase(journal.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT payload FROM dose_logs ORDER BY id", null).use { c -> while (c.moveToNext()) payloads.put(c.getString(0)) }
    }
    val inserts = JSONArray()
    for ((k, id) in coreIds.withIndex()) {
        val grams = when (k % 7) { 0 -> "12.5"; 1 -> "0.1"; 2 -> "123456789.123"; 3 -> "1e-7"; 4 -> "100"; 5 -> "NULL"; else -> (0.1 + 0.2).toString() }
        inserts.put("INSERT INTO foodLogEntry VALUES (${sqlLit(id)}, ${1_750_000_000L + k}, '2025-06-1${k % 10}', ${if (k % 2 == 0) "'breakfast'" else "NULL"}, " +
            "${sqlLit("usda/" + k)}, ${sqlLit(g.str())}, NULL, $grams, ${sqlLit("1 cup / 240 mL")}, ${sqlLit("{\"caffeine_mg\":40,\"url\":\"https://x.example/a/b\"}")}, " +
            "${if (k % 3 == 0) "12.25" else sqlLit("{\"kcal\":2}")}, 'manual', NULL, NULL, ${1_750_000_000L + k}, ${1_750_000_100L + k}, ${if (k % 2 == 1) "'[\"caffeine_mg\"]'" else "NULL"}, NULL)")
    }
    val core = File(jDir, "core.sqlite")
    SQLiteDatabase.openOrCreateDatabase(core, null).apply {
        FOOD_DDL.forEach(::execSQL)
        execSQL("CREATE TABLE other (x)")
        for (i in 0 until inserts.length()) execSQL(inserts.getString(i))
        close()
    }
    val cut = CoreBackupFoodCut.journalFoodCut(core, journal)
    val case = JSONObject().put("name", name).put("journalPayloads", payloads).put("coreSql", JSONArray(FOOD_DDL).put("CREATE TABLE other (x)"))
        .put("coreInserts", inserts).put("foodCutSha256", cut ?: JSONObject.NULL)
    return case to (core to journal)
}

fun foodAndArchive(out: File, archiveOut: File, tmp: File) {
    val g = Gen(0x60075E + 2)
    val dir = File(tmp, "food").apply { mkdirs() }
    val cases = JSONArray()
    val ids1 = listOf("f/1", "f-2", "日本", "Z", "a", "f:colon", "😀x")
    val (c1, files1) = foodCase(g, "mixed", dir, ids1, ids1 + listOf("not-referenced"), true)
    cases.put(c1)
    cases.put(foodCase(g, "missingInCore", dir, listOf("gone", "kept"), listOf("kept"), false).first)
    cases.put(foodCase(g, "noFoodDoses", dir, emptyList(), listOf("a"), true).first)
    cases.put(foodCase(g, "duplicateRefs", dir, listOf("dup", "dup", "dup", "B", "b"), listOf("dup", "B", "b"), false).first)
    val (c5, _) = foodCase(g, "otherSave", dir, ids1, ids1.map { it }, false)
    cases.put(c5)

    // GooseBackupPrefsCodec vectors.
    val prefs = JSONArray()
    val keys = GooseBackupPrefsCodec.WHITELIST.keys.toList()
    val pr = Random(0x60075E + 3)
    for (k in 0 until 12) {
        val m = LinkedHashMap<String, Any?>()
        for (key in keys.shuffled(pr)) when (pr.nextInt(4)) { 0 -> m[key] = true; 1 -> m[key] = false; 2 -> m[key] = "yes"; else -> {} }
        if (k % 4 == 0) m["noop.macAddress"] = "AA:BB"
        val enc = GooseBackupPrefsCodec.encode(m)
        prefs.put(JSONObject().put("input", JSONObject(m.filterValues { it != null })).put("encoded", enc ?: JSONObject.NULL))
    }
    val decodes = JSONArray()
    for (s in listOf("{\"noop.illnessWatch\":true,\"noop.cycleTracking\":\"true\",\"x\":1}", "not json", "{}", "{\"goose.structuredExperimentsEnabled\":false,\"noop.batteryAlerts\":null}")) {
        decodes.put(JSONObject().put("json", s).put("decoded", JSONObject(GooseBackupPrefsCodec.decode(s))))
    }

    // Android-shaped .noopbak: core + journal snapshot + goose_prefs.json (codec + digests) + manifest + link ledger sidecar.
    val (core, journal) = files1
    val journalDigest = sha(journal.readBytes())
    val foodCut = CoreBackupFoodCut.journalFoodCut(core, journal)
    val metadata = JSONObject(GooseBackupPrefsCodec.encode(mapOf("noop.illnessWatch" to true, "noop.cycleTracking" to false)) ?: "{}")
    metadata.put("gooseDoseJournalSha256", journalDigest)
    foodCut?.let { metadata.put("gooseJournalFoodSha256", it) }
    val ledger = File(dir, "noop_link_ledger.db")
    SQLiteDatabase.openOrCreateDatabase(ledger, null).apply { execSQL("CREATE TABLE link_events (id INTEGER PRIMARY KEY, payload TEXT)"); execSQL("INSERT INTO link_events VALUES (1, 'synthetic')"); close() }
    val manifest = JSONObject().put("appVersion", "0.0.0-synthetic").put("appBuild", "1").put("platform", "android").put("schemaVersion", 1)
        .put("exportedAtMs", 1_750_000_000_000L).put("gooseDoseJournalSha256", journalDigest)
    ZipOutputStream(archiveOut.outputStream()).use { zip ->
        fun add(name: String, bytes: ByteArray) { zip.putNextEntry(ZipEntry(name).apply { time = 1_750_000_000_000L }); zip.write(bytes); zip.closeEntry() }
        add("noop-backup.sqlite", core.readBytes())
        add("settings.json", "{}".toByteArray())
        add("goose_biohack.sqlite", journal.readBytes())
        add("goose_prefs.json", metadata.toString().toByteArray())
        add("noop_link_ledger.db", ledger.readBytes())
        add("manifest.json", manifest.toString().toByteArray())
    }
    val archive = JSONObject().put("file", archiveOut.name).put("sha256", sha(archiveOut.readBytes()))
        .put("gooseDoseJournalSha256", journalDigest).put("gooseJournalFoodSha256", foodCut ?: JSONObject.NULL)
        .put("goosePrefsJson", metadata.toString()).put("linkLedgerSha256", sha(ledger.readBytes())).put("coreSha256", sha(core.readBytes()))
    val root = JSONObject().put("generator", "R6-01b-4b Kotlin/JVM CoreBackup.journalFoodCut + GooseBackupPrefsCodec (Android org.json, SQLite, CursorWindow %g)")
        .put("cases", cases).put("prefsEncode", prefs).put("prefsDecode", decodes).put("archive", archive)
    out.writeText(root.toString() + "\n")
}

fun main(args: Array<String>) {
    val out = File(args[0]); val tmp = File(args[1])
    out.mkdirs(); tmp.mkdirs()
    schema(File(out, "schema_golden_v1_v5.json"), tmp)
    foodAndArchive(File(out, "food_cut_golden.json"), File(out, "android_synthetic_noopbak.zip"), tmp)
    vaults(File(out, "vault_golden_1000.json"), tmp)
}
