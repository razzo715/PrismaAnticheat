package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

import java.util.List;

/**
 * CHECK 22 - Velocity (whoever does not take the knockback).
 *
 * <h3>A - the tick in which the knockback arrives</h3>
 * The transactions (see {@link dev.prisma.ac.data.TransactionTracker}) tell
 * the exact tick in which the client HAS received the knockback. In that tick
 * vanilla replaces its velocity with the server's, so:
 * <pre>
 *   movement = knockback (x0.6 if in that tick it landed a sprint hit)
 *            + key acceleration (+ jump bonus, if it jumped)
 * </pre>
 * and the vertical is EXACTLY that of the knockback. The engine computes how
 * far the movement falls behind the physically possible minimum (with the
 * keys all against it, if we do not know them; with the real ones if the
 * client declares them). Here only the best tick of the window is judged.
 *
 * v9.3, two corrections to the minimum:
 * <ul>
 *   <li><b>the sprint hit</b>: hitting a player while sprinting in the
 *       same tick multiplies the knockback by 0.6 (Player.causeExtraKnockback,
 *       vanilla). Whoever trades hits does it all the time: before, it was a
 *       possible false positive;</li>
 *   <li><b>the jump bonus</b> (0.2 toward where you look, i.e. against the
 *       knockback) was always granted: a 50% antiknockback on every hit
 *       taken on the ground passed. Now only if the jump shows in the vertical
 *       (0.42 instead of the knockback's 0.36-0.40) or if it cannot be seen.</li>
 * </ul>
 *
 * <h3>B - the braking afterwards (v9.3)</h3>
 * The "clever" antiknockbacks take the knockback in the first tick and remove it
 * in the following ones: three hits in a row to multiply by 0.6 three times
 * ("reduce"), 0.6 on every hit from the 5th tick onward ("Intave"), braking in
 * the air. In the air momentum decays by 0.91 per tick and the keys add at
 * most 0.026: the engine measures how far the movement stays below the minimum
 * along the momentum (see PredictionEngine.judgeBrake).
 *
 * <h3>C - velocity lag (v9.3)</h3>
 * The client holds back ALL the server packets for a few ticks as soon as
 * the knockback arrives (LiquidBounce "Lag", the bypasses that wait for a stall):
 * the knockback arrives "late" and the transactions stay consistent. It shows
 * like backtrack's B, but after knockbacks TAKEN instead of after hits
 * dealt: client ticks without PING replies, compared with the usual ones at
 * rest. The measurement is in {@link BacktrackCheck}, the verdict here.
 *
 * <h3>D - automatic jump reset (v9.3)</h3>
 * Jumping in the exact tick in which the knockback arrives removes some
 * knockback, and it is a legitimate technique. But a human cannot REACT: they
 * see the hit at the same instant the knockback arrives, so they can only
 * anticipate, and there is only one right tick (50 ms). A "JumpReset" module
 * jumps in the right tick every time. We count the knockbacks taken on the
 * ground (standing on the ground for at least 3 ticks): 19 out of 20 with the
 * jump in the exact tick is a bot. Not punishable.
 *
 * <h3>E - explosions (v9.4)</h3>
 * Grim's "AntiExplosion": wind charges, crystals, TNT, beds and anchors.
 * The client ADDS the knockback to its velocity (it does not replace it): the
 * minimum along the knockback is the momentum pointing most against it, plus
 * the knockback, minus the keys. An explosion arriving together with a
 * knockback is not judged (the damage knockback already contains it, and it
 * is judged by A).
 *
 * <h3>Advantage and forced knockback (v9.4, Grim's idea)</h3>
 * As in Grim's KnockbackHandler, every knockback not taken adds what is
 * missing to an accumulated "advantage" (ceiling {@code maxCeiling}, it drops
 * with every knockback taken properly). If a single knockback is short by
 * {@code immediateSetback} blocks, or the advantage exceeds {@code maxAdvantage},
 * the server FORCES the knockback: the player is put where the knockback would
 * have taken them (see {@link KnockbackEnforcer}). The antiknockback stops
 * being useful: the hit moves them anyway. The VL stays that of the buffers,
 * as before.
 *
 * The wall remains the only honest case of "knockback not taken": the main
 * thread samples the adjacent blocks while a knockback is pending, and an axis
 * pointing against a wall is not counted.
 *
 * If the client does not answer the PINGs (unusual proxies, huge lag) the check
 * falls back to a wide window and stays cautious: it does not accuse, at most
 * it does not see. 0.12.1: the same if it holds back the PINGs while letting the
 * knockback through (LiquidBounce's PingSpoof, see pingspoof B): before, it said
 * "presa 0%" (taken 0%) on knockbacks that were all taken, because it looked at
 * the ticks after the PING reply.
 */
public final class VelocityCheck extends Check {

    /**
     * 0.12.1: after a spear hit with Lunge the check stays quiet for this time. Before, it was enough to hold
     * a spear in hand (or send STAB in bursts) to turn the check off: a free antiknockback.
     */
    private static final long LUNGE_MS = 1000L;
    /** a knockback with no movement in its window is judged only if it lifts at least this much... */
    private static final double STILL_MIN_LIFT = 0.1;
    /** ...and with no ceiling sampled over the head for this long. */
    private static final long STILL_CEILING_MS = 500L;

    private double bufferB;
    private double bufferC;
    private double bufferD;
    private double bufferE;

    /** v9.4: the accumulated advantage (blocks of knockback not taken), as in Grim. */
    private double advantage;
    private long advantageAt;
    /** Last request (anti-burst) and last forced knockback EXECUTED (repeat offense). */
    private long lastRequestAt = Long.MIN_VALUE / 2;
    private volatile long lastEnforcedAt = Long.MIN_VALUE / 2;
    private volatile int enforcements;
    private int requests;

    /** D: outcome of the last knockbacks taken on the ground (true = jump in the exact tick). */
    private final boolean[] jumpRing = new boolean[20];
    private int jumpCount;

    // ---- statistics for /prisma info ----
    private int gradedA;
    private int failedA;
    private int judgedB;
    private int failedB;
    private int groundKnockbacks;
    private int exactJumps;
    private double maxOffsetA;
    private double maxDeficitB = Double.NEGATIVE_INFINITY;
    private int gradedE;
    private int failedE;
    private double maxOffsetE;

    public VelocityCheck(PlayerData data) {
        super(data, "Combat", "velocity");
    }

    // =====================================================================
    //  A
    // =====================================================================

    /**
     * Called after the engine has run, with the knockbacks whose window
     * closes in this movement.
     */
    public void gradeClosing(List<PendingVelocity> closing) {
        if (!isEnabled() || closing.isEmpty()) {
            return;
        }
        for (PendingVelocity p : closing) {
            if (p.isSuperseded()) {
                continue;
            }
            if (p.kind == PendingVelocity.Kind.ADD) {
                gradeExplosion(p);
                continue;
            }
            // Tiny knockbacks say nothing and are just noise.
            if (Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z) < setting("minVelocity", 0.1)) {
                continue;
            }
            if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                    || data.lungedRecently(LUNGE_MS)) {
                // The spear (1.21.11) with Lunge pushes the player forward
                // on the client when it hits: against the knockback. 0.12.1: only after
                // a real hit with Lunge, not for the spear in hand.
                continue;
            }
            double offset = p.getBestOffset();
            if (offset == Double.MAX_VALUE) {
                // No movement evaluated: this is the case of the stationary player
                // who does not receive knockback, because if they had taken it they would have
                // moved and sent a position. It is not judged in
                // fallback mode; with the transactions it is, but only once the
                // window is closed, i.e. here (also at a tick end, see PendingVelocity.tickEnd).
                if (p.isFallback() || !stillJudgeable(p)) {
                    continue;
                }
                offset = p.horizontal() + Math.max(0.0, p.y);
            }
            // In fallback mode the window is wide and the minimum is
            // generous: a much clearer gap is required.
            double threshold = p.isFallback()
                    ? setting("fallbackThreshold", 0.15)
                    : setting("threshold", 0.015);
            String info = dev.prisma.ac.gui.Lang.t("A: presa=", "A: taken=") + MathUtil.round(Math.max(0.0, p.getBestTaken()) * 100.0, 1)
                    + dev.prisma.ac.gui.Lang.t("% manca=", "% missing=") + MathUtil.round(offset, 3)
                    + (p.isFallback() ? dev.prisma.ac.gui.Lang.t(" (senza transazioni)", " (no transactions)") : "");
            gradedA++;
            if (!p.isFallback()) {
                maxOffsetA = Math.max(maxOffsetA, offset);
            }
            if (offset > threshold) {
                failedA++;
                // The weight grows with how much is missing: a 90% weighs little, a
                // total antiknockback fills the buffer quickly.
                double weight = 1.0 + Math.min(2.0, offset * 10.0);
                increaseBuffer(weight, setting("maxBuffer", 3.0), info);
            } else {
                decreaseBuffer(setting("reward", 0.5));
            }
            if (!p.isFallback()) {
                noteAdvantage(offset, threshold, p, "A");
            }
            gradeJumpReset(p);
        }
    }

    /**
     * a knockback with no movement in its window is judged only where an honest client would surely have
     * sent one. The window must be exact (transactions working, no PINGs held back), the push must lift (on the ground
     * a knockback lifts 0.2-0.4 and the client rises even pushed against a wall: a position over 2e-4 away) and no
     * ceiling may have been over the head in the last half second (it could stop the rise). And the level
     * must be loaded since the last join or respawn (a client still loading sends tick ends and no position).
     */
    private boolean stillJudgeable(PendingVelocity p) {
        long now = dev.prisma.ac.util.Clock.millis();
        return p.y >= STILL_MIN_LIFT && now - data.getContext().ceilingAt >= STILL_CEILING_MS
                && data.getTransactions().isWorking() && !data.getPingSpoofCheck().pingsHeld(now)
                && data.isLevelLoaded();
    }

    // =====================================================================
    //  E (v9.4)
    // =====================================================================

    private void gradeExplosion(PendingVelocity p) {
        if (p.isMixed() || p.isFallback()) {
            return;
        }
        double size = Math.hypot(p.horizontal(), Math.max(0.0, p.y));
        if (size < setting("minExplosion", 0.1)) {
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.lungedRecently(LUNGE_MS)) {
            return;
        }
        double offset = p.getBestOffset();
        if (offset == Double.MAX_VALUE) {
            // No movement in the window. With a knockback that lifts
            // (y >= 0.1) the client would necessarily have moved and
            // sent a position; without it, it could have been a knockback against
            // the wall it was leaning on: not judged. Nor before the level is loaded after a join or
            // respawn (the client sends tick ends and no position).
            if (p.y < 0.1 || dev.prisma.ac.util.Clock.millis() - data.getContext().ceilingAt < 500L
                    || !data.isLevelLoaded()) {
                return;
            }
            offset = p.horizontal() + p.y;
        }
        double threshold = setting("thresholdE", 0.02);
        gradedE++;
        maxOffsetE = Math.max(maxOffsetE, offset);
        if (offset > threshold) {
            failedE++;
            bufferE += 1.0 + Math.min(2.0, offset * 10.0);
            String info = dev.prisma.ac.gui.Lang.t("E: esplosione presa=", "E: explosion taken=") + MathUtil.round(Math.max(0.0, p.getBestTaken()) * 100.0, 1)
                    + dev.prisma.ac.gui.Lang.t("% manca=", "% missing=") + MathUtil.round(offset, 3) + dev.prisma.ac.gui.Lang.t(" (spinta ", " (push ") + MathUtil.round(size, 2) + ")";
            data.debug("&7velocity buffer E: " + MathUtil.round(bufferE, 2) + " " + info);
            if (bufferE > setting("maxBufferE", 3.0)) {
                bufferE = 0.0;
                fail(info);
            }
        } else {
            bufferE = Math.max(0.0, bufferE - setting("rewardE", 0.5));
        }
        noteAdvantage(offset, threshold, p, "E");
    }

    // =====================================================================
    //  advantage and forced knockback (v9.4)
    // =====================================================================

    /**
     * Like the "threshold" of Grim's KnockbackHandler: knockbacks not taken
     * accumulate what is missing (up to {@code maxCeiling}); those taken properly
     * make it drop slowly. A knockback short by {@code immediateSetback}
     * or an advantage beyond {@code maxAdvantage}: forced knockback.
     */
    private void noteAdvantage(double offset, double threshold, PendingVelocity p, String part) {
        // Also over time: it halves every minute (whoever had a few
        // bad knockbacks does not stay "hot" forever).
        long now = dev.prisma.ac.util.Clock.millis();
        advantage = decayedAdvantage(now);
        advantageAt = now;
        if (offset > threshold) {
            advantage = Math.min(advantage + offset, setting("maxCeiling", 4.0));
            boolean immediate = offset >= setting("immediateSetback", 0.1);
            double max = setting("maxAdvantage", 1.0);
            if ((immediate || advantage >= max)
                    && enforce(p, part + dev.prisma.ac.gui.Lang.t(" manca ", " missing ") + MathUtil.round(offset, 3)
                    + (immediate ? "" : dev.prisma.ac.gui.Lang.t(", vantaggio ", ", advantage ") + MathUtil.round(advantage, 2)))
                    && advantage >= max) {
                // The accumulated advantage has been "paid".
                advantage = Math.max(0.0, advantage - max);
            }
        } else if (advantage > 0.05) {
            // 0.12.1: at most 1 (above 1 the advantage grew by itself with every clean knockback)
            advantage *= Math.max(0.0, Math.min(1.0, setting("advantageDecay", 0.99)));
        }
    }

    private double decayedAdvantage(long now) {
        if (advantage <= 0.0 || now <= advantageAt) {
            return advantage;
        }
        double halfLife = Math.max(1000.0, setting("advantageHalfLifeMs", 60000.0));
        return advantage * Math.pow(0.5, (now - advantageAt) / halfLife);
    }

    private boolean enforce(PendingVelocity p, String why) {
        if (setting("setback", 1.0) < 0.5 || p == null || p.isFallback() || p.getStart() == null
                || p.isConcurrent()) {
            return false;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastRequestAt < (long) setting("setbackCooldownMs", 400.0)) {
            return false;
        }
        if (!p.claimEnforcement()) {
            return false;
        }
        lastRequestAt = now;
        // Repeat offender (another forced knockback EXECUTED recently): the
        // whole trajectory, until landing.
        boolean full = now - lastEnforcedAt < (long) setting("repeatWindowMs", 30000.0);
        requests++;
        return KnockbackEnforcer.request(data, p, full, why);
    }

    /** From the main thread (or from the bench): the forced knockback has been executed. */
    public void onEnforced() {
        lastEnforcedAt = dev.prisma.ac.util.Clock.millis();
        enforcements++;
    }

    // =====================================================================
    //  B
    // =====================================================================

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        if (prediction == null || !prediction.isBrakeJudged()) {
            return;
        }
        if (data.getPingSpoofCheck().pingsHeld(dev.prisma.ac.util.Clock.millis())) {
            // 0.12.1: held PINGs (pingspoof B): we do not know in which tick the knockback the momentum comes from
            // arrived. The knockbacks are in the wide window and A stays cautious; the braking is not judged.
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.lungedRecently(LUNGE_MS)) {
            return;
        }
        judgedB++;
        double deficit = prediction.getBrakeDeficit();
        maxDeficitB = Math.max(maxDeficitB, deficit);
        if (deficit > setting("thresholdB", 0.01)) {
            failedB++;
            double weight = 1.0 + Math.min(2.0, deficit * 10.0);
            bufferB += weight;
            String info = dev.prisma.ac.gui.Lang.t("B: frenata in aria dopo il knockback, mancano ", "B: mid-air braking after the knockback, missing ")
                    + MathUtil.round(deficit, 3) + dev.prisma.ac.gui.Lang.t(" su uno slancio di ", " out of a momentum of ")
                    + MathUtil.round(prediction.getBrakeMomentum(), 3);
            data.debug("&7velocity buffer B: " + MathUtil.round(bufferB, 2) + " " + info);
            if (bufferB > setting("maxBufferB", 3.0)) {
                bufferB = 0.0;
                fail(info);
            }
            // v9.4: braking also accumulates advantage (and forces the knockback
            // the momentum came from). The advantage does not drop in
            // clean braking ticks: it is per knockback, not per tick.
            noteAdvantage(deficit, setting("thresholdB", 0.01), prediction.getBrakePush(), "B");
        } else {
            bufferB = Math.max(0.0, bufferB - setting("rewardB", 0.1));
        }
    }

    // =====================================================================
    //  C
    // =====================================================================

    /** true if C has to be measured (backtrack measures it even when backtrack itself is off). */
    public boolean isLagJudged() {
        return isEnabled();
    }

    /**
     * From backtrack's B: out of every {@code total} windows after a knockback,
     * {@code held} were "held back".
     */
    public void onLagSample(int held, int total, String reason) {
        if (!isEnabled()) {
            return;
        }
        if (held >= (int) setting("minHeldC", 7.0)) {
            bufferC += 1.0;
            if (bufferC > setting("maxBufferC", 1.5)) {
                bufferC = 0.0;
                fail(dev.prisma.ac.gui.Lang.t("C: dopo ", "C: after ") + held + dev.prisma.ac.gui.Lang.t(" knockback su ", " knockbacks out of ") + total
                        + dev.prisma.ac.gui.Lang.t(" il client ha trattenuto i pacchetti del server (", " the client held back the server's packets (") + reason + ")");
            }
        } else {
            bufferC = Math.max(0.0, bufferC - setting("rewardC", 0.5));
        }
    }

    // =====================================================================
    //  D
    // =====================================================================

    private void gradeJumpReset(PendingVelocity p) {
        if (!p.isBestKnown() || p.isFallback() || !p.isBestGround()) {
            return;
        }
        // Only real knockbacks (with lift and horizontal) taken on the ground while
        // standing still for a while: whoever keeps hopping is on the ground for a single tick
        // and necessarily "jumps" in the knockback tick.
        if (p.y < 0.2 || p.horizontal() < setting("minJumpResetKnockback", 0.2)
                || p.getBestGroundRun() < (int) setting("minGroundTicks", 3.0)) {
            return;
        }
        groundKnockbacks++;
        if (p.isBestJumped()) {
            exactJumps++;
        }
        jumpRing[jumpCount++] = p.isBestJumped();
        if (jumpCount < jumpRing.length) {
            return;
        }
        int jumped = 0;
        for (boolean b : jumpRing) {
            if (b) {
                jumped++;
            }
        }
        jumpCount = 0;
        if (jumped >= (int) setting("minExactJumps", 19.0)) {
            bufferD += 1.0;
            if (bufferD > setting("maxBufferD", 0.5)) {
                bufferD = 0.0;
                fail(dev.prisma.ac.gui.Lang.t("D: salto nel tick esatto del knockback ", "D: jump on the exact knockback tick ") + jumped + dev.prisma.ac.gui.Lang.t(" volte su ", " times out of ")
                        + jumpRing.length + dev.prisma.ac.gui.Lang.t(" (jump reset automatico)", " (automatic jump reset)"));
            }
        } else {
            bufferD = Math.max(0.0, bufferD - setting("rewardD", 0.5));
        }
    }

    // =====================================================================
    //  for /prisma info
    // =====================================================================

    /**
     * {knockbacks judged, knockbacks not taken, braking ticks judged, brakings,
     * knockbacks on the ground, exact jumps, explosions judged, explosions not
     * taken, forced knockbacks executed, forced knockbacks requested}.
     */
    public int[] getStats() {
        return new int[]{gradedA, failedA, judgedB, failedB, groundKnockbacks, exactJumps,
                gradedE, failedE, enforcements, requests};
    }

    /** For the bench: the worst-taken knockback (A), the worst braking (B), the worst-taken explosion (E). */
    public double[] getWorst() {
        return new double[]{maxOffsetA, maxDeficitB, maxOffsetE};
    }

    /** The accumulated advantage (blocks), for /prisma info. */
    public double getAdvantage() {
        return decayedAdvantage(dev.prisma.ac.util.Clock.millis());
    }
}
