package android.content;
import java.util.*;
public final class ContentValues {
    public final LinkedHashMap<String, Object> map = new LinkedHashMap<>();
    public ContentValues() {}
    public ContentValues(int size) {}
    public void put(String k, String v) { map.put(k, v); }
    public void put(String k, Long v) { map.put(k, v); }
    public void put(String k, Integer v) { map.put(k, v); }
    public void put(String k, Double v) { map.put(k, v); }
    public void put(String k, Float v) { map.put(k, v); }
    public void put(String k, Boolean v) { map.put(k, v == null ? null : (v ? 1L : 0L)); }
    public void putNull(String k) { map.put(k, null); }
    public Set<Map.Entry<String, Object>> valueSet() { return map.entrySet(); }
    public int size() { return map.size(); }
}
