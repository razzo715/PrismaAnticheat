package dev.prisma.ac.math;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Fixed-size sliding window. When it is full, the oldest element is evicted.
 * Not thread-safe: each instance lives inside a single PlayerData and is touched
 * only by that player's Netty thread (PacketEvents guarantees per-channel ordering).
 */
public final class EvictingList<T> implements Iterable<T> {

    private final ArrayDeque<T> deque;
    private final int maxSize;

    public EvictingList(int maxSize) {
        this.maxSize = maxSize;
        this.deque = new ArrayDeque<>(maxSize);
    }

    public void add(T element) {
        if (deque.size() >= maxSize) {
            deque.pollFirst();
        }
        deque.addLast(element);
    }

    public int size() {
        return deque.size();
    }

    public boolean isFull() {
        return deque.size() >= maxSize;
    }

    public void clear() {
        deque.clear();
    }

    public List<T> asList() {
        return new ArrayList<>(deque);
    }

    @Override
    public Iterator<T> iterator() {
        return deque.iterator();
    }
}
