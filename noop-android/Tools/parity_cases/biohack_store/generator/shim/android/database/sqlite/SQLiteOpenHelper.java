package android.database.sqlite;
import android.content.Context;
/** Generator-only shim of SQLiteOpenHelper.getDatabaseLocked: configure, version check, create/upgrade in one transaction, open. */
public abstract class SQLiteOpenHelper implements AutoCloseable {
    private final Context context; private final String name; private final int version; private SQLiteDatabase db;
    public SQLiteOpenHelper(Context context, String name, SQLiteDatabase.CursorFactory f, int version) { this.context = context; this.name = name; this.version = version; }
    public synchronized SQLiteDatabase getWritableDatabase() {
        if (db != null) return db;
        SQLiteDatabase d = new SQLiteDatabase(context.getDatabasePath(name).getPath(), false);
        onConfigure(d);
        int v = d.getVersion();
        if (v != version) {
            if (v > version) throw new SQLiteException("Can't downgrade database from version " + v + " to " + version);
            d.beginTransaction();
            try { if (v == 0) onCreate(d); else onUpgrade(d, v, version); d.setVersion(version); d.setTransactionSuccessful(); } finally { d.endTransaction(); }
        }
        onOpen(d);
        db = d; return d;
    }
    public SQLiteDatabase getReadableDatabase() { return getWritableDatabase(); }
    public void onConfigure(SQLiteDatabase db) {}
    public abstract void onCreate(SQLiteDatabase db);
    public abstract void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion);
    public void onOpen(SQLiteDatabase db) {}
    public synchronized void close() { if (db != null) { db.close(); db = null; } }
}
