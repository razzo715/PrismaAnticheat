package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;

import java.util.List;

/**
 * the exact engine for a pig its rider steers with a carrot on a stick ({@link PigPhysics}): the horse's
 * check ({@link HorsePhysicsCheck}) with the pig's input and speed. The pig goes straight ahead along its rider's
 * yaw at the speed of its boost: a pig faster than that, one that rises, hovers or is not slowed by water, soul
 * sand or cobwebs is not where its own physics takes it.
 *
 * <p>The main thread gives the pig's values with the boost the server counts; this class adds a boost only the
 * client may hold ({@link PigPhysics.Phantom}), when the pig had one before and the server holds none now.
 *
 * <p>New, with no recording of a real pig behind it yet: {@code alerts: 0} and {@code punishable: 0} by default,
 * and no correction.
 */
public final class PigPhysicsCheck extends HorsePhysicsCheck {

    /** The pig's last boost length while the server holds none, 0 otherwise. Written by the main thread. */
    private volatile int phantomTotal;
    /** The pig's MOVEMENT_SPEED. Written by the main thread. */
    private volatile double movementSpeed = Double.NaN;
    // Netty thread only
    private final PigPhysics.Phantom phantom = new PigPhysics.Phantom();

    public PigPhysicsCheck(PlayerData data) {
        super(data, "Movement", "pigphysics", true);
    }

    /**
     * Main thread, with each sample: what a boost only the client holds needs.
     *
     * @param total         the pig's last boost length while the server holds none, 0 otherwise
     * @param movementSpeed the pig's MOVEMENT_SPEED (NaN: not read)
     */
    public void phantom(int total, double movementSpeed) {
        this.phantomTotal = total;
        this.movementSpeed = movementSpeed;
    }

    /** The client's boost counts the engine follows without the server (for the bench). */
    public List<Integer> getPhantomCounts() {
        return phantom.counts();
    }

    @Override
    protected List<HorsePhysics.Mount> candidates(List<HorsePhysics.Mount> sampled) {
        return phantom.mounts(sampled, phantomTotal, movementSpeed);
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
