package android.util;

import java.util.TreeMap;

/** Local JVM tests only: a working stand-in for the stub in android.jar, which TsExtractor needs. */
public class SparseIntArray implements Cloneable {
    private TreeMap<Integer, Integer> map = new TreeMap<>();

    public SparseIntArray() {}
    public SparseIntArray(int initialCapacity) {}

    public int get(int key) { return get(key, 0); }
    public int get(int key, int other) { return map.containsKey(key) ? map.get(key) : other; }
    public void put(int key, int value) { map.put(key, value); }
    public void append(int key, int value) { map.put(key, value); }
    public void delete(int key) { map.remove(key); }
    public int size() { return map.size(); }
    public int keyAt(int index) { return (Integer) map.keySet().toArray()[index]; }
    public int valueAt(int index) { return map.get(keyAt(index)); }
    public void removeAt(int index) { map.remove(keyAt(index)); }
    public void clear() { map.clear(); }
    public int indexOfKey(int key) { return map.containsKey(key) ? map.headMap(key).size() : ~map.headMap(key).size(); }

    @Override public SparseIntArray clone() {
        SparseIntArray copy = new SparseIntArray();
        copy.map = new TreeMap<>(map);
        return copy;
    }
}
