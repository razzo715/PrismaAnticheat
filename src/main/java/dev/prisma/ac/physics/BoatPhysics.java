package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.List;

/**
 * the exact engine for a boat steered by its rider, the boat's counterpart of {@link ExactEngine}.
 *
 * <p>The client moves the boat and tells the server where it is (VEHICLE_MOVE), once per client tick, with the
 * yaw the boat had when it pushed. The engine redoes that tick of the vanilla 1.21.11 boat from the previous
 * position and compares: where the boat is, friction, gravity and buoyancy, the paddles' thrust, the move against
 * the blocks. The time between two packets is never used: one packet is one boat tick, however late it arrives.
 *
 * <h3>What is exact here</h3>
 * <ul>
 * <li>The ground friction is the mean of the frictions of the blocks under the hull, summed <b>in single
 * precision, in the game's order</b> (x, then z, then y). The mean of six or nine equal frictions is one step
 * below the friction itself (0.6 six times gives a speed of 0.09999999, not 0.1): a mean taken in doubles or in
 * another order would drift from the client's boat.</li>
 * <li>Sine and cosine of the yaw are the 1.21.11 table, read with a double argument.</li>
 * <li>The keys are not trusted: the thrust has five possible values (forward, forward and back together, a
 * turn alone, nothing, back) and the engine takes the one that lands closest.</li>
 * </ul>
 *
 * <h3>The forces of the world</h3>
 * With {@link Tracker#forces} on, the water's currents and the bubble columns are redone with the code every engine
 * shares ({@link WorldForces}), in the order of AbstractBoat.tick: the status is taken at the tick start, then the
 * current pushes (Entity.baseTick; normalized, as for any entity that is not a player; water only), then the
 * friction, the thrust and the move, then Entity.applyEffectsFromBlocks twice: the cells of the move as Entity.move
 * recorded it (or from the tick start), then from the tick start to the end in one go. Each call visits its own
 * cells, so a column the boat is inside pushes its vertical speed twice in a tick (up to 0.7 up, -0.3 down); a
 * column with the air above it moves nothing on the client (the server's bubble time does, and the server's push
 * reaches the check as a velocity sent for the boat). Water covering the boat that is not a source is
 * UNDER_FLOWING_WATER: gravity 7e-4, friction 0.9, no buoyancy.
 *
 * <h3>What is not judged</h3>
 * Lava, soul sand, honey, slime and beds, cobwebs, lily pads, bubble columns of unknown direction, what the shared
 * code leaves out (a current at the edge of a threshold or changed too lately, a box at the edge of a column, a long
 * step in one), the forces of a client whose rules for them are not known ({@link Tracker#forces} off), blocks with
 * shapes of their own (pistons at work among them), a block changed too recently for the client to have seen it,
 * a move that leaves the world snapshot. Those ticks are skipped, never flagged; when nothing but the blocks is
 * unknown a rough limit still holds ({@link #BLIND_PUSH}, {@link #BLIND_FRICTION}): no boat gains more than that
 * in one tick. Entities are
 * not known here: the caller names the reason (another boat or a mob nearby, a push or a correction from the
 * server, the first moments after mounting, a Bedrock client) and the tick is skipped.
 *
 * <h3>Not covered</h3>
 * The boat's yaw is taken as sent (how fast it may turn is not checked), the paddles and the keys are not
 * compared with the move, the world border and leashes are ignored. Only the 1.21.11 boat has been read: a
 * client of another version is the caller's reason to skip.
 */
public final class BoatPhysics {

    /** Half of the boat's width (1.375) and its height. */
    public static final double HALF_WIDTH = 0.6875;
    public static final double HEIGHT = 0.5625;
    private static final float HEIGHT_F = 0.5625F;
    /** the boat's width, for the code the engines share. */
    private static final double WIDTH = 1.375;

    /** How far from the engine's position a tick may land. Wide on purpose until there are real recordings. */
    public static final double TOLERANCE = 1.0E-3;
    /** Judged ticks after a skipped one that may miss without a flag, while the speed is being found again. */
    public static final int WARMUP = 3;

    /** The thrusts of one tick: forward, forward and back, a turn alone, nothing, back. */
    private static final float[] THRUSTS = {0.04F, 0.04F - 0.005F, 0.005F, 0.0F, -0.005F};
    private static final float RAD = 0.017453292F;

    /**
     * The most a boat's horizontal speed can gain in one tick when the blocks are unknown: the strongest thrust
     * plus the strongest current (0.014), on top of what the friction leaves of the speed it had.
     */
    public static final double BLIND_PUSH = (double) 0.04F + 0.014;
    /** The most slippery block there is (blue ice): no friction leaves more of the speed than this. */
    public static final float BLIND_FRICTION = 0.989F;
    /** A boat that did not move can still hold this much speed (Entity.move does not move under 1e-7 squared). */
    private static final double BLIND_SLACK = 5.0E-4;

    /** How far ahead of the boat its snapshot goes at most (blocks, for two ticks): beyond, the move is not seen. */
    private static final double SNAPSHOT_AHEAD = 16.0;
    /** What two ticks of the strongest thrust and current, or of gravity, add to a move. */
    private static final double SNAPSHOT_SLACK = 0.12;

    private static final int LAND = 0;
    private static final int WATER = 1;
    private static final int UNDER = 2;
    private static final int AIR = 3;
    /** under water that is not a source (UNDER_FLOWING_WATER). */
    private static final int UNDER_FLOWING = 4;

    private BoatPhysics() {
    }

    // =====================================================================
    //  The verdict of one tick
    // =====================================================================

    public static final class Verdict {
        /** Compared with the engine (or, when {@link #blind}, with the rough limit only). */
        public final boolean judged;
        public final boolean flag;
        /** Missed while the speed was being found again: not a flag. */
        public final boolean warming;
        /** The blocks were unknown: only the rough limit was looked at. */
        public final boolean blind;
        /** Distance from the closest engine position (NaN when not compared). */
        public final double offset;
        /** How far beyond the allowed distance (0 without a flag). */
        public final double excess;
        /** The thrust that landed closest (NaN when not compared). */
        public final float thrust;
        /** Why the tick was not judged, or what the flag is. */
        public final String reason;

        private Verdict(boolean judged, boolean flag, boolean warming, boolean blind, double offset, double excess,
                        float thrust, String reason) {
            this.judged = judged;
            this.flag = flag;
            this.warming = warming;
            this.blind = blind;
            this.offset = offset;
            this.excess = excess;
            this.thrust = thrust;
            this.reason = reason;
        }

        private static Verdict skipped(String reason) {
            return new Verdict(false, false, false, false, Double.NaN, 0.0, Float.NaN, reason);
        }
    }

    /** The tick cannot be redone. {@code foreign}: not even the rough limit holds (something may move the boat). */
    private static final class Skip extends RuntimeException {
        final boolean foreign;

        Skip(String reason, boolean foreign) {
            super(reason, null, false, false);
            this.foreign = foreign;
        }
    }

    /** What the boat carries from one tick to the next. */
    private static final class Carry {
        double vx;
        double vy;
        double vz;
        /** The vertical speed of the last move, before the ground stopped it. */
        double lastYd;
        /** The last tick ended with the boat in the air. */
        boolean wasInAir;

        Carry(double vx, double vy, double vz, double lastYd, boolean wasInAir) {
            this.vx = vx;
            this.vy = vy;
            this.vz = vz;
            this.lastYd = lastYd;
            this.wasInAir = wasInAir;
        }
    }

    /** Where the boat is at the start of a tick. */
    private static final class Where {
        int status;
        double waterLevel;
        float landFriction;
    }

    // =====================================================================
    //  One boat: packet after packet
    // =====================================================================

    /** The engine's memory for one rider's boat. A new boat, or a teleport, needs {@link #reset()}. */
    public static final class Tracker {

        private final double tolerance;
        private boolean placed;
        private double px;
        private double py;
        private double pz;
        /** The last move of the client's boat. */
        private boolean moved;
        private double dx;
        private double dy;
        private double dz;
        /** The speed the engine is sure of; null while it is being found again from the last move. */
        private Carry certain;
        private int warm;
        /** The last tick was skipped for a reason outside the blocks: the last move may hide a push. */
        private boolean foreign;
        /** the currents and the bubble columns are in the model (see {@link #forces}). */
        private boolean forces = true;
        /** why a speed found again from the last move may miss a column's push, or null. */
        private String startDoubt;

        public Tracker() {
            this(TOLERANCE);
        }

        public Tracker(double tolerance) {
            this.tolerance = tolerance;
        }

        public void reset() {
            placed = false;
            moved = false;
            certain = null;
            warm = 0;
            foreign = false;
        }

        /**
         * are the water's currents and the bubble columns redone for the next packets? On by default
         * (the 1.21.11 boat); off for a client whose rules for them are not known: those ticks stay out of the model.
         */
        public void forces(boolean known) {
            forces = known;
        }

        /**
         * One VEHICLE_MOVE: the boat's position and yaw after its tick.
         *
         * @param w    the blocks around the boat (null: not judged)
         * @param now  the time of the packet, for the blocks that just changed
         * @param hold how long a changed block stays in doubt (the ping plus a margin)
         * @param skip the caller's reason not to judge this tick (an entity nearby, a push or a correction from the
         *             server, just mounted, a Bedrock client), or null. Give it for one more tick after the cause ends.
         */
        public Verdict step(double x, double y, double z, float yaw, CollisionSnapshot w, long now, long hold,
                            String skip) {
            if (Double.isNaN(x + y + z) || Double.isInfinite(x + y + z) || Float.isNaN(yaw) || Float.isInfinite(yaw)) {
                reset();
                return Verdict.skipped(dev.prisma.ac.gui.Lang.t("posizione non valida", "invalid position"));
            }
            if (!placed) {
                placed = true;
                px = x;
                py = y;
                pz = z;
                return Verdict.skipped(dev.prisma.ac.gui.Lang.t("primo pacchetto", "first packet"));
            }
            double mx = x - px;
            double my = y - py;
            double mz = z - pz;
            Verdict verdict;
            if (skip != null) {
                verdict = lose(skip, true);
            } else if (w == null) {
                verdict = lose(dev.prisma.ac.gui.Lang.t("nessuna fotografia del mondo", "no world snapshot"), true);
            } else if (!moved) {
                verdict = lose(dev.prisma.ac.gui.Lang.t("primo spostamento", "first move"), true);
            } else {
                verdict = judge(mx, my, mz, yaw, w, now, hold);
            }
            px = x;
            py = y;
            pz = z;
            dx = mx;
            dy = my;
            dz = mz;
            moved = true;
            return verdict;
        }

        /** A tick that is not judged: the speed has to be found again. */
        private Verdict lose(String reason, boolean foreignCause) {
            certain = null;
            warm = WARMUP;
            foreign = foreignCause;
            return Verdict.skipped(reason);
        }

        private Verdict judge(double mx, double my, double mz, float yaw, CollisionSnapshot w, long now, long hold) {
            double[] box = box(px, py, pz);
            float sin = sin((double) (-yaw * RAD));
            float cos = cos((double) (yaw * RAD));
            Carry best = null;
            double bestOffset = Double.MAX_VALUE;
            float bestThrust = Float.NaN;
            String unknown = null;
            try {
                // the columns whose direction is known push (as for the player); the others stay out
                CollisionSnapshot fw = forces ? w.bubbleView() : w;
                PlayerPhysics.Env env = forces ? env(now, hold) : null;
                boolean columns = scan(box, mx, my, mz, fw, now, hold, forces);
                Where where = where(box, fw, forces);
                Carry[] out = new Carry[THRUSTS.length];
                double[] at = new double[THRUSTS.length * 3];
                List<Carry> starts = starts(where, fw, env);
                unknown = startDoubt;
                for (Carry start : starts) {
                    try {
                        tick(px, py, pz, box, where, start, sin, cos, fw, env, columns, out, at);
                    } catch (PlayerPhysics.OutOfModel e) {
                        unknown = e.getMessage();
                        continue;
                    }
                    for (int i = 0; i < THRUSTS.length; i++) {
                        double ox = px + mx - at[i * 3];
                        double oy = py + my - at[i * 3 + 1];
                        double oz = pz + mz - at[i * 3 + 2];
                        double offset = Math.sqrt(ox * ox + oy * oy + oz * oz);
                        if (offset < bestOffset) {
                            bestOffset = offset;
                            best = out[i];
                            bestThrust = THRUSTS[i];
                        }
                    }
                }
            } catch (Skip e) {
                if (e.foreign) {
                    return lose(e.getMessage(), true);
                }
                unknown = e.getMessage();
                bestOffset = Double.MAX_VALUE;
            } catch (PlayerPhysics.OutOfModel e) {
                unknown = e.getMessage();
                bestOffset = Double.MAX_VALUE;
            }
            if (bestOffset <= tolerance) {
                certain = best;
                // no speed when a column left the model after the move: it is found again
                warm = best != null ? 0 : WARMUP;
                foreign = false;
                return new Verdict(true, false, false, false, bestOffset, 0.0, bestThrust, null);
            }
            if (unknown != null) {
                return blind(mx, mz, unknown);
            }
            certain = null;
            foreign = false;
            if (warm > 0) {
                warm--;
                return new Verdict(true, false, true, false, bestOffset, 0.0, bestThrust,
                        dev.prisma.ac.gui.Lang.t("velocita' ancora da ritrovare", "speed still being found"));
            }
            return new Verdict(true, true, false, false, bestOffset, bestOffset - tolerance, bestThrust,
                    dev.prisma.ac.gui.Lang.t("la barca non e' dove la porta la sua fisica",
                            "the boat is not where its physics takes it"));
        }

        /**
         * The blocks are unknown: the boat cannot be redone, but its horizontal speed is still at most what the
         * most slippery block leaves of the last one, plus the strongest thrust and current. Not looked at right
         * after a tick skipped for an outside reason: the last move may not show a push the boat got at the end of
         * that tick.
         */
        private Verdict blind(double mx, double mz, String reason) {
            boolean trusted = !foreign;
            double speed = certain != null ? Math.sqrt(certain.vx * certain.vx + certain.vz * certain.vz)
                    : Math.sqrt(dx * dx + dz * dz);
            double over = Math.sqrt(mx * mx + mz * mz) - (speed * BLIND_FRICTION + BLIND_SLACK + BLIND_PUSH);
            certain = null;
            warm = WARMUP;
            foreign = false;
            if (trusted && over > tolerance) {
                return new Verdict(true, true, false, true, Double.NaN, over, Float.NaN,
                        dev.prisma.ac.gui.Lang.t("piu' veloce di qualunque barca", "faster than any boat"));
            }
            return Verdict.skipped(reason);
        }

        /**
         * The speeds to try: the one the engine is sure of, or the ones the last move allows. A bubble
         * column pushes after the move, so a speed taken from the move gets the pushes of the last tick's two visits
         * again (that move from where it began, as Entity.move recorded it, then from the last tick's start); when
         * that cannot be redone, {@link #startDoubt} says why.
         */
        private List<Carry> starts(Where where, CollisionSnapshot w, PlayerPhysics.Env env) {
            startDoubt = null;
            List<Carry> list = new ArrayList<>();
            if (certain != null) {
                list.add(certain);
                return list;
            }
            double fx = px - dx;
            double fy = py - dy;
            double fz = pz - dz;
            boolean columns = false;
            if (env != null) {
                try {
                    PlayerPhysics.Move last = new PlayerPhysics.Move(fx, fy, fz, px, py, pz, dx, dz, true);
                    columns = WorldForces.bubbleNear(last, WIDTH, HEIGHT, w);
                } catch (PlayerPhysics.OutOfModel e) {
                    startDoubt = e.getMessage();
                    return list;
                }
            }
            // After a free move the speed is the move itself; an axis that hit a block was zeroed. The tick the boat
            // comes down on water depends on whether the last one ended in the air.
            double[] xs = dx == 0.0 ? new double[]{0.0} : new double[]{dx, 0.0};
            double[] ys = dy == 0.0 ? new double[]{0.0} : new double[]{dy, 0.0};
            double[] zs = dz == 0.0 ? new double[]{0.0} : new double[]{dz, 0.0};
            boolean wet = where.status == WATER || where.status == UNDER || where.status == UNDER_FLOWING;
            for (double vx : xs) {
                for (double vy : ys) {
                    for (double vz : zs) {
                        Carry c = new Carry(vx, vy, vz, dy, false);
                        if (columns) {
                            try {
                                c.vy = afterMove(vy, fx, fy, fz, px, py, pz, dx, dz, true, fx, fy, fz, w, env);
                            } catch (PlayerPhysics.OutOfModel e) {
                                startDoubt = e.getMessage();
                                continue;
                            }
                        }
                        list.add(c);
                        if (wet) {
                            list.add(new Carry(c.vx, c.vy, c.vz, dy, true));
                        }
                    }
                }
            }
            return list;
        }
    }

    // =====================================================================
    //  One boat tick
    // =====================================================================

    /**
     * The boat tick from (x, y, z) with the speed in {@code start}: for every thrust, where the boat ends
     * ({@code at}, three numbers each) and what it carries to the next tick ({@code out}; null when a bubble column
     * left the model after the move: where the boat ends is still known). {@code env} null leaves the
     * currents and the columns out (the scan already skipped them); {@code columns}: a column is near the move.
     */
    private static void tick(double x, double y, double z, double[] box, Where where, Carry start, float sin,
                             float cos, CollisionSnapshot w, PlayerPhysics.Env env, boolean columns, Carry[] out,
                             double[] at) {
        double vx = start.vx;
        double vy = start.vy;
        double vz = start.vz;
        double startY = y;
        if (env != null) {
            // Entity.baseTick, after the status was taken: the water's current pushes the boat
            PlayerPhysics.State s = new PlayerPhysics.State();
            s.x = x;
            s.y = y;
            s.z = z;
            s.vx = vx;
            s.vy = vy;
            s.vz = vz;
            WorldForces.push(s, WIDTH, HEIGHT, w, env, true);
            vx = s.vx;
            vy = s.vy;
            vz = s.vz;
        }
        int status = where.status;
        if (start.wasInAir && status != AIR && status != LAND) {
            // the tick it comes down on water: put on the surface if there is room, no friction and no gravity
            double target = (double) (waterLevelAbove(box, start.lastYd, w, env != null) - HEIGHT_F) + 0.101;
            if (!PlayerPhysics.anyIntersects(PlayerPhysics.moved(box, 0.0, target - y, 0.0), w)) {
                y = target;
                box = box(x, y, z);
                vy = 0.0;
            }
            status = WATER;
        } else {
            double gravity = -0.04;
            double buoyancy = 0.0;
            float friction = 0.05F;
            if (status == WATER) {
                buoyancy = (where.waterLevel - y) / (double) HEIGHT_F;
                friction = 0.9F;
            } else if (status == UNDER_FLOWING) {
                gravity = -7.0E-4;
                friction = 0.9F;
            } else if (status == UNDER) {
                buoyancy = 0.009999999776482582;
                friction = 0.45F;
            } else if (status == AIR) {
                friction = 0.9F;
            } else if (status == LAND) {
                friction = where.landFriction;
            }
            vx *= (double) friction;
            vy += gravity;
            vz *= (double) friction;
            if (buoyancy > 0.0) {
                vy = (vy + buoyancy * (0.04 / 0.65)) * 0.75;
            }
        }
        for (int i = 0; i < THRUSTS.length; i++) {
            float thrust = THRUSTS[i];
            double mx = vx + (double) (sin * thrust);
            double my = vy;
            double mz = vz + (double) (cos * thrust);
            double cx = 0.0;
            double cy = 0.0;
            double cz = 0.0;
            if (mx != 0.0 || my != 0.0 || mz != 0.0) {
                double[] c = PlayerPhysics.collideWithShapes(mx, my, mz, box,
                        PlayerPhysics.shapesIn(PlayerPhysics.expandTowards(box, mx, my, mz), w, false));
                cx = c[0];
                cy = c[1];
                cz = c[2];
            }
            double done = cx * cx + cy * cy + cz * cz;
            double wanted = mx * mx + my * my + mz * mz;
            // Entity.move: a move this short against a block leaves the boat where it is
            boolean moves = done > 1.0E-7 || wanted - done < 1.0E-7;
            at[i * 3] = moves ? x + cx : x;
            at[i * 3 + 1] = moves ? y + cy : y;
            at[i * 3 + 2] = moves ? z + cz : z;
            boolean hitX = !equal(mx, cx);
            boolean hitZ = !equal(mz, cz);
            boolean hitY = my != cy;
            Carry carry = new Carry(hitX ? 0.0 : mx, hitY ? 0.0 : my, hitZ ? 0.0 : mz, my, status == AIR);
            if (columns) {
                try {
                    carry.vy = afterMove(carry.vy, x, y, z, at[i * 3], at[i * 3 + 1], at[i * 3 + 2], mx, mz, moves,
                            x, startY, z, w, env);
                } catch (PlayerPhysics.OutOfModel e) {
                    carry = null;
                }
            }
            out[i] = carry;
        }
    }

    /**
     * the vertical speed after the bubble columns of AbstractBoat.tick, which calls
     * Entity.applyEffectsFromBlocks twice after the move: first the move from (fx, fy, fz) as Entity.move recorded it
     * ({@code recorded}, with the displacement it asked for), or without it from the tick start (ox, oy, oz) in one
     * go; then from the tick start in one go, the list of moves being empty again. Each call visits its cells anew.
     */
    private static double afterMove(double vy, double fx, double fy, double fz, double tx, double ty, double tz,
                                    double askX, double askZ, boolean recorded, double ox, double oy, double oz,
                                    CollisionSnapshot w, PlayerPhysics.Env env) {
        PlayerPhysics.State s = new PlayerPhysics.State();
        s.vy = vy;
        PlayerPhysics.Trace k = new PlayerPhysics.Trace();
        PlayerPhysics.Move first = recorded ? new PlayerPhysics.Move(fx, fy, fz, tx, ty, tz, askX, askZ, true)
                : new PlayerPhysics.Move(ox, oy, oz, tx, ty, tz, 0.0, 0.0, false);
        WorldForces.bubbles(s, env, first, WIDTH, HEIGHT, w, k, false);
        WorldForces.bubbles(s, env, new PlayerPhysics.Move(ox, oy, oz, tx, ty, tz, 0.0, 0.0, false), WIDTH, HEIGHT, w,
                k, false);
        return s.vy;
    }

    // =====================================================================
    //  Where the boat is
    // =====================================================================

    /**
     * Under water, in water, on the ground or in the air, in the game's order. Under water that is not a
     * source is UNDER_FLOWING_WATER, whatever the other cells; {@code forces} off, only still sources are redone.
     */
    private static Where where(double[] b, CollisionSnapshot w, boolean forces) {
        Where r = new Where();
        double top = b[4] + 0.001;
        boolean under = false;
        boolean flowing = false;
        for (int cx = CollisionSnapshot.floor(b[0]); cx < PlayerPhysics.ceil(b[3]); cx++) {
            for (int cy = CollisionSnapshot.floor(b[4]); cy < PlayerPhysics.ceil(top); cy++) {
                for (int cz = CollisionSnapshot.floor(b[2]); cz < PlayerPhysics.ceil(b[5]); cz++) {
                    CellInfo c = PlayerPhysics.cell(w, cx, cy, cz);
                    if (c.fluid == CellInfo.WATER_FLUID
                            && top < (double) ((float) cy + height(w, cx, cy, cz, c, forces))) {
                        under = true;
                        flowing |= c.fluidAmount != 8 || c.fluidFalling;
                    }
                }
            }
        }
        if (under) {
            r.status = flowing ? UNDER_FLOWING : UNDER;
            r.waterLevel = b[4];
            return r;
        }
        boolean in = false;
        double level = -Double.MAX_VALUE;
        for (int cx = CollisionSnapshot.floor(b[0]); cx < PlayerPhysics.ceil(b[3]); cx++) {
            for (int cy = CollisionSnapshot.floor(b[1]); cy < PlayerPhysics.ceil(b[1] + 0.001); cy++) {
                for (int cz = CollisionSnapshot.floor(b[2]); cz < PlayerPhysics.ceil(b[5]); cz++) {
                    CellInfo c = PlayerPhysics.cell(w, cx, cy, cz);
                    if (c.fluid == CellInfo.WATER_FLUID) {
                        float surface = (float) cy + height(w, cx, cy, cz, c, forces);
                        level = Math.max((double) surface, level);
                        in |= b[1] < (double) surface;
                    }
                }
            }
        }
        r.waterLevel = level;
        if (in) {
            r.status = WATER;
            return r;
        }
        float friction = groundFriction(b, w);
        if (friction > 0.0F) {
            r.status = LAND;
            r.landFriction = friction;
        } else {
            r.status = AIR;
        }
        return r;
    }

    /**
     * The mean friction of the blocks under the hull: a slice 0.001 thick under the box, summed in single
     * precision in the game's order. The game also looks one cell around the slice, but no block reaches out of
     * its cell sideways, so only the cells under the hull can count. Nothing under the hull: 0 / 0, not a number,
     * "in the air".
     */
    private static float groundFriction(double[] b, CollisionSnapshot w) {
        double low = b[1] - 0.001;
        float sum = 0.0F;
        int count = 0;
        for (int cx = CollisionSnapshot.floor(b[0]); cx < PlayerPhysics.ceil(b[3]); cx++) {
            for (int cz = CollisionSnapshot.floor(b[2]); cz < PlayerPhysics.ceil(b[5]); cz++) {
                for (int cy = CollisionSnapshot.floor(low) - 1; cy < PlayerPhysics.ceil(b[1]) + 1; cy++) {
                    CellInfo c = PlayerPhysics.cell(w, cx, cy, cz);
                    double[] s = c.boxes;
                    for (int i = 0; i < s.length; i += 6) {
                        if (b[0] < cx + s[i + 3] && b[3] > cx + s[i] && low < cy + s[i + 4] && b[1] > cy + s[i + 1]
                                && b[2] < cz + s[i + 5] && b[5] > cz + s[i + 2]) {
                            sum += c.friction;
                            count++;
                            break;
                        }
                    }
                }
            }
        }
        return sum / count;
    }

    /** The water surface above the boat, between its top now and its top one tick ago. */
    private static float waterLevelAbove(double[] b, double lastYd, CollisionSnapshot w, boolean forces) {
        int y0 = CollisionSnapshot.floor(b[4]);
        int y1 = PlayerPhysics.ceil(b[4] - lastYd);
        layers:
        for (int cy = y0; cy < y1; cy++) {
            float height = 0.0F;
            for (int cx = CollisionSnapshot.floor(b[0]); cx < PlayerPhysics.ceil(b[3]); cx++) {
                for (int cz = CollisionSnapshot.floor(b[2]); cz < PlayerPhysics.ceil(b[5]); cz++) {
                    CellInfo c = PlayerPhysics.cell(w, cx, cy, cz);
                    if (c.fluid == CellInfo.WATER_FLUID) {
                        height = Math.max(height, height(w, cx, cy, cz, c, forces));
                    }
                    if (height >= 1.0F) {
                        continue layers;
                    }
                }
            }
            if (height < 1.0F) {
                return (float) cy + height;
            }
        }
        return (float) (y1 + 1);
    }

    /**
     * The height of a water cell (FluidState.getHeight). With the forces any water; without them only still
     * source water: any other water has a current, and is not redone.
     */
    private static float height(CollisionSnapshot w, int x, int y, int z, CellInfo c, boolean forces) {
        if ((!forces && (c.fluidAmount != 8 || c.fluidFalling)) || c.has(CellInfo.BUBBLE)) {
            throw new Skip(dev.prisma.ac.gui.Lang.t("corrente o colonna di bolle", "current or bubble column"), false);
        }
        return PlayerPhysics.fluidHeight(w, x, y, z, c);
    }

    // =====================================================================
    //  What cannot be redone
    // =====================================================================

    /**
     * Looks at every cell the tick can touch: the boat's box swept along the client's move, one more cell below
     * (fences, the ground) and one cell around (the water's neighbours decide its current). A cell the engine does
     * not redo stops the tick with a {@link Skip}. With the {@code forces} the currents and the columns of
     * known direction are redone; true if such a column is in the swept box.
     */
    private static boolean scan(double[] box, double mx, double my, double mz, CollisionSnapshot w, long now,
                                long hold, boolean forces) {
        double[] r = PlayerPhysics.expandTowards(box, mx, my, mz);
        int x0 = CollisionSnapshot.floor(r[0] - PlayerPhysics.EPS);
        int y0 = CollisionSnapshot.floor(r[1] - 0.001) - 1;
        int z0 = CollisionSnapshot.floor(r[2] - PlayerPhysics.EPS);
        int x1 = CollisionSnapshot.floor(r[3] + PlayerPhysics.EPS);
        int y1 = CollisionSnapshot.floor(r[4] + 0.001);
        int z1 = CollisionSnapshot.floor(r[5] + PlayerPhysics.EPS);
        if (x1 - x0 > 4096 || y1 - y0 > 4096 || z1 - z0 > 4096
                || !w.covers(x0 - 1, y0 - 1, z0 - 1, x1 + 1, y1 + 1, z1 + 1)) {
            throw new Skip(dev.prisma.ac.gui.Lang.t("fuori dalla fotografia del mondo", "outside the world snapshot"), false);
        }
        String doubt = null;
        boolean columns = false;
        for (int x = x0 - 1; x <= x1 + 1; x++) {
            for (int y = y0 - 1; y <= y1 + 1; y++) {
                for (int z = z0 - 1; z <= z1 + 1; z++) {
                    CellInfo c = w.get(x, y, z);
                    if (c.has(CellInfo.COMPLEX) || c.name.endsWith("SHULKER_BOX")) {
                        // a piston at work or a shulker box opening moves the boat by itself
                        throw new Skip(dev.prisma.ac.gui.Lang.t("blocco fuori modello (", "out-of-model block (") + c.name + ")", true);
                    }
                    if (doubt != null) {
                        continue;
                    }
                    if (c.has(CellInfo.UNKNOWN)) {
                        doubt = dev.prisma.ac.gui.Lang.t("chunk non caricato", "chunk not loaded");
                        continue;
                    }
                    long at = w.changedAt(x, y, z);
                    if (at != 0L && now - at < hold) {
                        // the client may not have seen it yet, and what changed it (a piston) may push the boat
                        throw new Skip(dev.prisma.ac.gui.Lang.t("blocco appena cambiato", "block just changed"), true);
                    }
                    if (x < x0 || x > x1 || y < y0 || y > y1 || z < z0 || z > z1) {
                        continue;
                    }
                    columns |= c.has(CellInfo.BUBBLE_UP | CellInfo.BUBBLE_DOWN);
                    if (c.has(CellInfo.BUBBLE | CellInfo.STUCK | CellInfo.HONEY | CellInfo.BOUNCE)
                            || c.speedFactor != 1.0F || c.name.equals("LILY_PAD")) {
                        doubt = dev.prisma.ac.gui.Lang.t("blocco fuori modello (", "out-of-model block (") + c.name + ")";
                    } else if (c.fluid == CellInfo.LAVA_FLUID) {
                        doubt = dev.prisma.ac.gui.Lang.t("lava", "lava");
                    } else if (!forces && c.fluid == CellInfo.WATER_FLUID && (c.fluidAmount != 8 || c.fluidFalling)) {
                        doubt = dev.prisma.ac.gui.Lang.t("corrente", "current");
                    }
                }
            }
        }
        if (doubt != null) {
            throw new Skip(doubt, false);
        }
        if (forces) {
            return columns;
        }
        // the water the hull is in: a current pushes the boat at the start of the tick
        for (int x = CollisionSnapshot.floor(box[0]); x < PlayerPhysics.ceil(box[3]); x++) {
            for (int y = CollisionSnapshot.floor(box[1]); y < PlayerPhysics.ceil(box[4] + 0.001); y++) {
                for (int z = CollisionSnapshot.floor(box[2]); z < PlayerPhysics.ceil(box[5]); z++) {
                    CellInfo c = w.get(x, y, z);
                    if (c.fluid == CellInfo.WATER_FLUID && PlayerPhysics.flowing(w, x, y, z, c)) {
                        throw new Skip(dev.prisma.ac.gui.Lang.t("corrente", "current"), false);
                    }
                }
            }
        }
        return false;
    }

    /**
     * what the shared code needs to know of a boat: a 1.21.11 entity that is not a player
     * ({@link PlayerPhysics.Env#BOAT}), its columns pushing, and a cell changed later than the client can have it out
     * of the model.
     */
    private static PlayerPhysics.Env env(long now, long hold) {
        PlayerPhysics.Env env = new PlayerPhysics.Env();
        env.protocol = 774;
        env.mover = PlayerPhysics.Env.BOAT;
        env.bubbles = true;
        env.flowChangedAfter = now - hold;
        return env;
    }

    // =====================================================================
    //  The blocks to copy for the next packets
    // =====================================================================

    /**
     * Main thread: the blocks the next two ticks of a boat can touch, for a boat last heard at (x, y, z) after a
     * move of (mx, my, mz). The box is what {@code scan} asks for (the hull swept along the move, two cells
     * around, the cells below) for two moves like the last one, with room for the strongest thrust and one spare
     * cell on every side: long in the direction the boat goes, short across it. A boat on blue ice covers more
     * than three blocks a tick: a square around it would be several times the cells. A move that leaves this box
     * is only looked at with the rough limit, never flagged for the blocks.
     */
    public static CollisionSnapshot snapshot(BlockSource source, double x, double y, double z, double mx, double my,
                                             double mz, long now, CollisionSnapshot previous) {
        double ax = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * mx));
        double ay = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * my));
        double az = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * mz));
        double side = HALF_WIDTH + SNAPSHOT_SLACK;
        return CollisionSnapshot.buildBox(source,
                CollisionSnapshot.floor(x + Math.min(0.0, ax) - side) - 2,
                CollisionSnapshot.floor(y + Math.min(0.0, ay) - SNAPSHOT_SLACK - 0.001) - 3,
                CollisionSnapshot.floor(z + Math.min(0.0, az) - side) - 2,
                CollisionSnapshot.floor(x + Math.max(0.0, ax) + side) + 2,
                CollisionSnapshot.floor(y + Math.max(0.0, ay) + HEIGHT + SNAPSHOT_SLACK + 0.001) + 2,
                CollisionSnapshot.floor(z + Math.max(0.0, az) + side) + 2,
                now, previous);
    }

    // =====================================================================
    //  Small things
    // =====================================================================

    static double[] box(double x, double y, double z) {
        return new double[]{x - HALF_WIDTH, y, z - HALF_WIDTH, x + HALF_WIDTH, y + HEIGHT, z + HALF_WIDTH};
    }

    /** The 1.21.11 sine table (65536 steps, the argument is a double there), worked out on the spot. */
    static float sin(double v) {
        return (float) Math.sin((double) ((int) ((long) (v * 10430.378350470453) & 65535L)) / 10430.378350470453);
    }

    static float cos(double v) {
        return (float) Math.sin((double) ((int) ((long) (v * 10430.378350470453 + 16384.0) & 65535L)) / 10430.378350470453);
    }

    private static boolean equal(double a, double b) {
        return Math.abs(b - a) < (double) 1.0E-5F;
    }
}
