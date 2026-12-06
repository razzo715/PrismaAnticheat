package dev.prisma.ac.log;

import java.util.ArrayList;
import java.util.List;

/**
 * The last seconds of a player, always in memory: one row for each
 * movement packet (position, view, ground state, clicks and hits of
 * that tick) plus the events (flags, hits, server pushes,
 * teleports, blocks). When a ban starts it is snapshotted and written to a
 * file: it is the evidence to show whoever appeals.
 *
 * <h3>Memory</h3>
 * Primitive ring arrays, no objects per tick: 60 seconds is about
 * 1200 rows of ~50 bytes, 60 KB per player. Events are rare and are
 * strings (512 at most).
 *
 * <h3>Thread</h3>
 * The player's Netty thread writes (and the main thread for blocks and
 * flags), the main thread reads when it takes the snapshot: everything under the
 * object's lock, which is never contended except at the instant of the snapshot.
 */
public final class ReplayBuffer {

    /** Seconds kept for players who join from now on (config replay.seconds). */
    public static volatile int seconds = 60;

    private static final int EVENTS = 512;

    private final int capacity;
    private final long[] time;
    private final double[] x;
    private final double[] y;
    private final double[] z;
    private final float[] yaw;
    private final float[] pitch;
    private final float[] offset;
    private final int[] clientTick;
    private final byte[] state;
    private final byte[] swings;
    private final byte[] attacks;
    private int head;
    private int size;

    private final long[] eventTime = new long[EVENTS];
    private final String[] eventText = new String[EVENTS];
    private int eventHead;
    private int eventSize;

    /** Clicks and hits that arrived after the last row: they end up in the next one. */
    private int pendingSwings;
    private int pendingAttacks;

    public static final byte GROUND = 1;
    public static final byte SPRINT = 2;
    public static final byte SNEAK = 4;
    public static final byte USING = 8;
    public static final byte VEHICLE = 16;

    public ReplayBuffer() {
        this(Math.max(5, seconds) * 20 + 40);
    }

    public ReplayBuffer(int capacity) {
        this.capacity = Math.max(20, capacity);
        this.time = new long[this.capacity];
        this.x = new double[this.capacity];
        this.y = new double[this.capacity];
        this.z = new double[this.capacity];
        this.yaw = new float[this.capacity];
        this.pitch = new float[this.capacity];
        this.offset = new float[this.capacity];
        this.clientTick = new int[this.capacity];
        this.state = new byte[this.capacity];
        this.swings = new byte[this.capacity];
        this.attacks = new byte[this.capacity];
    }

    /** One row: one movement packet. {@code offset} NaN = the engine did not judge. */
    public synchronized void tick(long t, double px, double py, double pz, float yw, float pt,
                                  byte flags, float predictionOffset, int tick) {
        int i = head;
        time[i] = t;
        x[i] = px;
        y[i] = py;
        z[i] = pz;
        yaw[i] = yw;
        pitch[i] = pt;
        state[i] = flags;
        offset[i] = predictionOffset;
        clientTick[i] = tick;
        swings[i] = (byte) Math.min(127, pendingSwings);
        attacks[i] = (byte) Math.min(127, pendingAttacks);
        pendingSwings = 0;
        pendingAttacks = 0;
        head = (head + 1) % capacity;
        if (size < capacity) {
            size++;
        }
    }

    public synchronized void swing() {
        pendingSwings++;
    }

    public synchronized void attack() {
        pendingAttacks++;
    }

    /** An event: {@code type} short (FLAG, ATTACK...), {@code text} the detail. */
    public synchronized void event(long t, String type, String text) {
        int i = eventHead;
        eventTime[i] = t;
        eventText[i] = text == null || text.isEmpty() ? type : type + "," + text;
        eventHead = (eventHead + 1) % EVENTS;
        if (eventSize < EVENTS) {
            eventSize++;
        }
    }

    /** The snapshot: rows and events of the last {@code windowMs} ms before {@code now}, oldest first. */
    public synchronized Snapshot snapshot(long now, long windowMs) {
        long from = now - windowMs;
        List<Row> rows = new ArrayList<>(size);
        for (int k = 0; k < size; k++) {
            int i = (head - size + k + capacity) % capacity;
            if (time[i] < from) {
                continue;
            }
            rows.add(new Row(time[i], clientTick[i], x[i], y[i], z[i], yaw[i], pitch[i], state[i],
                    offset[i], swings[i], attacks[i]));
        }
        List<Event> events = new ArrayList<>(eventSize);
        for (int k = 0; k < eventSize; k++) {
            int i = (eventHead - eventSize + k + EVENTS) % EVENTS;
            if (eventTime[i] < from) {
                continue;
            }
            events.add(new Event(eventTime[i], eventText[i]));
        }
        return new Snapshot(now, rows, events);
    }

    public int getCapacity() {
        return capacity;
    }

    public record Row(long time, int clientTick, double x, double y, double z, float yaw, float pitch,
                      byte state, float offset, int swings, int attacks) {
    }

    public record Event(long time, String text) {
    }

    public record Snapshot(long takenAt, List<Row> rows, List<Event> events) {

        public long durationMs() {
            return rows.isEmpty() ? 0L : takenAt - rows.get(0).time();
        }

        public int countEvents(String type) {
            int n = 0;
            for (Event e : events) {
                if (e.text().startsWith(type + ",") || e.text().equals(type)) {
                    n++;
                }
            }
            return n;
        }
    }
}
