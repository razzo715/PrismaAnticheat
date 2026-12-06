package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CHECK - Smart criticals: the hit held back until the first tick that counts as a critical.
 *
 * <h3>The vanilla rule</h3>
 * A melee hit is a critical when the attacker falls: fall distance above 0, not on the ground, not on a ladder,
 * not in water, not blind, not riding, and a charge above 0.9. The server handles the attack packet before the
 * movement of the same tick, so a hit in tick t is a critical when the movement of tick t-1 left the player in
 * the air and falling. After a jump the vertical movements are 0.42, 0.333, 0.248, 0.165, 0.083, 0.004 and
 * -0.075 on the seventh: the first tick whose hit is a critical is the seventh after the jump, and the
 * critical ticks last until the landing. The fall distance is the server's, made from the movement packets, so
 * the first critical tick of every jump is known exactly; on steps and slabs too, jump by jump. A hit while
 * sprinting is never a critical in vanilla; the check counts it all the same: its index does not change.
 *
 * <h3>What the module does</h3>
 * The aura with "smart" criticals does not hit as soon as it can: with the target in reach and in its sights it
 * waits for the first tick that counts as a critical with the attack fully charged and hits there, jump after
 * jump. That tick is the first valid one of the jump: the first critical tick, or a later one when the charge
 * fills later. The index of a hit is its tick minus the first valid tick of its jump: the module is at 0 every
 * time.
 *
 * <h3>What a human does</h3>
 * A human who times criticals hits with an error of tens of milliseconds: one tick early (a normal hit), on
 * index 0, one or two ticks late. Index 0 alone is not a held hit. With the space bar held and a sword the jumps
 * follow each other every 12 ticks, as many as the charge needs: the first valid tick of a jump is then the tick
 * of the previous jump's hit, or the first critical tick when that is later, so a regular hand is on index 0
 * whenever it repeats the tick of its previous hit, more than half of the time. What tells the module apart is
 * how often over many attempts: the module is at 0 every time, and the threshold sits above the most robotic
 * attempts the bench's humans reach in a window (bancoAura, crit mode), with a margin.
 *
 * <h3>Attempts</h3>
 * An attempt is a hit during a jump, on a target the server's replica knows:
 * <ul>
 *   <li>fully charged, from the first critical tick on: the target under the crosshair in reach at the first
 *       valid tick, on at least one of the positions the client may be showing. Requiring all of them leaves
 *       almost no attempt against a target that moves; one of them only adds attempts, and an added attempt is
 *       robotic only when the hit is on index 0 anyway;</li>
 *   <li>fully charged, before the first critical tick: the target under the crosshair in reach at the hit; the
 *       index counts from the first critical tick;</li>
 *   <li>from the first critical tick on with the charge not yet full: the target under the crosshair in reach at
 *       the hit; the index counts from the tick the charge would fill, so it is negative. The module never hits
 *       there, it waits for the charge; a hand does, one tick before the tick of its previous hit, and without
 *       these attempts its index 0 would be counted only on the jumps where it was not early. A spam clicker
 *       gives only these.</li>
 * </ul>
 * A hit before the first critical tick without the full charge is not an attempt. An attempt is "robotic" when
 * the index is 0 and the crosshair had been on that target for at least {@code minReady} ticks of the jump before
 * the hit: the hit was held, it did not just arrive. {@code minRobotic} robotic attempts out of the last
 * {@code window} = module.
 *
 * <h3>Why not a fourth signal in criticals</h3>
 * criticals judges single hits (a critical without a real jump) and cancels them. This one judges the timing of
 * honest jumps over many attempts: a statistical verdict, with alerts off by default. In one check the same
 * buffer would have two meanings and two different false positive rates.
 *
 * <h3>What is not judged</h3>
 * The jumps whose fall is not the vanilla one: low ceilings, cobwebs, water, ladders and vines, levitation,
 * slow falling, pushes from the server, teleports, vehicles, elytra, flight, creative, crawling, blindness, and
 * any movement that is not the vanilla gravity step. The ticks not surely one: always judged with the tick end
 * (1.21.2+); with 1.9 - 1.21.1 clients only the certain one-tick windows. Bedrock clients are not judged.
 */
public final class SmartCritCheck extends Check {

    private static final int NONE = Integer.MIN_VALUE;
    private static final long UNKNOWN = Long.MIN_VALUE;
    /** Bench histogram: index -6..+4 (the hits in the air after a jump), the last slot for later hits. */
    private static final int MIN_INDEX = -6;
    private static final int HISTOGRAM = 12;

    private final ClientEntityView view;

    // ---- what happened in the current client tick ----
    private int attackedThisTick = NONE;
    private boolean swungThisTick;
    private boolean slotChangedThisTick;
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private int movesThisTick;
    private double tickDy;
    private boolean tickGround;

    /** Client tick of the last event that resets the attack charge (hit, swing, slot change). */
    private long lastResetTick = -1000L;
    private long lastSneakChangeTick = -1000L;
    private boolean sneaking;

    // ---- the previous movement ----
    private double prevDy = Double.NaN;
    private boolean prevGround = true;

    // ---- the jump being followed: from the jump movement to a few ticks after the landing ----
    private boolean phase;
    private long jumpTick;
    private long firstCrit = UNKNOWN;
    private long landTick = UNKNOWN;
    /** Ticks of this jump, before the hit, with the crosshair on each candidate (at any distance). */
    private final Map<Integer, Integer> ready = new HashMap<>();
    /** The first valid tick: a critical with the full charge; the candidates in reach under the crosshair there. */
    private long firstValid = UNKNOWN;
    private final Set<Integer> validOn = new HashSet<>();
    private long hitTick = UNKNOWN;
    private int hitTarget;
    private long hitReset;
    private int hitReady;
    private boolean hitKnown;
    private boolean hitOn;

    // ---- the sight of the current tick: the look and the eye heights ----
    private double[] look;
    private double[] eyes;
    private double range;

    // ---- the verdict: the outcomes of the latest attempts (true = robotic) ----
    private final boolean[] recent = new boolean[128];
    private int recentPos;
    private int recentCount;

    /** Bench only: one line for every judged attempt. */
    public static volatile java.util.function.Consumer<String> testTrace;

    // ---- statistics for the bench ----
    private int totalAttempts;
    private int totalRobotic;
    private int attemptsAtFirstFlag = -1;
    private final int[] histogram = new int[HISTOGRAM];

    public SmartCritCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "smartcrit");
        this.view = view;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                if (attackedThisTick == NONE) {
                    attackedThisTick = signal.getValue();
                }
                break;
            case SWING:
                swungThisTick = true;
                break;
            case SLOT_CHANGE:
                // changing the held item resets the attack charge, like a click
                slotChangedThisTick = true;
                break;
            case SNEAK_STATE:
                boolean now = signal.getValue() == 1;
                if (now != sneaking) {
                    sneaking = now;
                    lastSneakChangeTick = data.getClientTick();
                }
                break;
            case MOVE:
                // this tick's hit starts from the position BEFORE this movement
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
                endTick(true);
                break;
            case PACKET_TICK:
                endTick(signal.getValue() == 1);
                break;
            default:
                break;
        }
    }

    @Override
    public void onMovement(MovementUpdate update) {
        movesThisTick++;
        tickDy = update.getDeltaY();
        tickGround = update.isOnGround();
    }

    private void endTick(boolean certain) {
        long tick = data.getClientTick();
        int attacked = attackedThisTick;
        boolean swung = swungThisTick;
        boolean clicked = attacked != NONE || swung || slotChangedThisTick;
        // the charge as it was at the START of the tick (the hit starts there)
        long resetBefore = lastResetTick;
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        boolean packetSneak = data.getContext().packetSneaking;
        if (packetSneak != sneaking) {
            sneaking = packetSneak;
            lastSneakChangeTick = tick;
        }
        try {
            boolean ok = certain && judgeable();
            if (phase && !ok) {
                endPhase();
            }
            // 1) the hit of this tick, from the state the previous movement left
            if (phase && hitTick == UNKNOWN) {
                // a hit in this tick is a critical (the landing tick is still one); the first with the full charge
                // is the tick a held hit lands on
                boolean critTick = firstCrit != UNKNOWN && tick >= firstCrit && landTick == UNKNOWN;
                boolean valid = critTick && firstValid == UNKNOWN && tick - resetBefore >= fullCharge();
                boolean follow = attacked == NONE && landTick == UNKNOWN && !swung
                        && data.isInCombat((long) setting("combatWindow", 10000.0));
                if (attacked != NONE || valid || follow) {
                    sight(tick);
                    Map<Integer, List<double[]>> candidates = view.candidates();
                    if (valid) {
                        firstValid = tick;
                        for (Map.Entry<Integer, List<double[]>> entry : candidates.entrySet()) {
                            if (inReach(entry.getValue())) {
                                validOn.add(entry.getKey());
                            }
                        }
                    }
                    if (attacked != NONE) {
                        List<double[]> boxes = candidates.get(attacked);
                        hitTick = tick;
                        hitTarget = attacked;
                        hitReset = resetBefore;
                        hitReady = ready.getOrDefault(attacked, 0);
                        hitKnown = boxes != null;
                        hitOn = boxes != null && inReach(boxes);
                        if (firstCrit != UNKNOWN) {
                            judgeHit();
                            endPhase();
                        }
                    } else if (follow) {
                        for (Map.Entry<Integer, List<double[]>> entry : candidates.entrySet()) {
                            if (aimed(entry.getValue())) {
                                ready.merge(entry.getKey(), 1, Integer::sum);
                            }
                        }
                    }
                }
            }
            // 2) this tick's movement
            applyMove(tick, ok);
        } finally {
            if (clicked) {
                lastResetTick = tick;
            }
            attackedThisTick = NONE;
            swungThisTick = false;
            slotChangedThisTick = false;
            moveSeen = false;
            movesThisTick = 0;
        }
    }

    private boolean judgeable() {
        if (!isEnabled() || !data.hasTickClock() || !data.isTickViewSettled() || !view.isAcking()) {
            return false;
        }
        if (data.recentlyTeleported() || data.isTeleportPending() || data.isInVehicle() || data.canFlyLegitimately()
                || data.isGliding() || data.isInLiquid() || data.isSpectator() || data.isBedrockClient()) {
            return false;
        }
        MovementContext c = data.getContext();
        // crawling stays out, and so does a pose change (CrawlPose). Crawling the 0.6 box fits and the
        // 1.5 one does not: the head is under a ceiling within 1.5 blocks, a jump hits it, and its fall is not the
        // free vanilla one the phases are built on.
        if (c.creative || c.riptiding || c.lowPose || c.inWeb || c.blind || c.velocityPending
                || CrawlPose.of(data) != CrawlPose.UPRIGHT) {
            return false;
        }
        if (c.onClimbableNowOrRecently() || c.inWaterNowOrRecently()) {
            return false;
        }
        // a low ceiling cuts the jump; levitation and slow falling change the fall
        return !MovementContext.recent(c.ceilingAt, 500L) && !MovementContext.recent(c.lastLevitationAt, 1000L)
                && !MovementContext.recent(c.lastSlowFallingAt, 1000L);
    }

    /**
     * The movement of this tick: the jump starts a phase, the vanilla gravity step continues it, the first
     * falling movement fixes the first critical tick (the next one), the landing leaves {@code lateTicks} for a
     * late hit. Anything else drops the phase.
     */
    private void applyMove(long tick, boolean ok) {
        MovementContext c = data.getContext();
        boolean single = movesThisTick == 1;
        double dy = tickDy;
        boolean ground = tickGround;
        double tolerance = setting("tolerance", 0.01);
        if (phase) {
            if (landTick != UNKNOWN) {
                if (tick - landTick >= (long) setting("lateTicks", 2.0) || movesThisTick > 0 && !ground) {
                    endPhase();
                }
            } else if (!single) {
                endPhase();
            } else if (ground) {
                landTick = tick;
            } else if (Double.isNaN(prevDy)
                    || Math.abs(dy - (prevDy - c.attrGravityMax) * (double) 0.98F) >= tolerance) {
                endPhase();
            } else if (dy < 0.0 && firstCrit == UNKNOWN) {
                firstCrit = tick + 1;
                if (hitTick != UNKNOWN) {
                    // a hit before the first critical tick: an early attempt
                    judgeHit();
                    endPhase();
                }
            }
            if (phase && tick - jumpTick > (long) setting("maxTicks", 40.0)) {
                endPhase();
            }
        }
        double jump = c.attrJump + 0.1 * Math.max(0, c.jumpBoostAmplifier);
        if (ok && single && !ground && prevGround && Math.abs(dy - jump) < tolerance) {
            endPhase();
            phase = true;
            jumpTick = tick;
        }
        prevDy = single ? dy : Double.NaN;
        if (movesThisTick > 0) {
            prevGround = ground;
        }
    }

    private void endPhase() {
        phase = false;
        firstCrit = UNKNOWN;
        landTick = UNKNOWN;
        hitTick = UNKNOWN;
        hitKnown = false;
        hitOn = false;
        firstValid = UNKNOWN;
        validOn.clear();
        ready.clear();
    }

    /** Ticks after a reset for the full attack charge: (ticks + 0.5) / (20 / attack speed) reaches 1. */
    private long fullCharge() {
        MovementContext c = data.getContext();
        double attackSpeed = c.attrAttackSpeed > 0.0 ? c.attrAttackSpeed : 4.0;
        float delay = (float) (20.0 / attackSpeed);
        return (long) Math.ceil(delay - 0.5F) + (long) setting("chargeMargin", 0.0);
    }

    /** The sight of this tick: the rotation of this tick's movement, from the eyes before it. */
    private void sight(long tick) {
        MovementContext c = data.getContext();
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        range = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        eyes = tick - lastSneakChangeTick <= 3
                ? new double[]{1.62 * scale, 1.27 * scale}
                : new double[]{(sneaking ? 1.27 : 1.62) * scale};
        Vec2f rotation = data.getRotation();
        look = HitboxMath.look(rotation.getX(), rotation.getY());
    }

    /** The crosshair on one of the target's possible boxes (grown by the margin), at any distance. */
    private boolean aimed(List<double[]> boxes) {
        double margin = setting("onMargin", 0.03);
        for (double eye : eyes) {
            for (double[] box : boxes) {
                if (HitRaycast.rayBoxEntry(eyeX, eyeY + eye, eyeZ, look[0], look[1], look[2], grow(box, margin)) >= 0.0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The target in reach under the crosshair: on at least one of its possible boxes (shrunk by the margin), from
     * every possible eye height.
     */
    private boolean inReach(List<double[]> boxes) {
        double margin = setting("onMargin", 0.03);
        for (double[] box : boxes) {
            double[] inner = grow(box, -margin);
            boolean every = true;
            for (double eye : eyes) {
                double t = HitRaycast.rayBoxEntry(eyeX, eyeY + eye, eyeZ, look[0], look[1], look[2], inner);
                if (t < 0.0 || t > range) {
                    every = false;
                    break;
                }
            }
            if (every) {
                return true;
            }
        }
        return false;
    }

    private void judgeHit() {
        // an attempt: a hit on a target the replica knows. Fully charged: in reach under the crosshair at the first
        // valid tick (at the hit, if before the first critical tick). From the first critical tick on with the
        // charge not yet full: in reach under the crosshair at the hit, the index from the tick the charge would
        // fill (negative, never robotic). Before the first critical tick without the full charge: none
        if (!hitKnown) {
            return;
        }
        boolean charged = hitTick - hitReset >= fullCharge();
        long index;
        if (hitTick < firstCrit) {
            if (!charged || !hitOn) {
                return;
            }
            index = hitTick - firstCrit;
        } else if (!charged) {
            if (!hitOn) {
                return;
            }
            index = hitTick - (hitReset + fullCharge());
        } else {
            if (firstValid == UNKNOWN || firstValid > hitTick || !validOn.contains(hitTarget)) {
                return;
            }
            index = hitTick - firstValid;
        }
        boolean robot = index == 0 && hitReady >= (int) setting("minReady", 2.0);
        totalAttempts++;
        if (robot) {
            totalRobotic++;
        }
        histogram[(int) Math.max(0L, Math.min(HISTOGRAM - 1, index - MIN_INDEX))]++;
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept((robot ? "ROBOT " : dev.prisma.ac.gui.Lang.t("umano ", "human ")) + "index=" + index
                    + " ready=" + hitReady + " charge=" + (hitTick - hitReset));
        }
        data.debug("&7smartcrit " + dev.prisma.ac.gui.Lang.t("tentativo: indice ", "attempt: index ") + index
                + dev.prisma.ac.gui.Lang.t(", mirino sul bersaglio da ", ", crosshair on the target for ") + hitReady
                + " tick" + (robot ? " &c(ROBOT)" : ""));
        recent[recentPos] = robot;
        recentPos = (recentPos + 1) % recent.length;
        recentCount = Math.min(recentCount + 1, recent.length);
        int window = Math.max(4, Math.min(recent.length, (int) setting("window", 64.0)));
        if (recentCount < window) {
            return;
        }
        int robots = 0;
        for (int i = 1; i <= window; i++) {
            if (recent[Math.floorMod(recentPos - i, recent.length)]) {
                robots++;
            }
        }
        if (robots >= (int) setting("minRobotic", 58.0)) {
            recentCount = 0; // one verdict per group of attempts
            if (attemptsAtFirstFlag < 0) {
                attemptsAtFirstFlag = totalAttempts;
            }
            increaseBuffer(1.0, setting("maxBuffer", 0.5), dev.prisma.ac.gui.Lang.t("colpo trattenuto fino al primo tick critico del salto in ", "hit held back to the first critical tick of the jump in ")
                    + robots + dev.prisma.ac.gui.Lang.t(" degli ultimi ", " of the last ") + window
                    + dev.prisma.ac.gui.Lang.t(" tentativi (criticals automatici)", " attempts (automatic criticals)"));
        } else if (!robot) {
            decreaseBuffer(setting("reward", 0.5) / window);
        }
    }

    private static double[] grow(double[] b, double m) {
        return new double[]{b[0] - m, b[1] - m, b[2] - m, b[3] + m, b[4] + m, b[5] + m};
    }

    /** For the bench: {attempts, of which robotic, attempts at the first verdict (-1 = none)}. */
    public int[] getStats() {
        return new int[]{totalAttempts, totalRobotic, attemptsAtFirstFlag};
    }

    /** For the bench: attempts by index, -6..+4, the last slot for later hits. */
    public int[] getHistogram() {
        return histogram.clone();
    }
}
