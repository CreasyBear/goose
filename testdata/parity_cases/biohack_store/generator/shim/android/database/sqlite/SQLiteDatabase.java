package android.database.sqlite;
import android.content.ContentValues;
import android.database.Cursor;
import java.sql.*;
import java.util.*;
/** Generator-only shim: the android.database.sqlite.SQLiteDatabase calls BiohackStore.kt makes, on xerial sqlite-jdbc. */
public final class SQLiteDatabase implements java.io.Closeable {
    public interface CursorFactory {}
    public static final int OPEN_READONLY = 1, OPEN_READWRITE = 0, CREATE_IF_NECESSARY = 0x10000000;
    public static final int CONFLICT_NONE = 0, CONFLICT_ROLLBACK = 1, CONFLICT_ABORT = 2, CONFLICT_FAIL = 3, CONFLICT_IGNORE = 4, CONFLICT_REPLACE = 5;
    private static final String[] VERBS = {"", " OR ROLLBACK", " OR ABORT", " OR FAIL", " OR IGNORE", " OR REPLACE"};
    final Connection conn; final boolean readOnly; private int depth = 0; private boolean failed = false; private final ArrayDeque<Boolean> ok = new ArrayDeque<>();
    SQLiteDatabase(String path, boolean readOnly) {
        try {
            org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig(); cfg.setReadOnly(readOnly);
            conn = cfg.createConnection("jdbc:sqlite:" + path); this.readOnly = readOnly;
        } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); }
    }
    public static SQLiteDatabase openDatabase(String path, CursorFactory f, int flags) { return new SQLiteDatabase(path, (flags & OPEN_READONLY) != 0); }
    public static SQLiteDatabase openOrCreateDatabase(java.io.File f, CursorFactory c) { return new SQLiteDatabase(f.getPath(), false); }
    public boolean isReadOnly() { return readOnly; }
    public boolean isOpen() { try { return !conn.isClosed(); } catch (java.sql.SQLException e) { return false; } }
    public void close() { try { conn.close(); } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); } }
    private static void bind(PreparedStatement st, Object[] args) throws java.sql.SQLException { if (args != null) for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]); }
    public void execSQL(String sql) { execSQL(sql, null); }
    public void execSQL(String sql, Object[] args) {
        try (PreparedStatement st = conn.prepareStatement(sql)) { bind(st, args); st.execute(); } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); }
    }
    public Cursor rawQuery(String sql, String[] args) {
        try { PreparedStatement st = conn.prepareStatement(sql); bind(st, args); boolean has = st.execute();
            Cursor c = has ? new SQLiteCursor(st.getResultSet()) : new SQLiteCursor(conn.createStatement().executeQuery("SELECT 1 WHERE 0"));
            st.close(); return c; } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); }
    }
    private long changes() throws java.sql.SQLException { try (Statement s = conn.createStatement(); ResultSet r = s.executeQuery("SELECT changes()")) { r.next(); return r.getLong(1); } }
    private long lastRowId() throws java.sql.SQLException { try (Statement s = conn.createStatement(); ResultSet r = s.executeQuery("SELECT last_insert_rowid()")) { r.next(); return r.getLong(1); } }
    private long insert(String table, ContentValues v, int conflict, boolean orThrow) {
        List<String> keys = new ArrayList<>(v.map.keySet());
        StringBuilder sb = new StringBuilder("INSERT").append(VERBS[conflict]).append(" INTO ").append(table).append(" (").append(String.join(",", keys)).append(") VALUES (");
        for (int i = 0; i < keys.size(); i++) sb.append(i == 0 ? "?" : ",?");
        sb.append(")");
        try (PreparedStatement st = conn.prepareStatement(sb.toString())) { bind(st, v.map.values().toArray()); st.executeUpdate();
            return changes() > 0 ? lastRowId() : -1; } catch (java.sql.SQLException e) { if (orThrow) throw new SQLiteException(e.getMessage(), e); return -1; }
    }
    public long insertWithOnConflict(String table, String nullHack, ContentValues v, int conflict) { return insert(table, v, conflict, false); }
    public long insert(String table, String nullHack, ContentValues v) { return insert(table, v, CONFLICT_NONE, false); }
    public long insertOrThrow(String table, String nullHack, ContentValues v) { return insert(table, v, CONFLICT_NONE, true); }
    public long replace(String table, String nullHack, ContentValues v) { return insert(table, v, CONFLICT_REPLACE, false); }
    public long replaceOrThrow(String table, String nullHack, ContentValues v) { return insert(table, v, CONFLICT_REPLACE, true); }
    public int update(String table, ContentValues v, String where, String[] args) { return updateWithOnConflict(table, v, where, args, CONFLICT_NONE); }
    public int updateWithOnConflict(String table, ContentValues v, String where, String[] args, int conflict) {
        List<String> keys = new ArrayList<>(v.map.keySet()); StringBuilder sb = new StringBuilder("UPDATE").append(VERBS[conflict]).append(' ').append(table).append(" SET ");
        for (int i = 0; i < keys.size(); i++) sb.append(i == 0 ? "" : ",").append(keys.get(i)).append("=?");
        if (where != null) sb.append(" WHERE ").append(where);
        List<Object> all = new ArrayList<>(v.map.values()); if (args != null) all.addAll(Arrays.asList(args));
        try (PreparedStatement st = conn.prepareStatement(sb.toString())) { bind(st, all.toArray()); return st.executeUpdate(); } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); }
    }
    public int delete(String table, String where, String[] args) {
        String sql = "DELETE FROM " + table + (where != null ? " WHERE " + where : "");
        try (PreparedStatement st = conn.prepareStatement(sql)) { bind(st, args); return st.executeUpdate(); } catch (java.sql.SQLException e) { throw new SQLiteException(e.getMessage(), e); }
    }
    public void beginTransaction() { if (depth++ == 0) { failed = false; execSQL("BEGIN EXCLUSIVE"); } else execSQL("SAVEPOINT s" + depth); ok.push(false); }
    public void setTransactionSuccessful() { ok.pop(); ok.push(true); }
    public void endTransaction() { boolean good = ok.pop(); if (!good) failed = true;
        if (--depth == 0) execSQL(failed ? "ROLLBACK" : "COMMIT"); else execSQL("RELEASE s" + (depth + 1)); }
    public boolean inTransaction() { return depth > 0; }
    public int getVersion() { Cursor c = rawQuery("PRAGMA user_version", null); c.moveToFirst(); return (int) c.getLong(0); }
    public void setVersion(int v) { execSQL("PRAGMA user_version = " + v); }
    public void setForeignKeyConstraintsEnabled(boolean on) { execSQL("PRAGMA foreign_keys = " + (on ? "ON" : "OFF")); }
    public boolean isDatabaseIntegrityOk() { Cursor c = rawQuery("PRAGMA integrity_check", null); c.moveToFirst(); return "ok".equalsIgnoreCase(c.getString(0)); }
    public String getPath() { try { return conn.getMetaData().getURL(); } catch (java.sql.SQLException e) { return null; } }
}
