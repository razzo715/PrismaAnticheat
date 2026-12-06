package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;
import dev.prisma.ac.physics.StriderPhysics;

import java.util.List;

/**
 * the exact engine for a strider its rider steers with a warped fungus on a stick
 * ({@link StriderPhysics}): the horse's check ({@link HorsePhysicsCheck}) with the strider's input, speed and lava.
 * The strider goes straight ahead along its rider's yaw at the speed of its warmth and its boost, walks on lava
 * sources with no lava above and floats up through deeper lava: a strider faster than that, one that rises out of
 * the lava, hovers, walks on lava that is not a floor to it or keeps the speed of a warm strider away from the lava
 * is not where its own physics takes it.
 *
 * <p>The main thread gives the strider's values with the boost the server counts; this class adds a boost only the
 * client may hold ({@link PigPhysics.Phantom}, the same as the pig's), when the strider had one before and the
 * server holds none now.
 *
 * <p>New, with no recording of a real strider behind it yet: {@code alerts: 0} and {@code punishable: 0} by default,
 * and no correction.
 */
public final class StriderPhysicsCheck extends HorsePhysicsCheck {

    /** The strider's last boost length while the server holds none, 0 otherwise. Written by the main thread. */
    private volatile int phantomTotal;
    /** The strider's MOVEMENT_SPEED warm and cold, or null. Written by the main thread. */
    private volatile double[] speeds;
    // Netty thread only
    private final PigPhysics.Phantom phantom = new PigPhysics.Phantom();

    public StriderPhysicsCheck(PlayerData data) {
        super(data, "Movement", "striderphysics", HorsePhysics.Tracker.STRIDER);
    }

    /**
     * Main thread, with each sample: what a boost only the client holds needs.
     *
     * @param total  the strider's last boost length while the server holds none, 0 otherwise
     * @param speeds the strider's MOVEMENT_SPEED without and with the suffocating modifier (null: not read)
     */
    public void phantom(int total, double[] speeds) {
        this.phantomTotal = total;
        this.speeds = speeds;
    }

    /** The client's boost counts the engine follows without the server (for the bench). */
    public List<Integer> getPhantomCounts() {
        return phantom.counts();
    }

    @Override
    protected List<HorsePhysics.Mount> candidates(List<HorsePhysics.Mount> sampled) {
        double[] s = speeds;
        double[] lanes = s == null ? new double[]{Double.NaN, Double.NaN} : StriderPhysics.lanes(s[0], s[1]);
        return phantom.mounts(sampled, phantomTotal, lanes, StriderPhysics.modes());
    }

    @Override
    protected void judged(HorsePhysics.Verdict verdict, double tolerance) {
        phantom.verdict(verdict, tolerance);
    }

    @Override
    protected void vehicleChanged() {
        phantom.reset();
    }
}
