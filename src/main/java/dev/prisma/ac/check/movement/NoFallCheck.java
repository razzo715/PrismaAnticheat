package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.physics.ExactEngine;

/**
 * CHECK 23 - NoFall.
 *
 * Fall damage is computed by the server by counting how high you fell from,
 * and it stops counting when the client declares it has landed. NoFall
 * declares being on the ground while still in the air, and the damage vanishes.
 *
 * <h3>The signal</h3>
 * If you are really resting on a block you cannot also be descending: the
 * collision stops you. So "I am on the ground" together with a marked descent
 * is a contradiction.
 *
 * The only exception is the landing tick: there the movement is cut by the
 * block and can be large even with onGround already true. This is why a
 * <b>series</b> of contradictory packets is needed, not just one: landing lasts
 * one tick, NoFall lasts the whole fall.
 *
 * <h3>One fake packet now and then</h3>
 * The series has a hole. The server resets its fall distance on EVERY "on the
 * ground" packet, so one fake packet every couple of blocks cuts the fall into
 * pieces shorter than 3 blocks: no piece hurts, the series never reaches
 * {@code minStreak}, and the damage is never given back.
 *
 * So the check also counts the fall the way the server counts it, and keeps
 * what each fake packet made the server lose: the distance counted up to that
 * packet (only its first 3 blocks, the rest the server has already turned into
 * damage) plus the packet's own descent (the server never adds it).
 *
 * A packet is fake when the exact engine redid it to the thousandth with the
 * client on the ground and the physics in the air
 * ({@link ExactEngine.Result#groundMismatch}), on a judged tick or on one of the
 * realignment ticks after a resync, during a real descent, and the next
 * movement still goes down (a real landing stops there). Fake packets add
 * up over the whole fall, consecutive or not, and the fall is judged once, at
 * the landing: one fake packet is enough if the lost distance is more than
 * 3 blocks, the least that hurts (one more per Jump Boost level). Feather
 * Falling only lowers the damage, not that threshold, and the server applies it
 * itself. An honest fall never gets there: without fake packets the count is at
 * most the safe distance.
 *
 * On the ticks the engine skips (clients without the input packet, outside the
 * world snapshot, a block just changed), only the series rule flags, as
 * before. Either way a flagged fall gives back the whole lost distance
 * ({@link dev.prisma.ac.mitigation.Mitigation#fallDamage}).
 *
 * <h3>Why this check is worth more than it seems</h3>
 * It is not only about making players pay their fall damage. NoFall was also
 * what <b>switched off the other checks</b>: as long as the onGround field was
 * trusted, a client faking it disabled the fly check all by itself. Now that
 * field is verified against the real movement, and the lie itself becomes the
 * signal.
 */
public final class NoFallCheck extends Check {

    /**
     * Vanilla: the first 3 blocks of a fall never hurt (the safe_fall_distance attribute). Feather Falling lowers
     * the damage, not this; Jump Boost adds one block per level.
     */
    private static final double SAFE_FALL = 3.0;
    /** The exact engine redid the movement to the thousandth (as in PlayerData, confirmedByExactEngine). */
    private static final double REDONE = 1.0e-3;
    /** The movement after a claimed ground still goes down: that packet was not a landing. */
    private static final double STILL_FALLING = 1.0e-4;
    /** Honey walls: sliding down resets the server's fall distance. */
    private static final long HONEY_MS = 500L;

    private int streak;
    /** 0.12.1: the check flagged during this fall (the damage is applied only then) */
    private boolean flaggedFall;
    /** the server's fall distance, counted as the server counts it (every "on the ground" resets it) */
    private double serverFall;
    /** fall blocks the server lost to "on the ground" packets sent in the air during this fall */
    private double lost;
    /** fake packets in this fall confirmed by the exact engine */
    private int fakes;
    /** the last movement claimed the ground; the next one tells landing from fake */
    private boolean pending;
    /** the server's fall distance when that packet arrived (reset by it) */
    private double pendingFall;
    /** that packet's own descent (the server never counts it) */
    private double pendingDrop;
    /** that packet: redone by the exact engine with the physics in the air, during a real descent */
    private boolean pendingFake;
    /** that packet: no block under the feet */
    private boolean pendingAir;

    public NoFallCheck(PlayerData data) {
        super(data, "Movement", "nofall");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }

        // The server resets its fall distance here too (flight, elytra, vehicles, water, ladders, slow falling and
        // levitation) or the player was moved by a teleport: the fall starts again from zero.
        if (data.canFlyLegitimately() || data.isGliding() || data.isInVehicle()
                || data.getContext().inWater || data.getContext().onClimbable
                || data.hasVerticalEffect() || data.recentlyTeleported()) {
            streak = 0;
            resetFall();
            return;
        }

        double dy = update.getDeltaY();
        double minFall = setting("minFall", 0.08);
        MovementContext context = data.getContext();
        boolean claimed = data.isClaimedGround();
        // Damage does not reset the server's fall distance, so it does not reset the count either: the fall
        // damage of a fake packet itself would otherwise erase that packet. It only stops new fake packets from
        // being counted, and the series below, as before.
        boolean damaged = data.recentlyDamaged();

        countFall(dy, minFall, context, claimed, damaged);

        if (damaged) {
            streak = 0;
            return;
        }

        // There must NOT be a solid block below.
        //
        // Previously "declares ground while descending" was enough, and it gave false positives:
        // someone walking down a staircase rests on every step and still has
        // a negative vertical every tick. The real contradiction is not between
        // declaration and movement, it is between declaration and WORLD.
        boolean contradiction = claimed && !context.supportedByBlock && dy < -minFall;

        if (!contradiction) {
            streak = 0;
            decreaseBuffer(0.5);
            return;
        }

        streak++;
        if (streak < (int) setting("minStreak", 3.0)) {
            return;
        }
        streak = 0;

        double before = getViolations();
        increaseBuffer(2.0, setting("maxBuffer", 4.0),
                dev.prisma.ac.gui.Lang.t("dice di essere a terra mentre scende dY=", "claims to be on the ground while falling dY=") + MathUtil.round(update.getDeltaY(), 4));
        if (getViolations() > before) {
            flaggedFall = true;
        }
    }

    /**
     * the server's fall distance and what the "on the ground" packets sent in the air took away from
     * it. A claimed ground waits for the next movement: if that one still goes down, the packet was not a landing.
     */
    private void countFall(double dy, double minFall, MovementContext context, boolean claimed, boolean damaged) {
        double safe = SAFE_FALL + Math.max(0, context.jumpBoostAmplifier);
        if (pending) {
            pending = false;
            if (dy < -STILL_FALLING && (pendingFake || pendingAir)) {
                // still falling: the server reset its count in mid-air (what it had above the safe distance it
                // already turned into damage)
                lost += Math.min(pendingFall, safe) + pendingDrop;
                if (pendingFake) {
                    fakes++;
                }
            } else {
                // a real landing: the server turned everything above the safe distance into damage
                endFall(lost + Math.min(pendingFall, safe), safe);
            }
        }
        if (claimed) {
            ExactEngine.Result verdict = data.getExactEngine().getLast();
            pending = true;
            pendingFall = serverFall;
            pendingDrop = Math.max(0.0, -dy);
            // Judged ticks and the realignment ticks right after a resync: on both the engine ran the whole
            // physics, and a movement redone to the thousandth with the player in the air is the same proof (a
            // resync only makes the velocity uncertain, and the match settles it). Skipped ticks carry no
            // groundMismatch: there only the series rule below sees the packet.
            pendingFake = !damaged && dy < -minFall && verdict != null && verdict.offset < REDONE
                    && verdict.groundMismatch;
            pendingAir = !context.supportedByBlock;
            serverFall = 0.0;
            return;
        }
        if (dy < 0.0) {
            serverFall += -dy;
        }
        if (context.inWeb || context.inPowderSnow || context.inBerryBush
                || MovementContext.recent(context.lastHoneyAt, HONEY_MS)) {
            // cobweb, powder snow, berry bushes and honey walls reset the server's fall distance
            serverFall = 0.0;
        }
    }

    /**
     * The fall is over: {@code distance} is what the server did not count. One alert per fall when fake packets
     * hid enough to hurt; then, if the check flagged this fall, the server computes the hidden damage
     * (Mitigation.fallDamage: the fall distance goes back to the real one, with the real Feather Falling and the
     * real landing block).
     */
    private void endFall(double distance, double safe) {
        if (!flaggedFall && fakes > 0 && distance > safe) {
            double before = getViolations();
            fail(dev.prisma.ac.gui.Lang.t("caduta nascosta da ", "fall hidden by ") + fakes
                    + (fakes == 1
                    ? dev.prisma.ac.gui.Lang.t(" pacchetto \"a terra\" in aria: ", " \"on the ground\" packet in the air: ")
                    : dev.prisma.ac.gui.Lang.t(" pacchetti \"a terra\" in aria: ", " \"on the ground\" packets in the air: "))
                    + MathUtil.round(distance, 2) + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
            if (getViolations() > before) {
                flaggedFall = true;
            }
        }
        if (flaggedFall && dev.prisma.ac.mitigation.Mitigation.allowed(this::setting)) {
            dev.prisma.ac.mitigation.Mitigation.fallDamage(data, distance);
        }
        lost = 0.0;
        fakes = 0;
        flaggedFall = false;
    }

    private void resetFall() {
        serverFall = 0.0;
        lost = 0.0;
        fakes = 0;
        pending = false;
        flaggedFall = false;
    }
}
