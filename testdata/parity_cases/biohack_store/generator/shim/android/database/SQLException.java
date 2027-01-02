package android.database;
public class SQLException extends RuntimeException { public SQLException(String m) { super(m); } public SQLException(String m, Throwable t) { super(m, t); } }
