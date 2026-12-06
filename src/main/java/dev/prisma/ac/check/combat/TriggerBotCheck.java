package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CHECK - TriggerBot.
 *
 * <h3>What the cheat does</h3>
 * The triggerbot does not aim: the aiming is done by the player, with their own
 * mouse, and it is human. The cheat presses the button for them at the exact
 * instant the crosshair enters the opponent's hitbox. That is why the aim checks
 * do not see it: the rotations are real. And killaura does not see it: the packet
 * order is the vanilla one.
 *
 * <h3>What a human cannot do</h3>
 * A human who is NOT clicking and sees the crosshair reach the opponent
 * needs a reaction time: 150-250 ms, i.e. 3-5 ticks. They can
 * anticipate (click while the crosshair is getting there), but anticipation has a
 * precision of +/- 50 ms: sometimes they click a tick early and miss (empty
 * swing), sometimes one or two ticks late, sometimes they let the chance go by.
 * The triggerbot instead ALWAYS hits in the entry tick (or the one
 * after), never misses, never lets anything go by.
 *
 * <h3>How it is measured</h3>
 * An <b>opportunity</b> is: the crosshair was clearly OUTSIDE the hitbox for
 * at least {@code minOffTicks} ticks, with the opponent in reach and the attack
 * already charged (full cooldown, and no click for at least {@code quietTicks}
 * ticks), and then it ENTERS. The outcome of the opportunity:
 * <ul>
 *   <li><b>instant</b>: hit within {@code instantTicks} (2) ticks
 *       of the measured entry;</li>
 *   <li><b>late</b>: hit later, with the crosshair still on the target;</li>
 *   <li><b>ignored</b>: the crosshair stays on for at least {@code minOnTicks}
 *       ticks and then leaves, or {@code ignoreTicks} ticks pass, without a hit. A
 *       shorter graze does not count: nobody could have reacted.</li>
 * </ul>
 * In addition the <b>near-miss empty swings</b> are counted: clicks without a hit
 * with the crosshair less than {@code nearMiss} blocks from the hitbox. They are
 * the fingerprint of human anticipation, and a pure triggerbot makes none.
 * Every {@code sampleSize} opportunities: if the instant ones are at least
 * {@code instantRatio} and the near-miss empty swings at most
 * {@code maxNearMisses}, the buffer goes up.
 *
 * <h3>Where the doubt lies, and which way it leans</h3>
 * The crosshair "enters" when it enters AT LEAST one of the candidate hitboxes the
 * client can see (see {@link ClientEntityView}), and "outside" means
 * outside ALL of them by at least {@code offMargin}. This way the measured entry
 * comes, if it is wrong, BEFORE the real one: the measured delay can at most be
 * longer than the real one, never shorter. A human cannot look faster
 * than they are; a triggerbot looks a little slower (on the bench: 0, 1 or
 * 2 ticks instead of 0), which is why "instant" goes up to 2 ticks. A human
 * with champion reflexes (150 ms) is measured at 3-5 ticks.
 *
 * <h3>Bench ({@code ./gradlew bancoTrigger})</h3>
 * Server, network (from 15 to 300 ms, with jitter) and client simulated to the
 * millisecond; the aim is the same for everyone, only who clicks changes.
 * 20 hours of human combat (reactive, anticipating, champion
 * reflexes, spam click without cooldown): 0 flags. Triggerbot without delay:
 * caught in 39 sessions of 5 minutes out of 40 (and in all of them on servers
 * without cooldown). The reconstructed view never said "outside" when the client
 * was on the target.
 *
 * <h3>What it does not catch</h3>
 * A triggerbot with a delay (fixed at 1 tick, or random) is indistinguishable from
 * a fast human: on the bench the 1-tick one is caught rarely, the
 * random one never. No server-side check separates them without false positives.
 * Whoever clicks repeatedly (spam click) gives no valid opportunities (the cooldown
 * is never charged) and so is not judged: neither accused nor acquitted.
 *
 * Clients with the tick end (1.21.2+) and 1.9 - 1.21.1 clients (their movement packet closes the tick): for these
 * only windows that are surely one tick, with the replica back in step for 3 ticks; on the others the
 * opportunities start again. Against players and mobs (0.12.1: all
 * the living mobs tracked by the replica, with their real size; a mob of unknown size is not judged).
 */
public final class TriggerBotCheck extends Check {

    private static final int NONE = Integer.MIN_VALUE;

    /** State of the crosshair relative to an opponent. */
    private static final class State {
        int offTicks;
        boolean open;
        long entryTick;
    }

    private final ClientEntityView view;
    private final Map<Integer, State> states = new HashMap<>();

    // what happened in the current client tick
    private int attackedThisTick = NONE;
    private boolean swungThisTick;
    private boolean slotChangedThisTick;
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private boolean digging;

    /** Client tick of the last event that resets the cooldown (hit, swing, slot change). */
    private long lastResetTick = -1000L;
    private long lastSneakChangeTick = -1000L;
    private boolean sneaking;

    // current sample
    private int instant;
    private int late;
    private int ignored;
    private int nearMisses;

    public TriggerBotCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "triggerbot");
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
                // Changing the held item resets the attack charge
                // (from the next tick, like a click).
                slotChangedThisTick = true;
                break;
            case DIG_START:
                digging = true;
                break;
            case DIG_END:
                digging = false;
                break;
            case SNEAK_STATE:
                boolean now = signal.getValue() == 1;
                if (now != sneaking) {
                    sneaking = now;
                    lastSneakChangeTick = data.getClientTick();
                }
                break;
            case MOVE:
                // This tick's hit started from the position BEFORE
                // this movement: take a snapshot of it now, before it gets
                // updated.
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
            case PACKET_TICK:
                endTick();
                break;
            default:
                break;
        }
    }

    private void endTick() {
        long tick = data.getClientTick();
        int attacked = attackedThisTick;
        boolean swung = swungThisTick;
        boolean clickedThisTick = attacked != NONE || swung || slotChangedThisTick;
        // The cooldown state as it was at the START of the tick (the hit starts there).
        long resetBefore = lastResetTick;
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        // Sneaking is also read from the 1.21.6+ input.
        boolean packetSneak = data.getContext().packetSneaking;
        if (packetSneak != sneaking) {
            sneaking = packetSneak;
            lastSneakChangeTick = tick;
        }

        try {
            if (judgeable()) {
                judge(tick, attacked, swung, resetBefore);
            } else {
                states.clear();
            }
        } finally {
            if (clickedThisTick) {
                lastResetTick = tick;
            }
            attackedThisTick = NONE;
            swungThisTick = false;
            slotChangedThisTick = false;
            moveSeen = false;
            // The interpolation step (view.onClientTick) is done by
            // PlayerData.onTickEnd after ALL the checks: backtrack too
            // must see the tick-start view.
        }
    }

    private boolean judgeable() {
        if (!isEnabled() || !data.hasTickClock() || !data.isTickViewSettled() || !view.isAcking()) {
            return false;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.isGliding() || data.isInLiquid() || data.isSpectator()) {
            return false;
        }
        MovementContext c = data.getContext();
        if (c.creative || c.riptiding || c.lowPose) {
            // When swimming the eyes are at 0.4: the client's ray would start
            // from a different point. Crawling is not a low pose:
            // judged, with the eyes at 0.4 (CrawlPose).
            return false;
        }
        // Outside of combat the "ignored opportunities" would be noise.
        return data.isInCombat((long) setting("combatWindow", 10000.0));
    }

    private void judge(long tick, int attacked, boolean swung, long resetBefore) {
        MovementContext c = data.getContext();
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        double range = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        // crawling the eyes are at 0.4, near a pose change both poses (CrawlPose)
        double[] eyes = CrawlPose.eyes(data, tick - lastSneakChangeTick <= 3
                ? new double[]{1.62 * scale, 1.27 * scale}
                : new double[]{(sneaking ? 1.27 : 1.62) * scale}, scale);

        Vec2f rotation = data.getRotation();
        double[] look = HitboxMath.look(rotation.getX(), rotation.getY());

        // Attack charge at the start of the tick: ticks since the last reset
        // against the weapon delay (20 / attack speed), +1 of margin.
        // On top of that, a quiet period anyway: on servers without cooldown
        // ("1.8 PvP" plugins) whoever clicks in bursts would hit "instantly" by
        // pure chance. Whoever clicks continuously gives no opportunities, and that's it.
        double attackSpeed = c.attrAttackSpeed > 0.0 ? c.attrAttackSpeed : 4.0;
        double cooldownTicks = 20.0 / attackSpeed;
        double quiet = Math.max(Math.ceil(cooldownTicks) + 1, setting("quietTicks", 6.0));
        boolean charged = (tick - resetBefore) >= quiet;

        double lenient = setting("onMargin", 0.03);
        double offMargin = setting("offMargin", 0.1);
        int minOff = (int) setting("minOffTicks", 3.0);
        int ignoreTicks = (int) setting("ignoreTicks", 6.0);
        double nearMiss = setting("nearMiss", 0.6);

        Map<Integer, List<double[]>> all = view.candidates();
        // States of players who can no longer be judged: removed.
        states.keySet().retainAll(all.keySet());

        boolean swingMissed = swung && attacked == NONE && !digging;
        boolean nearMissCounted = false;

        for (Map.Entry<Integer, List<double[]>> entry : all.entrySet()) {
            int id = entry.getKey();
            List<double[]> boxes = entry.getValue();

            // Quick filter: whoever is far away (all candidates beyond the
            // reach + the near-miss swing margin) can be neither
            // hit nor "grazed". No geometry for them.
            double nearest = Double.MAX_VALUE;
            double farthest = 0.0;
            for (double eye : eyes) {
                for (double[] box : boxes) {
                    double d = distanceToBox(eyeX, eyeY + eye, eyeZ, box);
                    nearest = Math.min(nearest, d);
                    farthest = Math.max(farthest, d);
                }
            }
            if (nearest > range + nearMiss) {
                State far = states.get(id);
                if (far != null) {
                    // Went out of reach: they did not "ignore" anything, not judged.
                    far.open = false;
                    far.offTicks = 0;
                }
                continue;
            }
            boolean wellInRange = farthest <= range - 0.2;

            // On: the ray enters AT LEAST one candidate (expanded by
            // onMargin) within reach. Outside: the ray misses ALL the
            // candidates expanded by offMargin. The expansion is a cube, which
            // contains the sphere: "misses the cube" implies "at least
            // offMargin away", so the test is a bit stricter than necessary
            // (on the right side) and costs a tenth.
            boolean on = false;
            boolean clearlyOff = true;
            boolean nearHit = false;
            for (double eye : eyes) {
                double oy = eyeY + eye;
                for (double[] box : boxes) {
                    double t = HitRaycast.rayBoxEntry(eyeX, oy, eyeZ, look[0], look[1], look[2], grow(box, lenient));
                    if (t >= 0.0 && t <= range) {
                        on = true;
                    }
                    if (clearlyOff) {
                        double u = HitRaycast.rayBoxEntry(eyeX, oy, eyeZ, look[0], look[1], look[2], grow(box, offMargin));
                        if (u >= 0.0 && u <= range + offMargin) {
                            clearlyOff = false;
                        }
                    }
                    if (swingMissed && !nearHit) {
                        double v = HitRaycast.rayBoxEntry(eyeX, oy, eyeZ, look[0], look[1], look[2], grow(box, nearMiss));
                        if (v >= 0.0 && v <= range + nearMiss) {
                            nearHit = true;
                        }
                    }
                }
            }

            State state = states.computeIfAbsent(id, k -> new State());

            // 1) does an open opportunity close?
            if (state.open) {
                if (attacked == id) {
                    record((int) (tick - state.entryTick));
                    state.open = false;
                } else if (attacked != NONE || swingMissed) {
                    // Hit on someone else, or empty swing with the crosshair "on"
                    // (a block in between, or our model is off): not
                    // judged.
                    state.open = false;
                } else if (clearlyOff || tick - state.entryTick >= ignoreTicks) {
                    // Graze of one or two ticks: nobody, not even a very fast
                    // human, could have reacted. It says nothing: discarded.
                    if (tick - state.entryTick >= (int) setting("minOnTicks", 3.0)) {
                        record(-1);
                    }
                    state.open = false;
                }
            } else if (on && state.offTicks >= minOff && charged && wellInRange) {
                // 2) new opportunity: the crosshair enters now.
                if (attacked == id) {
                    record(0);
                } else if (attacked == NONE && !swingMissed) {
                    state.open = true;
                    state.entryTick = tick;
                }
            }

            // 3) the "outside" counter for the next tick
            if (clearlyOff && wellInRange) {
                state.offTicks++;
            } else if (!clearlyOff) {
                state.offTicks = 0;
            } else {
                // out of reach: the entry would not be due to the aim
                state.offTicks = 0;
            }

            // Empty swing with the crosshair near this opponent.
            if (swingMissed && !nearMissCounted && nearHit && !on) {
                nearMisses++;
                nearMissTotal++;
                nearMissCounted = true;
            }
        }
        evaluate();
    }

    /** Ticks between the entry and the hit; -1 = opportunity ignored. */
    private void record(int delay) {
        String outcome;
        if (delay < 0) {
            ignored++;
            outcome = dev.prisma.ac.gui.Lang.t("&aignorata", "&aignored");
        } else if (delay <= (int) setting("instantTicks", 2.0)) {
            instant++;
            outcome = dev.prisma.ac.gui.Lang.t("&cistantanea (", "&cinstant (") + delay + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)");
        } else {
            late++;
            outcome = dev.prisma.ac.gui.Lang.t("&ain ritardo (", "&adelayed (") + delay + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)");
        }
        int slot = delay < 0 ? HISTOGRAM.length - 1 : Math.min(delay, HISTOGRAM.length - 2);
        histogram[slot]++;
        data.debug(dev.prisma.ac.gui.Lang.t("&7triggerbot occasione: ", "&7triggerbot opportunity: ") + outcome
                + " &8(" + instant + "/" + late + "/" + ignored + dev.prisma.ac.gui.Lang.t(", swing vicini ", ", near misses ") + nearMisses + ")");
    }

    private static final int[] HISTOGRAM = new int[12];
    /** Delays measured since startup: 0..9 ticks, 10 = 10+, 11 = ignored. For the bench. */
    private final int[] histogram = new int[HISTOGRAM.length];

    private int nearMissTotal;

    /** Near-miss empty swings since startup (bench). */
    public int getNearMissTotal() {
        return nearMissTotal;
    }

    public int[] getHistogram() {
        return histogram.clone();
    }

    private void evaluate() {
        int total = instant + late + ignored;
        int size = (int) setting("sampleSize", 12.0);
        if (total < size) {
            return;
        }
        double ratio = instant / (double) total;
        if (ratio >= setting("instantRatio", 0.75) && nearMisses <= (int) setting("maxNearMisses", 2.0)) {
            increaseBuffer(1.0, setting("maxBuffer", 1.5), "A: " + instant + "/" + total
                    + dev.prisma.ac.gui.Lang.t(" colpi nel tick in cui il mirino entra nella hitbox, ", " hits on the tick the crosshair enters the hitbox, ") + nearMisses
                    + dev.prisma.ac.gui.Lang.t(" swing a vuoto vicini", " near-miss air swings"));
        } else {
            decreaseBuffer(setting("reward", 0.5));
        }
        instant = 0;
        late = 0;
        ignored = 0;
        nearMisses = 0;
    }

    private static double[] grow(double[] b, double m) {
        return new double[]{b[0] - m, b[1] - m, b[2] - m, b[3] + m, b[4] + m, b[5] + m};
    }

    private static double distanceToBox(double x, double y, double z, double[] b) {
        double ex = Math.max(Math.max(b[0] - x, 0.0), x - b[3]);
        double ey = Math.max(Math.max(b[1] - y, 0.0), y - b[4]);
        double ez = Math.max(Math.max(b[2] - z, 0.0), z - b[5]);
        return Math.sqrt(ex * ex + ey * ey + ez * ez);
    }

    /** For /prisma info and the bench: {instant, late, ignored, near-miss swings}. */
    public int[] getSample() {
        return new int[]{instant, late, ignored, nearMisses};
    }

    /** The cooldown (in ticks) is client data: the tests need it too. */
    public long getLastResetTick() {
        return lastResetTick;
    }
}
