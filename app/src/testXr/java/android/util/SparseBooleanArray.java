package android.util;

import java.util.TreeMap;

/** Local JVM tests only: a working stand-in for the stub in android.jar, which TsExtractor needs. */
public class SparseBooleanArray implements Cloneable {
    private TreeMap<Integer, Boolean> map = new TreeMap<>();

    public SparseBooleanArray() {}
    public SparseBooleanArray(int initialCapacity) {}

    public boolean get(int key) { return get(key, false); }
    public boolean get(int key, boolean other) { return map.containsKey(key) ? map.get(key) : other; }
    public void put(int key, boolean value) { map.put(key, value); }
    public void append(int key, boolean value) { map.put(key, value); }
    public void delete(int key) { map.remove(key); }
    public int size() { return map.size(); }
    public int keyAt(int index) { return (Integer) map.keySet().toArray()[index]; }
    public boolean valueAt(int index) { return map.get(keyAt(index)); }
    public void removeAt(int index) { map.remove(keyAt(index)); }
    public void clear() { map.clear(); }
    public int indexOfKey(int key) { return map.containsKey(key) ? map.headMap(key).size() : ~map.headMap(key).size(); }

    @Override public SparseBooleanArray clone() {
        SparseBooleanArray copy = new SparseBooleanArray();
        copy.map = new TreeMap<>(map);
        return copy;
    }
}
