package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;

/**
 * CHECK - Clutch: automatic saves from falls (AutoMLG).
 *
 * <h3>What it catches</h3>
 * A module that, while the player falls, turns the view onto the floor and clicks the water bucket (or another clutch
 * item) by itself in the first tick in which the floor is in reach, then turns the view back. The save is a real
 * vanilla click, so the physics and the place checks see nothing.
 *
 * <h3>How</h3>
 * A save is the last click of a fall while descending, at most {@code 6} ticks before the landing, in a fall of at
 * least {@code minFall} blocks, with a clutch item in the main hand. It is judged two ticks after the landing:
 * <ul>
 *   <li><b>snap</b>: the pitch reaches {@code minPitch} with a jump of {@code minJump} or more in one tick (or two
 *       ticks, always down), from a view that was still in the tick before (within {@code calm});</li>
 *   <li><b>back</b>: in the next two ticks the pitch goes up again by {@code backJump} or more;</li>
 *   <li><b>one click</b>: no other click since the start of the fall;</li>
 *   <li><b>first tick</b>: the click falls in the first tick in which the floor is in reach (the eyes at most the
 *       block interaction range above it), when the useful window is at least 3 ticks long;</li>
 *   <li><b>pickup</b>: another click within two ticks of the landing, looking down ({@code minPitch}) with the
 *       view at least {@code minJump} higher in the two ticks before the save or since (a module that turns in
 *       two ticks may not come all the way back up in between).</li>
 * </ul>
 * A hand lowers the view over several ticks, with a bell-shaped speed, and keeps it on the floor until the pickup.
 * Robotic = snap and back and at least {@code minSigns} of the other three. Out of the last {@code window} saves,
 * {@code minRobotic} robotic make a flag, and the window starts over. A fall braked before the floor (existing water,
 * webs, ladders) is not judged, nor a click out of reach. Only clients with the tick end (1.21.2+), not Bedrock: the
 * tick end is the clock. Rotations hidden inside one tick are the job of {@code multirotation}. Alerts and punishments
 * are off by default.
 */
public final class ClutchCheck extends Check {

    /** ticks of history (a power of two) */
    private static final int H = 64;
    private static final int M = H - 1;
    /** the click is at most this many ticks before the landing */
    private static final int MAX_AFTER = 6;
    /** the first-tick sign counts only with a useful window at least this long */
    private static final int MIN_WINDOW = 3;
    /** ticks after the landing in which a click is an immediate pickup (the save is judged after them) */
    private static final int PICKUP_TICKS = 2;
    private static final double EYE = 1.62;

    private final double[] ys = new double[H];
    private final float[] pitch = new float[H];
    private final boolean[] ground = new boolean[H];
    private final boolean[] click = new boolean[H];
    private final boolean[] held = new boolean[H];
    /** number of ticks recorded (the next tick's index) */
    private long tick;

    private int usesNow;
    private double yNow = Double.NaN;
    private boolean groundNow = true;

    private boolean falling;
    /** a fall with a vehicle, gliding, flight, a vertical effect or a teleport: not judged until the ground */
    private boolean spoiled;
    private long airStart;
    private double peakY;
    private int clicksInAir;
    private long candidate = -1L;
    private boolean candidateWasted;

    /** a landing waiting for its pickup ticks: the save's click, or -1 */
    private long pendingC = -1L;
    private long pendingL;
    private long pendingStart;
    private boolean pendingWasted;

    private final boolean[] saves = new boolean[16];
    private int saveNext;

    /**
     * Bench only: every judged save {robotic, snap, back, one click, first tick, pickup, useful window in ticks,
     * click tick minus the first useful tick, flagged now} (booleans as 0/1).
     */
    public static volatile java.util.function.Consumer<int[]> testEvents;

    public ClutchCheck(PlayerData data) {
        super(data, "Movement", "clutch");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        yNow = update.getY();
        groundNow = update.isOnGround();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.USE) {
            usesNow++;
        } else if (signal.getType() == PacketSignal.Type.TICK_END) {
            commit();
        }
    }

    private static int idx(long t) {
        return (int) (t & M);
    }

    private void commit() {
        boolean clicked = usesNow > 0;
        usesNow = 0;
        if (Double.isNaN(yNow) || !isEnabled() || data.isBedrockClient()) {
            return;
        }
        long i = tick++;
        int k = idx(i);
        MovementContext ctx = data.getContext();
        ys[k] = yNow;
        ground[k] = groundNow;
        pitch[k] = data.getRotation().getY();
        click[k] = clicked;
        held[k] = clutchItem(ctx.heldItemType);
        if (data.isInVehicle() || data.isGliding() || data.isGlidingPacket() || data.canFlyLegitimately()
                || data.hasVerticalEffect() || data.recentlyTeleported() || data.isSpectator() || ctx.creative) {
            spoiled = true;
            falling = false;
            candidate = -1L;
            pendingC = -1L;
            return;
        }
        if (pendingC >= 0L && i >= pendingL + PICKUP_TICKS) {
            long c = pendingC;
            pendingC = -1L;
            judge(c, ctx);
        }
        step(i);
    }

    /** The fall's state: start, peak, clicks, landing. */
    private void step(long i) {
        int k = idx(i);
        boolean g = ground[k];
        if (spoiled) {
            spoiled = !g;
            return;
        }
        if (!falling) {
            if (g || i < 1L) {
                return;
            }
            falling = true;
            airStart = i;
            peakY = ys[idx(i - 1L)];
            clicksInAir = 0;
            candidate = -1L;
        }
        peakY = Math.max(peakY, ys[k]);
        if (click[k]) {
            // the click comes before the tick's movement: what counts is the motion of the tick before
            if (i >= 2L && ys[idx(i - 1L)] < ys[idx(i - 2L)] - 1.0e-4) {
                candidate = i;
                candidateWasted = clicksInAir > 0;
            }
            clicksInAir++;
        }
        if (g) {
            falling = false;
            if (candidate >= 0L && i - candidate <= MAX_AFTER && candidate >= 4L && i - airStart < H - 8
                    && peakY - ys[k] >= setting("minFall", 4.0)) {
                pendingC = candidate;
                pendingL = i;
                pendingStart = airStart;
                pendingWasted = candidateWasted;
            }
        }
    }

    private void judge(long c, MovementContext ctx) {
        long landing = pendingL;
        long end = landing + PICKUP_TICKS;
        double floor = ys[idx(landing)];
        double reach = ctx.attrBlockRange > 0.0 ? ctx.attrBlockRange : 4.5;
        if (!reachable(c, floor, reach)) {
            return;
        }
        // a fall braked before the floor (existing water, webs, ladders, a hit): in free fall the drop per tick only
        // grows, and the save's own water brakes only the landing tick
        for (long t = pendingStart + 1L; t < landing; t++) {
            if (drop(t) < drop(t - 1L) - 0.05) {
                return;
            }
        }
        boolean item = false;
        for (long t = c - 2L; t <= end; t++) {
            item |= held[idx(t)];
        }
        if (!item) {
            return;
        }
        long first = c;
        while (first - 1L >= pendingStart && reachable(first - 1L, floor, reach)) {
            first--;
        }
        int usefulWindow = (int) (landing - first + 1L);
        double minPitch = setting("minPitch", 70.0);
        double minJump = setting("minJump", 40.0);
        boolean snap = jumpDown(c, minPitch, minJump, setting("calm", 5.0));
        float atClick = pitch[idx(c)];
        boolean back = atClick - Math.min(pitch[idx(c + 1L)], pitch[idx(c + 2L)]) >= setting("backJump", 30.0);
        boolean oneClick = !pendingWasted;
        boolean firstTick = first > pendingStart && usefulWindow >= MIN_WINDOW && c == first;
        boolean pickup = false;
        for (long p = landing + 1L; p <= end; p++) {
            float at = pitch[idx(p)];
            float low = at;
            for (long q = c - 2L; q < p; q++) {
                low = Math.min(low, pitch[idx(q)]);
            }
            pickup |= click[idx(p)] && at >= minPitch && at - low >= minJump;
        }
        int signs = (oneClick ? 1 : 0) + (firstTick ? 1 : 0) + (pickup ? 1 : 0);
        boolean robotic = snap && back && signs >= (int) setting("minSigns", 2.0);
        int n = window();
        saves[saveNext % n] = robotic;
        saveNext = (saveNext + 1) % n;
        int count = 0;
        for (int s = 0; s < n; s++) {
            count += saves[s] ? 1 : 0;
        }
        boolean flagged = count >= (int) setting("minRobotic", 3.0);
        if (flagged) {
            increaseBuffer(1.0, 0.5, "AutoMLG: " + Lang.t("vista a scatto sul pavimento e ritorno subito dopo il clic",
                    "view snapped onto the floor and back right after the click") + " (" + count + "/" + n + ")");
            java.util.Arrays.fill(saves, false);
            saveNext = 0;
        }
        java.util.function.Consumer<int[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new int[]{robotic ? 1 : 0, snap ? 1 : 0, back ? 1 : 0, oneClick ? 1 : 0, firstTick ? 1 : 0,
                    pickup ? 1 : 0, usefulWindow, (int) (c - first), flagged ? 1 : 0});
        }
    }

    /** A click in tick t happens at the position after tick t - 1: the eyes within reach of the floor. */
    private boolean reachable(long t, double floor, double reach) {
        return ys[idx(t - 1L)] + EYE - floor <= reach;
    }

    /** Blocks fallen in tick t. */
    private double drop(long t) {
        return ys[idx(t - 1L)] - ys[idx(t)];
    }

    /** The pitch reaches minPitch with a jump of minJump in one or two ticks (down both times) from a still view. */
    private boolean jumpDown(long c, double minPitch, double minJump, double calm) {
        float at = pitch[idx(c)];
        if (at < minPitch) {
            return false;
        }
        for (int k = 1; k <= 2; k++) {
            float before = pitch[idx(c - k)];
            if (at - before < minJump || Math.abs(before - pitch[idx(c - k - 1L)]) > calm) {
                continue;
            }
            if (k == 2 && pitch[idx(c - 1L)] < before) {
                continue;
            }
            return true;
        }
        return false;
    }

    private int window() {
        return Math.max(2, Math.min(saves.length, (int) setting("window", 5.0)));
    }

    /** Items that save from a fall when placed or used on the floor (main hand, Bukkit-style names). */
    static boolean clutchItem(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "WATER_BUCKET":
            case "BUCKET":
            case "POWDER_SNOW_BUCKET":
            case "COBWEB":
            case "SLIME_BLOCK":
            case "HAY_BLOCK":
            case "HONEY_BLOCK":
            case "LADDER":
            case "VINE":
            case "TWISTING_VINES":
            case "SCAFFOLDING":
                return true;
            default:
                return type.endsWith("_BOAT") || type.endsWith("_RAFT");
        }
    }
}
