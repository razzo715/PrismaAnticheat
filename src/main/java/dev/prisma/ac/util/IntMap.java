package dev.prisma.ac.util;

import java.util.function.Consumer;

/**
 * 0.12.1 (performance): int -> object map without Integer. Open addressing with linear probing; deletion
 * shifts back the entries that follow (no tombstones, the map does not get dirty over time). Values
 * cannot be null. Not thread-safe: the anti-ESP uses it only from the main thread.
 *
 * <p>Why: in the load test with 50 bots, a third of the anti-ESP time was HashMap&lt;Integer, ...&gt;
 * (a new Integer for every id above 127, plus maps for every player and every target).
 */
public final class IntMap<V> {

    private int[] keys;
    private Object[] values;
    private int size;

    public IntMap() {
        this(16);
    }

    public IntMap(int expected) {
        int cap = 16;
        while (cap * 3 < expected * 4) {
            cap <<= 1;
        }
        keys = new int[cap];
        values = new Object[cap];
    }

    private static int slot(int key, int mask) {
        int h = key * 0x9E3779B9;
        return (h ^ (h >>> 16)) & mask;
    }

    @SuppressWarnings("unchecked")
    public V get(int key) {
        int mask = keys.length - 1;
        int i = slot(key, mask);
        Object v;
        while ((v = values[i]) != null) {
            if (keys[i] == key) {
                return (V) v;
            }
            i = (i + 1) & mask;
        }
        return null;
    }

    /** @return the previous value, or null */
    @SuppressWarnings("unchecked")
    public V put(int key, V value) {
        if (value == null) {
            throw new NullPointerException(dev.prisma.ac.gui.Lang.t("IntMap: valore null", "IntMap: null value"));
        }
        if ((size + 1) * 4 > keys.length * 3) {
            grow();
        }
        int mask = keys.length - 1;
        int i = slot(key, mask);
        Object v;
        while ((v = values[i]) != null) {
            if (keys[i] == key) {
                values[i] = value;
                return (V) v;
            }
            i = (i + 1) & mask;
        }
        keys[i] = key;
        values[i] = value;
        size++;
        return null;
    }

    /** @return the removed value, or null */
    @SuppressWarnings("unchecked")
    public V remove(int key) {
        int mask = keys.length - 1;
        int i = slot(key, mask);
        Object v;
        while ((v = values[i]) != null) {
            if (keys[i] == key) {
                deleteAt(i);
                return (V) v;
            }
            i = (i + 1) & mask;
        }
        return null;
    }

    /** Removes the entry at {@code hole} and moves back the ones that followed it in the same chain. */
    private void deleteAt(int hole) {
        int mask = keys.length - 1;
        values[hole] = null;
        size--;
        int j = hole;
        while (true) {
            j = (j + 1) & mask;
            if (values[j] == null) {
                return;
            }
            int home = slot(keys[j], mask);
            // stays where it is if its home lies (wrapping around) between the hole and it
            boolean stays = hole <= j ? (hole < home && home <= j) : (hole < home || home <= j);
            if (!stays) {
                keys[hole] = keys[j];
                values[hole] = values[j];
                values[j] = null;
                hole = j;
            }
        }
    }

    private void grow() {
        int[] oldKeys = keys;
        Object[] oldValues = values;
        keys = new int[oldKeys.length << 1];
        values = new Object[oldKeys.length << 1];
        size = 0;
        int mask = keys.length - 1;
        for (int k = 0; k < oldKeys.length; k++) {
            if (oldValues[k] != null) {
                int i = slot(oldKeys[k], mask);
                while (values[i] != null) {
                    i = (i + 1) & mask;
                }
                keys[i] = oldKeys[k];
                values[i] = oldValues[k];
                size++;
            }
        }
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public void clear() {
        java.util.Arrays.fill(values, null);
        size = 0;
    }

    /** Every value. The visitor may change the value's fields, not the map. */
    @SuppressWarnings("unchecked")
    public void forEachValue(Consumer<V> visitor) {
        Object[] vs = values;
        for (Object v : vs) {
            if (v != null) {
                visitor.accept((V) v);
            }
        }
    }

    /** The keys present right now (a copy: they can be removed while iterating). */
    public int[] keySnapshot() {
        int[] out = new int[size];
        int n = 0;
        for (int i = 0; i < keys.length; i++) {
            if (values[i] != null) {
                out[n++] = keys[i];
            }
        }
        return out;
    }
}
