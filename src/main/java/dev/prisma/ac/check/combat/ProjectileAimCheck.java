package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

import java.util.Arrays;
import java.util.List;

/**
 * CHECK - ballistic aim.
 *
 * <p>A bow, crossbow, trident or thrown item (snowball, egg, ender pearl) leaves along the rotation the server
 * holds at the shot, with a known speed, gravity and drag. A ballistic aimbot sends the rotation that is the exact
 * solution of that trajectory: the arc that lands on the target where the target will be when the projectile
 * arrives, from the target's own velocity. A hand gets close to it, never on it shot after shot: the lead is guessed
 * by eye, and the arc is learned, not computed.
 *
 * <h3>The trajectory (Minecraft 1.21.11, read in the server jar)</h3>
 * Each tick the projectile's velocity is multiplied by r = 0.99 (drag) and loses g on y (0.05 for arrows and
 * tridents, 0.03 for thrown items). Arrows move first and then apply drag and gravity; thrown items apply gravity and
 * drag first and then move (older versions moved first for both: both orders are tried). The position after n ticks
 * is then linear in the initial velocity w0, with S(n) = (1 - r^n) / (1 - r):
 * <ul>
 *   <li>move first: p(n) = w0 S(n) - g y (n - S(n)) / (1 - r);</li>
 *   <li>gravity first: p(n) = w0 r S(n) - g y r (n + 1 - S(n + 1)) / (1 - r).</li>
 * </ul>
 * The horizontal distance fixes n for a launch angle; the low arc is the first angle above the straight line where
 * the height reaches the target (scan, then bisection). The launch point is the eyes minus 0.1; w0 is the view
 * direction times the speed (bow at full draw 3.0, crossbow 3.15, trident 2.5, thrown 1.5), plus the shooter's own
 * movement (vertical only off the ground; crossbows do not add it, so with and without are both tried). The lead
 * moves the aimed point by the target's velocity times the flight time, solved again three times.
 *
 * <h3>When the server's rotation is the shot</h3>
 * <ul>
 *   <li>Bow and trident: on the release (the server shoots with the rotation it holds, the previous tick's).</li>
 *   <li>Crossbow (loaded) and thrown items: on the use. From 1.21 (protocol 767) the use packet carries the rotation,
 *       which is the same one the tick's movement packet sends: it is judged at the tick end. Before, the server's
 *       rotation at the use is the shot (1.17+ resends it just before).</li>
 * </ul>
 * Only full-draw bows are judged (a partial draw changes the speed), only targets between {@code minDistance} and
 * {@code maxDistance} blocks, only a shot whose nearest target within 25 degrees is clearly the aimed one (no second
 * target nearly as close to its arc, best error within {@code maxShotError}).
 *
 * <h3>The signals</h3>
 * <ul>
 *   <li><b>A - exact lead</b>: for every shot, the error of the rotation against 420 solutions: target position as
 *       displayed 0-2 ticks ago (early and late candidate of the view), lead from the velocity over 1, 3 or 5 ticks
 *       (horizontal or 3D), with or without the shooter's movement, the two orders, five heights on the box. Over a
 *       window of {@code shots} shots where the lead matters (at least {@code minLead} degrees) and the target's
 *       motion changed in the last 7 ticks (the lead over the last 3 ticks at least {@code minChange} degrees from
 *       the lead over the 3 before: on a steady line a good hand learns the lead as well), the ONE solution
 *       with the smallest median error is chosen, and the NEXT window is judged on that same solution: suspicious
 *       when its median there is within {@code maxError}. One solution for the whole window, so a hand cannot pick
 *       the best one shot by shot; chosen in one window and judged in the next, so picking the best of the 360
 *       with lead does not lower the error by itself. An aimbot's algorithm stays the same from window to window,
 *       the solution that best fits a hand changes. The solutions without lead are left out: a player with a
 *       trajectory mod, or a precise one on a still target, can put the arc on the target; only a computed lead
 *       lands on the exact point ahead.</li>
 *   <li><b>B - new direction at once</b>: shots fired 1-3 ticks after the target changed velocity (by at least
 *       0.12 blocks per tick, the two leads at least 3 degrees apart in yaw, the new one at least
 *       {@code minFlipGap} away from no lead): the yaw is within {@code maxFlipError} of the lead with the NEW
 *       velocity, and at least {@code minFlipGap} closer to it than to the old one. A hand still leads with the old
 *       velocity for its reaction time; an aimbot reading the velocity of the last tick switches at once. Windows of
 *       {@code flipShots} such shots, suspicious from {@code minFlips}.</li>
 * </ul>
 * Not caught by design: an aimbot that does not lead (indistinguishable from a trajectory mod), and shots at a
 * still target or at one running in a straight line. A bow fight at range is rare and slow: alerts start at 0,
 * flags go to the flag log.
 */
public final class ProjectileAimCheck extends Check {

    // ---- projectiles ----
    private static final int NONE = 0;
    private static final int BOW = 1;
    private static final int CROSSBOW = 2;
    private static final int TRIDENT = 3;
    private static final int THROWN = 4;
    private static final int PEARL = 5;

    private static final double DRAG = 0.99;
    private static final double LN_DRAG = Math.log(DRAG);

    // ---- the solutions tried on every shot ----
    private static final int AGES = 3;
    private static final int LEADS = 7;
    private static final double[] HEIGHTS = {0.1, 0.3, 0.5, 0.7, 0.9};
    /** Positions needed: ages 0..7 (lead over 5 ticks from age 2, old velocity of B from age 1). */
    private static final int MAX_AGE = 7;
    public static final int VARIANTS = AGES * LEADS * 2 * 2 * HEIGHTS.length;
    private static final String[] LEAD_NAMES = {"-", "v1", "v1 3D", "v3", "v3 3D", "v5", "v5 3D"};

    private static final double SCAN_STEP = Math.toRadians(2.0);
    private static final double MAX_THETA = Math.toRadians(80.0);
    private static final int MAX_TARGETS = 3;

    private final ClientEntityView view;

    // ---- use state ----
    private long lastUseItemSeen;
    private int usingKind = NONE;
    private long useStartTick;
    private long useStartMs;
    private boolean crossbowLoaded;
    private long lastPearlMs = Long.MIN_VALUE / 2;
    private long lastSlotChangeMs = Long.MIN_VALUE / 2;

    // ---- shooter position at the last two tick ends (its movement) ----
    private final double[] endX = new double[2];
    private final double[] endY = new double[2];
    private final double[] endZ = new double[2];
    private int ends;

    // ---- a use judged at the tick end (1.21+) ----
    private boolean pending;
    private final Shot pendingShot = new Shot();
    private final Shot shot = new Shot();

    // ---- A ----
    private double[][] window = new double[8][VARIANTS];
    private int windowShots;
    /** The solution that fit the last window best, judged on the next one (-1 none yet). */
    private int chosen = -1;

    // ---- B ----
    private int flipShots;
    private int flipHits;

    private final double[] score = new double[2];

    // ---- scratch ----
    private final double[] px = new double[2 * (MAX_AGE + 1)];
    private final double[] py = new double[2 * (MAX_AGE + 1)];
    private final double[] pz = new double[2 * (MAX_AGE + 1)];
    private final double[] err = new double[VARIANTS];
    private final double[] bestErr = new double[VARIANTS];
    /** The last solution: yaw, pitch (degrees). */
    private final double[] sol = new double[2];
    /** The solver's starting guess: launch angle (radians, NaN if none), flight ticks. */
    private final double[] state = new double[2];

    /** Bench only: debug lines. Stays null in production. */
    public static volatile java.util.function.Consumer<String> testTrace;
    /**
     * Bench only: one array per judged shot, {kind, distance, lead (degrees), best error with lead, best error
     * without lead, counted by A 0/1, flip 0/1, anticipated 0/1, change of the lead (degrees)}. Stays null in
     * production.
     */
    public static volatile java.util.function.Consumer<double[]> testShots;

    /** A shot: where it leaves from, with what, and the shooter's movement. */
    private static final class Shot {
        int kind;
        double x;
        double y;
        double z;
        double ux;
        double uy;
        double uz;

        void copy(Shot o) {
            kind = o.kind;
            x = o.x;
            y = o.y;
            z = o.z;
            ux = o.ux;
            uy = o.uy;
            uz = o.uz;
        }
    }

    public ProjectileAimCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "projectileaim");
        this.view = view;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case USE:
                onUse();
                break;
            case RELEASE_USE:
                onRelease();
                break;
            case SLOT_CHANGE:
                usingKind = NONE;
                crossbowLoaded = false;
                pending = false;
                lastSlotChangeMs = Clock.millis();
                break;
            case TICK_END:
            case PACKET_TICK:
            case LEGACY_TICK:
                if (pending) {
                    pending = false;
                    judgeShot(pendingShot, data.getRotation().getX(), data.getRotation().getY());
                }
                endX[1] = endX[0];
                endY[1] = endY[0];
                endZ[1] = endZ[0];
                endX[0] = data.getLastX();
                endY[0] = data.getLastY();
                endZ[0] = data.getLastZ();
                if (ends < 2) {
                    ends++;
                }
                break;
            default:
                break;
        }
    }

    // =====================================================================
    //  use and release
    // =====================================================================

    private void onUse() {
        // the USE signal also comes from block placements and entity interactions: only USE_ITEM moves this time
        long at = data.getLastUseItemAt();
        if (at == lastUseItemSeen) {
            return;
        }
        lastUseItemSeen = at;
        long now = Clock.millis();
        int kind = kindOf(data.getContext().heldItemType);
        switch (kind) {
            case BOW:
            case TRIDENT:
                startUse(kind, now);
                break;
            case CROSSBOW:
                if (crossbowLoaded) {
                    crossbowLoaded = false;
                    usingKind = NONE;
                    shotAtUse(CROSSBOW, now);
                } else {
                    startUse(kind, now);
                }
                break;
            case PEARL:
                // the client sends the use even during the 20-tick cooldown: those do not throw
                if (now - lastPearlMs < 1000L) {
                    return;
                }
                lastPearlMs = now;
                shotAtUse(THROWN, now);
                break;
            case THROWN:
                shotAtUse(THROWN, now);
                break;
            default:
                usingKind = NONE;
                break;
        }
    }

    private void startUse(int kind, long now) {
        usingKind = kind;
        useStartTick = data.getClientTick();
        useStartMs = now;
    }

    private void onRelease() {
        int kind = usingKind;
        usingKind = NONE;
        if (kind == NONE || !kindStillHeld(kind)) {
            return;
        }
        long ticks = data.getClientTick() - useStartTick;
        long ms = Clock.millis() - useStartMs;
        switch (kind) {
            case BOW: {
                // full draw only (20 ticks; one more for the timing of the packets)
                boolean full = data.supportsTickEnd() && data.isModernClient() ? ticks >= 21
                        : ms >= 1150L && (!data.isPacketTickClient() || ticks >= 22);
                if (full) {
                    shotNow(BOW);
                }
                break;
            }
            case TRIDENT:
                if (ticks >= 10 || !data.supportsTickEnd() && ms >= 550L) {
                    shotNow(TRIDENT);
                }
                break;
            case CROSSBOW:
                // released after a full charge (25 ticks without Quick Charge; with it a shorter release may load,
                // but a shorter one without it does not): loaded, the shot is the next use
                if (ticks >= 25 || !data.supportsTickEnd() && ms >= 1300L) {
                    crossbowLoaded = true;
                }
                break;
            default:
                break;
        }
    }

    private boolean kindStillHeld(int kind) {
        return kindOf(data.getContext().heldItemType) == kind;
    }

    private void shotAtUse(int kind, long now) {
        if (!fill(shot, kind)) {
            return;
        }
        int protocol = data.getClientProtocol();
        if (protocol < 0 || protocol >= 767) {
            // 1.21+: the rotation of the use is the one the tick's movement packet carries
            pendingShot.copy(shot);
            pending = true;
            return;
        }
        judgeShot(shot, data.getRotation().getX(), data.getRotation().getY());
    }

    private void shotNow(int kind) {
        if (fill(shot, kind)) {
            judgeShot(shot, data.getRotation().getX(), data.getRotation().getY());
        }
    }

    /** The launch point and the shooter's movement, as the server holds them now. */
    private boolean fill(Shot s, int kind) {
        if (!judgeable()) {
            return false;
        }
        long now = Clock.millis();
        long changed = data.getContext().heldItemChangedAt;
        if (now - changed < 300L || now - lastSlotChangeMs < 300L) {
            return false;
        }
        s.kind = kind;
        s.x = data.getLastX();
        s.y = data.getLastY() + eyeHeight() - 0.1;
        s.z = data.getLastZ();
        if (ends >= 2) {
            s.ux = endX[0] - endX[1];
            s.uy = data.isOnGround() ? 0.0 : endY[0] - endY[1];
            s.uz = endZ[0] - endZ[1];
            // a teleport or a respawn is not a movement
            if (Math.abs(s.ux) > 1.5 || Math.abs(s.uy) > 1.5 || Math.abs(s.uz) > 1.5) {
                s.ux = 0.0;
                s.uy = 0.0;
                s.uz = 0.0;
            }
        } else {
            s.ux = 0.0;
            s.uy = 0.0;
            s.uz = 0.0;
        }
        return true;
    }

    private boolean judgeable() {
        if (!isEnabled() || data.isBedrockClient() || !view.isAcking()) {
            return false;
        }
        return !(data.viewTurnedByServer() || data.isInVehicle() || data.isGliding() || data.isSpectator()
                || data.getContext().riptiding);
    }

    private double eyeHeight() {
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        return (data.getContext().packetSneaking ? 1.27 : 1.62) * scale;
    }

    private static int kindOf(String item) {
        if (item == null) {
            return NONE;
        }
        switch (item) {
            case "BOW":
                return BOW;
            case "CROSSBOW":
                return CROSSBOW;
            case "TRIDENT":
                return TRIDENT;
            case "SNOWBALL":
            case "EGG":
            case "BLUE_EGG":
            case "BROWN_EGG":
                return THROWN;
            case "ENDER_PEARL":
                return PEARL;
            default:
                return NONE;
        }
    }

    private static double speedOf(int kind) {
        switch (kind) {
            case BOW:
                return 3.0;
            case CROSSBOW:
                return 3.15;
            case TRIDENT:
                return 2.5;
            default:
                return 1.5;
        }
    }

    private static double gravityOf(int kind) {
        return kind == THROWN ? 0.03 : 0.05;
    }

    // =====================================================================
    //  the shot
    // =====================================================================

    private void judgeShot(Shot s, float yaw, float pitch) {
        if (Math.abs(pitch) > 85f) {
            return;
        }
        double maxDistance = s.kind == THROWN ? setting("maxThrownDistance", 50.0) : setting("maxDistance", 80.0);
        double minDistance = setting("minDistance", 15.0);
        double v = speedOf(s.kind);
        double g = gravityOf(s.kind);
        double cosPitch = Math.cos(Math.toRadians(pitch));
        int self = data.getEntityId();

        // the targets in front of the shot, ranked by the error against the plain arc (no lead, centre, now)
        boolean gravityFirst = s.kind == THROWN;
        double[] st = state;
        int[] ids = new int[MAX_TARGETS];
        double[] quick = new double[MAX_TARGETS];
        double[] heights = new double[MAX_TARGETS];
        int found = 0;
        for (int id : view.ids()) {
            if (id == self) {
                continue;
            }
            double[] shown = view.displayCenter(id);
            double[] dims = shown == null ? null : view.boxDims(id);
            if (dims == null) {
                continue;
            }
            double dx = shown[0] - s.x;
            double dz = shown[2] - s.z;
            double distance = Math.hypot(dx, dz);
            if (distance < minDistance || distance > maxDistance
                    || Math.abs(wrap(bearing(dx, dz) - yaw)) > 25.0) {
                continue;
            }
            px[0] = shown[0];
            py[0] = shown[1];
            pz[0] = shown[2];
            st[0] = Double.NaN;
            st[1] = 0.0;
            if (!solveAim(s, v, g, 0, 0, 0.0, 0.0, 0.0, 0.5 * dims[1], false, gravityFirst, st)) {
                continue;
            }
            double gap = Math.hypot(wrap(yaw - sol[0]) * cosPitch, pitch - sol[1]);
            if (gap > 16.0) {
                continue;
            }
            int at = found;
            while (at > 0 && quick[at - 1] > gap) {
                at--;
            }
            if (at >= MAX_TARGETS) {
                continue;
            }
            for (int k = Math.min(found, MAX_TARGETS - 1); k > at; k--) {
                ids[k] = ids[k - 1];
                quick[k] = quick[k - 1];
                heights[k] = heights[k - 1];
            }
            ids[at] = id;
            quick[at] = gap;
            heights[at] = dims[1];
            if (found < MAX_TARGETS) {
                found++;
            }
        }
        if (found == 0) {
            return;
        }

        int bestId = Integer.MIN_VALUE;
        double best = Double.MAX_VALUE;
        double second = Double.MAX_VALUE;
        double bestHeight = 0.0;
        double bestDistance = 0.0;
        for (int k = 0; k < found; k++) {
            int id = ids[k];
            if (!positions(id)) {
                continue;
            }
            computeErrors(s, v, g, heights[k], yaw, pitch, cosPitch, err);
            double min = Double.MAX_VALUE;
            for (double e : err) {
                min = Math.min(min, e);
            }
            if (min < best) {
                second = best;
                best = min;
                bestId = id;
                bestHeight = heights[k];
                bestDistance = Math.hypot(px[0] - s.x, pz[0] - s.z);
                System.arraycopy(err, 0, bestErr, 0, VARIANTS);
            } else if (min < second) {
                second = min;
            }
        }
        if (bestId == Integer.MIN_VALUE || best > setting("maxShotError", 6.0)) {
            // not aimed at an entity (a travel pearl, a shot at a block)
            return;
        }
        if (second < Math.max(setting("ambiguity", 2.0), best * 3.0)) {
            return;
        }
        // the best target's positions again (the loop may have left another one in the arrays)
        if (!positions(bestId)) {
            return;
        }

        // how much the lead matters: no lead against the lead over 3 ticks, now, centre of the box. And how much the
        // target's motion changed: that lead against the lead over the 3 ticks before (ages 4-7). On a steady line
        // the two agree and a good hand learns the lead as well; only after a change does the exact point ahead
        // move faster than a hand can follow
        double lead = 0.0;
        double change = 0.0;
        st[0] = Double.NaN;
        st[1] = 0.0;
        if (solveAim(s, v, g, 0, 0, 0.0, 0.0, 0.0, 0.5 * bestHeight, false, gravityFirst, st)) {
            double noneYaw = sol[0];
            double nonePitch = sol[1];
            double cos = Math.cos(Math.toRadians(nonePitch));
            if (solveAim(s, v, g, 0, 0, (px[0] - px[3]) / 3.0, (py[0] - py[3]) / 3.0, (pz[0] - pz[3]) / 3.0,
                    0.5 * bestHeight, false, gravityFirst, st)) {
                lead = Math.hypot(wrap(noneYaw - sol[0]) * cos, nonePitch - sol[1]);
                double nowYaw = sol[0];
                double nowPitch = sol[1];
                if (solveAim(s, v, g, 0, 0, (px[4] - px[7]) / 3.0, (py[4] - py[7]) / 3.0, (pz[4] - pz[7]) / 3.0,
                        0.5 * bestHeight, false, gravityFirst, st)) {
                    change = Math.hypot(wrap(nowYaw - sol[0]) * cos, nowPitch - sol[1]);
                }
            }
        }
        boolean moving = lead >= setting("minLead", 1.5) && change >= setting("minChange", 1.0);

        double withLead = Double.MAX_VALUE;
        double withoutLead = Double.MAX_VALUE;
        for (int i = 0; i < VARIANTS; i++) {
            if (leadOf(i) == 0) {
                withoutLead = Math.min(withoutLead, bestErr[i]);
            } else {
                withLead = Math.min(withLead, bestErr[i]);
            }
        }

        int flip = judgeFlip(s, v, g, bestHeight, yaw);

        java.util.function.Consumer<double[]> shots = testShots;
        if (shots != null) {
            shots.accept(new double[]{s.kind, bestDistance, lead, withLead, withoutLead, moving ? 1 : 0,
                    flip >= 0 ? 1 : 0, flip > 0 ? 1 : 0, change});
        }
        if (moving) {
            addToWindow();
        }
    }

    /**
     * The target's display positions, ages 0..7, early candidate at index age, late at MAX_AGE + 1 + age.
     * False if the view does not hold all of them.
     */
    private boolean positions(int id) {
        double[] shown = view.displayCenter(id);
        if (shown == null) {
            return false;
        }
        int late = MAX_AGE + 1;
        px[0] = shown[0];
        py[0] = shown[1];
        pz[0] = shown[2];
        px[late] = shown[4];
        py[late] = shown[5];
        pz[late] = shown[6];
        List<double[]> boxes = view.staleBoxes(id, 1, MAX_AGE);
        if (boxes.size() < 2 * MAX_AGE) {
            return false;
        }
        boolean[] have = new boolean[MAX_AGE + 1];
        for (int k = 0; k + 1 < boxes.size(); k += 2) {
            // each age: the late box, then the early one
            double[] l = boxes.get(k);
            double[] e = boxes.get(k + 1);
            int age = (int) l[0];
            if (age < 1 || age > MAX_AGE || (int) e[0] != age) {
                continue;
            }
            px[late + age] = (l[1] + l[4]) / 2.0;
            py[late + age] = l[2];
            pz[late + age] = (l[3] + l[6]) / 2.0;
            px[age] = (e[1] + e[4]) / 2.0;
            py[age] = e[2];
            pz[age] = (e[3] + e[6]) / 2.0;
            have[age] = true;
        }
        for (int age = 1; age <= MAX_AGE; age++) {
            if (!have[age]) {
                return false;
            }
        }
        return true;
    }

    private static int index(int age, int lead, int shooter, int order, int height) {
        return (((age * LEADS + lead) * 2 + shooter) * 2 + order) * HEIGHTS.length + height;
    }

    private static int leadOf(int index) {
        return (index / (HEIGHTS.length * 4)) % LEADS;
    }

    /** The error of the shot's rotation (degrees on the sphere) against every solution, best of the two candidates. */
    private void computeErrors(Shot s, double v, double g, double boxHeight, float yaw, float pitch, double cosPitch,
                               double[] out) {
        Arrays.fill(out, Double.MAX_VALUE);
        boolean still = s.ux == 0.0 && s.uy == 0.0 && s.uz == 0.0;
        double[] st = state;
        st[0] = Double.NaN;
        st[1] = 0.0;
        for (int c = 0; c < 2; c++) {
            int base = c == 0 ? 0 : MAX_AGE + 1;
            for (int a = 0; a < AGES; a++) {
                for (int l = 0; l < LEADS; l++) {
                    int span = l == 0 ? 0 : (l <= 2 ? 1 : (l <= 4 ? 3 : 5));
                    double vx = 0.0;
                    double vy = 0.0;
                    double vz = 0.0;
                    if (span > 0) {
                        vx = (px[base + a] - px[base + a + span]) / span;
                        vz = (pz[base + a] - pz[base + a + span]) / span;
                        if (l % 2 == 0) {
                            vy = (py[base + a] - py[base + a + span]) / span;
                        }
                    }
                    for (int sh = 0; sh < (still ? 1 : 2); sh++) {
                        for (int o = 0; o < 2; o++) {
                            for (int h = 0; h < HEIGHTS.length; h++) {
                                if (!solveAim(s, v, g, base, a, vx, vy, vz, HEIGHTS[h] * boxHeight, sh == 1, o == 1,
                                        st)) {
                                    st[0] = Double.NaN;
                                    continue;
                                }
                                double e = Math.hypot(wrap(yaw - sol[0]) * cosPitch, pitch - sol[1]);
                                int i = index(a, l, sh, o, h);
                                if (e < out[i]) {
                                    out[i] = e;
                                }
                            }
                        }
                    }
                    if (still) {
                        // the shooter's movement is zero: the same solutions
                        for (int o = 0; o < 2; o++) {
                            for (int h = 0; h < HEIGHTS.length; h++) {
                                out[index(a, l, 1, o, h)] = out[index(a, l, 0, o, h)];
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The rotation (degrees, Minecraft convention, in {@link #sol}: yaw, pitch) that lands the projectile on the
     * target point at {@code base + age}, raised by {@code lift}, led by the velocity (blocks per tick) for the flight
     * time; false if no low arc reaches it. {@code st} holds the last solution (launch angle, NaN if none, and flight
     * ticks) as the starting guess, and is updated.
     */
    private boolean solveAim(Shot s, double v, double g, int base, int age, double vx, double vy, double vz,
                             double lift, boolean shooter, boolean gravityFirst, double[] st) {
        double tx = px[base + age] - s.x;
        double ty = py[base + age] + lift - s.y;
        double tz = pz[base + age] - s.z;
        boolean moves = shooter && (s.ux != 0.0 || s.uy != 0.0 || s.uz != 0.0);
        boolean iterate = moves || vx != 0.0 || vy != 0.0 || vz != 0.0;
        double t = iterate && st[1] > 0.0 ? st[1] : 0.0;
        double dx = tx;
        double dy = ty;
        double dz = tz;
        for (int it = 0; it < 6; it++) {
            if (t > 0.0) {
                double reach = moves ? (gravityFirst ? DRAG : 1.0) * (1.0 - Math.pow(DRAG, t)) / (1.0 - DRAG) : 0.0;
                dx = tx + vx * t - s.ux * reach;
                dy = ty + vy * t - (moves ? s.uy * reach : 0.0);
                dz = tz + vz * t - s.uz * reach;
            }
            double d = Math.hypot(dx, dz);
            if (d < 1.0 || !lowArc(d, dy, v, g, gravityFirst, st)) {
                return false;
            }
            if (!iterate || Math.abs(st[1] - t) < 0.02) {
                break;
            }
            t = st[1];
        }
        sol[0] = bearing(dx, dz);
        sol[1] = -Math.toDegrees(st[0]);
        return true;
    }

    /**
     * The low arc to horizontal distance {@code d} and height {@code h}: st = {launch angle (radians, up), flight
     * ticks}. Brackets the root around the previous angle in st[0] (or scans up from the straight line), then
     * regula falsi (Illinois).
     *
     * <p>Above the straight line the height reached rises to a maximum and then falls (the high arc, then out of
     * reach): an interval that starts at or above the straight line below the target and ends above it holds exactly
     * the low arc.
     */
    private static boolean lowArc(double d, double h, double v, double g, boolean gravityFirst, double[] st) {
        double line = Math.atan2(h, d);
        double lo = Double.NaN;
        double hi = 0.0;
        double flo = 0.0;
        double fhi = 0.0;
        double guess = st[0];
        if (!Double.isNaN(guess)) {
            for (double w = 0.004; w < 0.05; w *= 3.0) {
                double a = Math.max(line, guess - w);
                double b = guess + w;
                double fa = height(a, d, h, v, g, gravityFirst);
                double fb = height(b, d, h, v, g, gravityFirst);
                if (fa < 0.0 && fb > 0.0) {
                    lo = a;
                    hi = b;
                    flo = fa;
                    fhi = fb;
                    break;
                }
            }
        }
        if (Double.isNaN(lo)) {
            // at the straight line the projectile always passes below (by g B(n))
            double a = line;
            double fa = height(a, d, h, v, g, gravityFirst);
            if (Double.isNaN(fa)) {
                return false;
            }
            while (true) {
                double b = a + SCAN_STEP;
                if (b > MAX_THETA) {
                    return false;
                }
                double fb = height(b, d, h, v, g, gravityFirst);
                if (Double.isNaN(fb)) {
                    return false;
                }
                if (fb > 0.0) {
                    lo = a;
                    hi = b;
                    flo = fa;
                    fhi = fb;
                    break;
                }
                a = b;
                fa = fb;
            }
        }
        double theta = 0.5 * (lo + hi);
        int side = 0;
        for (int k = 0; k < 60; k++) {
            theta = (lo * fhi - hi * flo) / (fhi - flo);
            if (!(theta > lo && theta < hi)) {
                theta = 0.5 * (lo + hi);
            }
            double f = height(theta, d, h, v, g, gravityFirst);
            if (Math.abs(f) < 1e-7 || hi - lo < 1e-10) {
                break;
            }
            if (f > 0.0) {
                hi = theta;
                fhi = f;
                if (side == -1) {
                    flo *= 0.5;
                }
                side = -1;
            } else {
                lo = theta;
                flo = f;
                if (side == 1) {
                    fhi *= 0.5;
                }
                side = 1;
            }
        }
        double ticks = flightTicks(theta, d, v, gravityFirst);
        if (Double.isNaN(ticks)) {
            return false;
        }
        st[0] = theta;
        st[1] = ticks;
        return true;
    }

    /** Ticks to cover the horizontal distance at launch angle theta, NaN if it never does. */
    private static double flightTicks(double theta, double d, double v, boolean gravityFirst) {
        double c = Math.cos(theta);
        if (c < 1e-6) {
            return Double.NaN;
        }
        double rn = 1.0 - (1.0 - DRAG) * d / (v * c * (gravityFirst ? DRAG : 1.0));
        if (rn <= 1e-9) {
            return Double.NaN;
        }
        return Math.log(rn) / LN_DRAG;
    }

    /** How far above the target the projectile passes at launch angle theta (blocks), NaN if it never gets there. */
    private static double height(double theta, double d, double h, double v, double g, boolean gravityFirst) {
        double c = Math.cos(theta);
        if (c < 1e-6) {
            return Double.NaN;
        }
        double rn = 1.0 - (1.0 - DRAG) * d / (v * c * (gravityFirst ? DRAG : 1.0));
        if (rn <= 1e-9) {
            return Double.NaN;
        }
        double n = Math.log(rn) / LN_DRAG;
        double fall;
        if (gravityFirst) {
            double s1 = (1.0 - DRAG * rn) / (1.0 - DRAG);
            fall = DRAG * (n + 1.0 - s1) / (1.0 - DRAG);
        } else {
            double s = (1.0 - rn) / (1.0 - DRAG);
            fall = (n - s) / (1.0 - DRAG);
        }
        // the horizontal part of w0 times A(n) is d, so the vertical part is d tan(theta)
        return d * Math.tan(theta) - g * fall - h;
    }

    // =====================================================================
    //  A - one exact lead for the whole window
    // =====================================================================

    private void addToWindow() {
        int size = Math.max(4, Math.min(32, (int) setting("shots", 8.0)));
        if (window.length != size) {
            window = new double[size][VARIANTS];
            windowShots = 0;
            chosen = -1;
        }
        System.arraycopy(bestErr, 0, window[windowShots], 0, VARIANTS);
        windowShots++;
        if (windowShots < size) {
            return;
        }
        windowShots = 0;
        double best = Double.MAX_VALUE;
        int bestIndex = -1;
        double[] values = new double[size];
        for (int i = 0; i < VARIANTS; i++) {
            if (leadOf(i) == 0) {
                continue;
            }
            double m = median(i, size, values);
            if (m < best) {
                best = m;
                bestIndex = i;
            }
        }
        if (bestIndex < 0) {
            return;
        }
        int previous = chosen;
        chosen = bestIndex;
        double again = previous >= 0 ? median(previous, size, values) : Double.NaN;
        double limit = setting("maxError", 0.30);
        trace(dev.prisma.ac.gui.Lang.t("&7projectileaim A ", "&7projectileaim A ") + size
                + dev.prisma.ac.gui.Lang.t(" tiri, scarto mediano ", " shots, median error ") + MathUtil.round(best, 3)
                + " (" + describe(bestIndex) + ")"
                + (previous >= 0 ? dev.prisma.ac.gui.Lang.t(", con la scelta di prima ", ", on the previous choice ")
                + MathUtil.round(again, 3) : ""));
        if (previous < 0) {
            return;
        }
        if (again <= limit) {
            suspicious(0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t(
                    "A: mira balistica con anticipo esatto in " + size + " tiri (scarto mediano "
                            + MathUtil.round(again, 2) + " gradi, " + describe(previous) + ")",
                    "A: ballistic aim with exact lead on " + size + " shots (median error "
                            + MathUtil.round(again, 2) + " degrees, " + describe(previous) + ")"));
        } else {
            clean(0, setting("decay", 0.5));
        }
    }

    /** The median error of solution i over the window ({@code values} is scratch space of the window's size). */
    private double median(int i, int size, double[] values) {
        for (int k = 0; k < size; k++) {
            values[k] = window[k][i];
        }
        Arrays.sort(values);
        return size % 2 == 1 ? values[size / 2] : (values[size / 2 - 1] + values[size / 2]) * 0.5;
    }

    private static String describe(int index) {
        int h = index % HEIGHTS.length;
        int o = (index / HEIGHTS.length) % 2;
        int sh = (index / (HEIGHTS.length * 2)) % 2;
        int l = leadOf(index);
        int a = index / (HEIGHTS.length * 4 * LEADS);
        return dev.prisma.ac.gui.Lang.t("eta' ", "age ") + a + ", " + LEAD_NAMES[l]
                + (sh == 1 ? dev.prisma.ac.gui.Lang.t(", con il tiratore", ", with the shooter") : "")
                + (o == 1 ? dev.prisma.ac.gui.Lang.t(", gravita' prima", ", gravity first") : "")
                + dev.prisma.ac.gui.Lang.t(", altezza ", ", height ") + HEIGHTS[h];
    }

    // =====================================================================
    //  B - the new direction at once
    // =====================================================================

    /** -1 not a shot right after a velocity change, 0 led with the old velocity (or neither), 1 with the new one. */
    private int judgeFlip(Shot s, double v, double g, double boxHeight, float yaw) {
        double minChange = 0.12;
        double minGap = setting("minFlipGap", 2.0);
        double maxErr = setting("maxFlipError", 0.8);
        boolean flip = false;
        boolean anticipated = false;
        boolean still = s.ux == 0.0 && s.uy == 0.0 && s.uz == 0.0;
        double[] st = state;
        double lift = 0.5 * boxHeight;
        for (int c = 0; c < 2 && !anticipated; c++) {
            int base = c == 0 ? 0 : MAX_AGE + 1;
            for (int a = 0; a <= 1 && !anticipated; a++) {
                double nx = px[base + a] - px[base + a + 1];
                double nz = pz[base + a] - pz[base + a + 1];
                double ox = (px[base + a + 3] - px[base + a + 6]) / 3.0;
                double oz = (pz[base + a + 3] - pz[base + a + 6]) / 3.0;
                // a real change, and a target that still moves (one that stops leaves the no-lead aim right)
                if (Math.hypot(nx - ox, nz - oz) < minChange || Math.hypot(nx, nz) < 0.1) {
                    continue;
                }
                for (int sh = 0; sh < (still ? 1 : 2) && !anticipated; sh++) {
                    for (int o = 0; o < 2 && !anticipated; o++) {
                        st[0] = Double.NaN;
                        st[1] = 0.0;
                        if (!solveAim(s, v, g, base, a, 0.0, 0.0, 0.0, lift, sh == 1, o == 1, st)) {
                            continue;
                        }
                        double noneYaw = sol[0];
                        if (!solveAim(s, v, g, base, a, nx, 0.0, nz, lift, sh == 1, o == 1, st)) {
                            continue;
                        }
                        double freshYaw = sol[0];
                        if (!solveAim(s, v, g, base, a, ox, 0.0, oz, lift, sh == 1, o == 1, st)) {
                            continue;
                        }
                        double oldYaw = sol[0];
                        if (Math.abs(wrap(freshYaw - oldYaw)) < 3.0 || Math.abs(wrap(freshYaw - noneYaw)) < minGap) {
                            continue;
                        }
                        flip = true;
                        double dNew = Math.abs(wrap(yaw - freshYaw));
                        double dOld = Math.abs(wrap(yaw - oldYaw));
                        if (dNew <= maxErr && dOld - dNew >= minGap) {
                            anticipated = true;
                        }
                    }
                }
            }
        }
        if (!flip) {
            return -1;
        }
        int size = Math.max(3, (int) setting("flipShots", 6.0));
        flipShots++;
        if (anticipated) {
            flipHits++;
        }
        if (flipShots >= size) {
            int hits = flipHits;
            flipShots = 0;
            flipHits = 0;
            trace(dev.prisma.ac.gui.Lang.t("&7projectileaim B nuova direzione ", "&7projectileaim B new direction ")
                    + hits + "/" + size);
            if (hits >= (int) setting("minFlips", 5.0)) {
                suspicious(1, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t(
                        "B: anticipo sulla nuova direzione del bersaglio subito dopo il cambio in " + hits + "/" + size
                                + " tiri",
                        "B: lead on the target's new direction right after the change on " + hits + "/" + size
                                + " shots"));
            } else {
                clean(1, setting("decay", 0.5));
            }
        }
        return anticipated ? 1 : 0;
    }

    // =====================================================================

    private void suspicious(int signal, double limit, String info) {
        score[signal] += 1.0;
        if (score[signal] > limit) {
            score[signal] = 0.0;
            fail(info);
        }
    }

    private void clean(int signal, double decay) {
        score[signal] = Math.max(0.0, score[signal] - decay);
    }

    private void trace(String message) {
        data.debug(message);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept(message);
        }
    }

    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }

    private static double wrap(double a) {
        a %= 360.0;
        if (a >= 180.0) {
            a -= 360.0;
        }
        if (a < -180.0) {
            a += 360.0;
        }
        return a;
    }
}
