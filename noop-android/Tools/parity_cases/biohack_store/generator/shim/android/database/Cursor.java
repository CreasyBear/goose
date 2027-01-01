package android.database;
public interface Cursor extends java.io.Closeable {
    int FIELD_TYPE_NULL = 0, FIELD_TYPE_INTEGER = 1, FIELD_TYPE_FLOAT = 2, FIELD_TYPE_STRING = 3, FIELD_TYPE_BLOB = 4;
    boolean moveToNext(); boolean moveToFirst(); int getCount(); String getString(int i); long getLong(int i);
    int getInt(int i); double getDouble(int i); boolean isNull(int i); String[] getColumnNames();
    int getColumnIndexOrThrow(String name); int getColumnIndex(String name); int getColumnCount(); int getType(int i);
    void close();
}
