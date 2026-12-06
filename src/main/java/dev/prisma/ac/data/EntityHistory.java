package dev.prisma.ac.data;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The players' hitboxes, tick by tick, for the last second and a half.
 *
 * Used for lag compensation in the combat checks. The client
 * hits the target where it SAW IT, i.e. where the server put it one
 * ping ago, and on top of that interpolated between two positions (the client slides
 * entities over 3 ticks instead of teleporting them). Comparing the view with
 * the CURRENT hitbox would accuse anyone hitting a running target.
 *
 * MAIN THREAD ONLY: written in the per-tick task and read in the damage
 * events, both on the main thread. No synchronization needed.
 */
public final class EntityHistory {

    private static final long KEEP_MS = 1500L;
    private static final int MAX_SAMPLES = 32;

    /** entity id -> samples {time, minX, minY, minZ, maxX, maxY, maxZ}. */
    private final Map<Integer, Deque<double[]>> samples = new HashMap<>();
    private int ticks;

    public void record(int entityId, double minX, double minY, double minZ,
                       double maxX, double maxY, double maxZ) {
        long now = dev.prisma.ac.util.Clock.millis();
        Deque<double[]> list = samples.computeIfAbsent(entityId, k -> new ArrayDeque<>());
        list.addLast(new double[]{now, minX, minY, minZ, maxX, maxY, maxZ});
        while (list.size() > MAX_SAMPLES) {
            list.removeFirst();
        }
    }

    /** To be called once per tick after the records: drops whoever is no longer there. */
    public void endTick() {
        if (++ticks % 100 != 0) {
            return;
        }
        long cutoff = dev.prisma.ac.util.Clock.millis() - 5000L;
        Iterator<Map.Entry<Integer, Deque<double[]>>> it = samples.entrySet().iterator();
        while (it.hasNext()) {
            Deque<double[]> list = it.next().getValue();
            if (list.isEmpty() || list.peekLast()[0] < cutoff) {
                it.remove();
            }
        }
    }

    /**
     * The hitboxes in which the client MAY have seen the entity in the last
     * {@code windowMs}: every sample, and the union of every consecutive pair
     * (the client's interpolation passes through all the points in between).
     *
     * @return boxes {minX, minY, minZ, maxX, maxY, maxZ}; empty if the entity
     *         is not tracked.
     */
    public List<double[]> boxesWithin(int entityId, long windowMs) {
        Deque<double[]> list = samples.get(entityId);
        List<double[]> out = new ArrayList<>();
        if (list == null || list.isEmpty()) {
            return out;
        }
        long cutoff = dev.prisma.ac.util.Clock.millis() - Math.min(windowMs, KEEP_MS);
        double[] previous = null;
        for (double[] s : list) {
            if (s[0] < cutoff) {
                previous = s;
                continue;
            }
            out.add(new double[]{s[1], s[2], s[3], s[4], s[5], s[6]});
            if (previous != null) {
                out.add(new double[]{
                        Math.min(previous[1], s[1]), Math.min(previous[2], s[2]), Math.min(previous[3], s[3]),
                        Math.max(previous[4], s[4]), Math.max(previous[5], s[5]), Math.max(previous[6], s[6])});
            }
            previous = s;
        }
        return out;
    }

    /**
     * v9: the hitboxes the client may have SEEN, for server samples
     * taken between {@code fromMs} and {@code toMs}: every sample in the window, and
     * the union of every consecutive pair touching it (the client's
     * interpolation passes through the points in between). Unlike
     * {@link #boxesWithin} it does not reach up to NOW: the client cannot have
     * seen positions the server had not sent it yet.
     */
    public List<double[]> boxesBetween(int entityId, long fromMs, long toMs) {
        Deque<double[]> list = samples.get(entityId);
        List<double[]> out = new ArrayList<>();
        if (list == null || list.isEmpty()) {
            return out;
        }
        double[] previous = null;
        for (double[] s : list) {
            boolean in = s[0] >= fromMs && s[0] <= toMs;
            boolean prevIn = previous != null && previous[0] >= fromMs && previous[0] <= toMs;
            boolean straddles = previous != null && previous[0] < fromMs && s[0] > toMs;
            if (in) {
                out.add(new double[]{s[1], s[2], s[3], s[4], s[5], s[6]});
            }
            if (previous != null && (in || prevIn || straddles)) {
                out.add(new double[]{
                        Math.min(previous[1], s[1]), Math.min(previous[2], s[2]), Math.min(previous[3], s[3]),
                        Math.max(previous[4], s[4]), Math.max(previous[5], s[5]), Math.max(previous[6], s[6])});
            }
            previous = s;
        }
        // Window entirely after the last sample: the last one applies.
        if (out.isEmpty() && previous != null && previous[0] < fromMs) {
            out.add(new double[]{previous[1], previous[2], previous[3], previous[4], previous[5], previous[6]});
        }
        return out;
    }

    /** v9: the raw samples {time, box} of the entity, oldest first. */
    public List<double[]> samples(int entityId) {
        Deque<double[]> list = samples.get(entityId);
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }
}
