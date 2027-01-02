package android.database.sqlite;
import android.database.Cursor;
import java.util.*;
/** Materialised rows; values are taken with JDBC getString (sqlite3_column_text), like Android's CursorWindow text reads. */
final class SQLiteCursor implements Cursor {
    final String[] names; final List<Object[]> rows = new ArrayList<>(); final List<String[]> texts = new ArrayList<>(); int pos = -1;
    SQLiteCursor(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount(); names = new String[n];
        for (int i = 0; i < n; i++) names[i] = md.getColumnLabel(i + 1);
        while (rs.next()) { Object[] r = new Object[n]; String[] t = new String[n];
            for (int i = 0; i < n; i++) { r[i] = rs.getObject(i + 1); t[i] = (r[i] instanceof Double || r[i] instanceof Float) ? cg(((Number) r[i]).doubleValue()) : rs.getString(i + 1); }
            rows.add(r); texts.add(t); }
        rs.close();
    }
    /** Android CursorWindow nativeGetString formats a FLOAT slot with C snprintf("%g") (6 significant digits). */
    static String cg(double v) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return v > 0 ? "inf" : "-inf";
        if (v == 0) return (Double.doubleToRawLongBits(v) < 0) ? "-0" : "0";
        java.math.BigDecimal bd = new java.math.BigDecimal(v).round(new java.math.MathContext(6, java.math.RoundingMode.HALF_EVEN));
        int x = bd.precision() - bd.scale() - 1;
        String sign = bd.signum() < 0 ? "-" : ""; bd = bd.abs();
        if (x < -4 || x >= 6) {
            String digits = bd.unscaledValue().toString().replaceAll("0+$", ""); if (digits.isEmpty()) digits = "0";
            String m = digits.substring(0, 1) + (digits.length() > 1 ? "." + digits.substring(1) : "");
            return sign + m + "e" + (x < 0 ? "-" : "+") + (Math.abs(x) < 10 ? "0" : "") + Math.abs(x);
        }
        String plain = bd.setScale(Math.max(0, 5 - x), java.math.RoundingMode.HALF_EVEN).toPlainString();
        if (plain.contains(".")) plain = plain.replaceAll("0+$", "").replaceAll("\\.$", "");
        return sign + plain;
    }
    public boolean moveToNext() { if (pos + 1 >= rows.size()) { pos = rows.size(); return false; } pos++; return true; }
    public boolean moveToFirst() { pos = 0; return !rows.isEmpty(); }
    public int getCount() { return rows.size(); }
    public String getString(int i) { return texts.get(pos)[i]; }
    public long getLong(int i) { Object v = rows.get(pos)[i]; if (v == null) return 0; if (v instanceof Number) return ((Number) v).longValue(); return Long.parseLong(v.toString()); }
    public int getInt(int i) { return (int) getLong(i); }
    public double getDouble(int i) { Object v = rows.get(pos)[i]; if (v == null) return 0; if (v instanceof Number) return ((Number) v).doubleValue(); return Double.parseDouble(v.toString()); }
    public boolean isNull(int i) { return rows.get(pos)[i] == null; }
    public String[] getColumnNames() { return names.clone(); }
    public int getColumnIndex(String name) { for (int i = 0; i < names.length; i++) if (names[i].equalsIgnoreCase(name)) return i; return -1; }
    public int getColumnIndexOrThrow(String name) { int i = getColumnIndex(name); if (i < 0) throw new IllegalArgumentException("column '" + name + "' does not exist"); return i; }
    public int getColumnCount() { return names.length; }
    public int getType(int i) { Object v = rows.get(pos)[i]; if (v == null) return 0; if (v instanceof Integer || v instanceof Long) return 1; if (v instanceof Double || v instanceof Float) return 2; if (v instanceof byte[]) return 4; return 3; }
    public void close() {}
}
