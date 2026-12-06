package sim;

/**
 * the points where the load bench ({@link LoadBench}) takes over a bench driver ({@link Bench#run},
 * {@link AuraSim#run}). The driver calls {@link #at} before each piece of work, with the bench time of that work and
 * the thread it would run on in the server: the main thread, a packet (Netty) thread, or the bench's own simulation of
 * the client, which is not counted. Without the load bench {@link #hook} is null and every call is a no-op.
 */
public final class LoadGate {

    /** Work of a packet (Netty) thread: a packet from the client, or one the server sends. */
    public static final int PACKET = 0;
    /** Work of the server's main thread: the tick (samplers, entity tracker). */
    public static final int MAIN = 1;
    /** The bench's own simulation (client, target): not counted. */
    public static final int SIM = 2;

    /** Inside a main thread turn: PrismaAC's own work (the default at the start of each turn). */
    public static final int PART_PRISMA = 0;
    /**
     * Inside a main thread turn: the bench's own work, which the server does in other code or in Bukkit (its world,
     * the emulation of WorldSampler, poses, the inside-a-block test).
     */
    public static final int PART_BENCH = 1;
    /** Inside a main thread turn: {@code CollisionSnapshot.build}, with the bench's block reads in it. */
    public static final int PART_SNAPSHOT = 2;

    /** What the load bench does at each point. */
    public interface Hook {
        void at(long time, int kind);

        /** From now on the open turn does the work of {@code part}. */
        default void part(int part) {
        }
    }

    public static volatile Hook hook;

    /**
     * Cells read for the exact engine's block snapshot ({@link BenchBlocks#cell}): one getBlockAt each on the server.
     * Plain fields: the load bench runs one driver at a time; other benches only add to them.
     */
    public static long cellReads;
    /** Positions the main thread sampler looked at ({@link Bench#sample}). */
    public static long samplePositions;

    private LoadGate() {
    }

    /** The driver switches to the work of {@code part} inside its turn ({@link #PART_PRISMA} and the others). */
    public static void part(int part) {
        Hook h = hook;
        if (h != null) {
            h.part(part);
        }
    }

    /** The driver is about to do the work of {@code kind} at bench time {@code time}. */
    public static void at(long time, int kind) {
        Hook h = hook;
        if (h != null) {
            h.at(time, kind);
        }
    }
}
