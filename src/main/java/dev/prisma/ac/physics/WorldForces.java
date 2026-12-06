package dev.prisma.ac.physics;

import dev.prisma.ac.physics.PlayerPhysics.Env;
import dev.prisma.ac.physics.PlayerPhysics.Move;
import dev.prisma.ac.physics.PlayerPhysics.OutOfModel;
import dev.prisma.ac.physics.PlayerPhysics.State;
import dev.prisma.ac.physics.PlayerPhysics.Trace;

import static dev.prisma.ac.physics.PlayerPhysics.PROTOCOL_1_21_1;
import static dev.prisma.ac.physics.PlayerPhysics.PROTOCOL_26_1;
import static dev.prisma.ac.physics.PlayerPhysics.affectsFlow;
import static dev.prisma.ac.physics.PlayerPhysics.box;
import static dev.prisma.ac.physics.PlayerPhysics.ceil;
import static dev.prisma.ac.physics.PlayerPhysics.cell;
import static dev.prisma.ac.physics.PlayerPhysics.fluidHeight;

/**
 * the forces the world puts on an entity besides its own physics: the currents of water and lava
 * and the bubble columns. One code for every engine that models them.
 */
final class WorldForces {

    private WorldForces() {
    }

    // =====================================================================
    //  the currents
    // =====================================================================

    /** this close to a threshold of the push the engine does not decide (the velocity can be off by that). */
    private static final double FLOW_EDGE = 1.0E-6;
    /** 1.0E-5F: the 26.1+ cut of a short sum of flows (on its square), Vec3.normalize's zero since 1.21.2. */
    private static final double FLOAT_TINY = 9.999999747378752E-6;
    /** the push of a player almost still is at least this long. */
    private static final double MIN_PUSH = 0.0045000000000000005;
    /** Direction.Plane.HORIZONTAL: north, east, south, west. */
    private static final int[][] FLOW_DIRS = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};

    /**
     * Entity.updateFluidHeightAndDoFluidPushing (1.21.x) or EntityFluidInteraction (26.1+) for one liquid:
     * the push of its current on the velocity. Every cell of the liquid in the box shrunk by 0.001 whose surface
     * reaches the bottom of that box gives its flow ({@link #flow}), scaled by the depth reached so far (a running
     * max) while that is below 0.4; the 3D sum (a waterfall pushes down) is averaged over the cells (x 1/n: a player
     * is not normalized; any other entity, {@link Env#MOB} or {@link Env#BOAT}, is) and multiplied by the
     * strength: water 0.014, lava 0.0023333 or 0.007 where it is fast ({@link Env#fastLava}). With the velocity almost
     * still (|vx| and |vz| below 0.003) a push shorter than 0.0045 is stretched to 0.0045. 1.21.x pushes when the sum
     * has a length, 26.1+ when its square reaches 1e-5F. True if a cell of the liquid was touched (for water:
     * wasTouchingWater).
     */
    static boolean push(State s, double width, double height, CollisionSnapshot w, Env env, boolean water) {
        boolean v261 = env.protocol >= PROTOCOL_26_1;
        int fluid = water ? CellInfo.WATER_FLUID : CellInfo.LAVA_FLUID;
        double[] b = box(s.x, s.y, s.z, width, height);
        double minY = b[1] + 0.001;
        int x0 = CollisionSnapshot.floor(b[0] + 0.001);
        int x1 = ceil(b[3] - 0.001);
        int y0 = CollisionSnapshot.floor(minY);
        int y1 = ceil(b[4] - 0.001);
        int z0 = CollisionSnapshot.floor(b[2] + 0.001);
        int z1 = ceil(b[5] - 0.001);
        double depth = 0.0;
        double fx = 0.0;
        double fy = 0.0;
        double fz = 0.0;
        int cells = 0;
        for (int x = x0; x < x1; x++) {
            for (int y = y0; y < y1; y++) {
                for (int z = z0; z < z1; z++) {
                    CellInfo c = cell(w, x, y, z);
                    if (c.fluid != fluid) {
                        continue;
                    }
                    if (c.has(CellInfo.BUBBLE)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column"));
                    }
                    flowCell(w, x, y, z, env);
                    flowCell(w, x, y + 1, z, env);
                    float h = fluidHeight(w, x, y, z, c);
                    double top = v261 ? (double) y + (double) h : (double) ((float) y + h);
                    if (top >= minY) {
                        depth = Math.max(top - (v261 ? b[1] : minY), depth);
                        double[] f = flow(w, x, y, z, c, env);
                        if (depth < 0.4) {
                            f[0] *= depth;
                            f[1] *= depth;
                            f[2] *= depth;
                        }
                        fx += f[0];
                        fy += f[1];
                        fz += f[2];
                        cells++;
                    }
                }
            }
        }
        if (cells == 0) {
            return false;
        }
        double sq = fx * fx + fy * fy + fz * fz;
        if (v261) {
            if (Math.abs(Math.sqrt(sq) - Math.sqrt(FLOAT_TINY)) < FLOW_EDGE) {
                throw flowEdge();
            }
            if (sq < FLOAT_TINY) {
                return true;
            }
        } else if (!(Math.sqrt(sq) > 0.0)) {
            return true;
        }
        double strength = 0.014;
        if (!water) {
            if (env.fastLava < 0) {
                // the platform could not tell how fast the lava of this world is
                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("corrente di lava", "lava current"));
            }
            strength = env.fastLava > 0 ? 0.007 : 0.0023333333333333335;
        }
        double inv = 1.0 / (double) cells;
        fx *= inv;
        fy *= inv;
        fz *= inv;
        if (env.mover != Env.PLAYER) {
            // an entity that is not a player pushes with the averaged flow normalized (1.21.11 bytecode);
            // the 26.1+ fluid code was compared for the player only
            if (v261 || env.vfp26) {
                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("corrente per un'altra versione", "current of another version"));
            }
            if (Math.abs(Math.sqrt(fx * fx + fy * fy + fz * fz) - normalizeZero(env.protocol)) < FLOW_EDGE) {
                throw flowEdge();
            }
            double[] u = normalize(fx, fy, fz, env.protocol);
            fx = u[0];
            fy = u[1];
            fz = u[2];
        }
        fx *= strength;
        fy *= strength;
        fz *= strength;
        double len = Math.sqrt(fx * fx + fy * fy + fz * fz);
        int stillX = under(Math.abs(s.vx), 0.003);
        int stillZ = under(Math.abs(s.vz), 0.003);
        int shortPush = under(len, MIN_PUSH);
        if (stillX >= 0 && stillZ >= 0 && shortPush >= 0) {
            if (stillX == 0 || stillZ == 0 || shortPush == 0
                    || Math.abs(len - normalizeZero(env.protocol)) < FLOW_EDGE) {
                throw flowEdge();
            }
            double[] u = normalize(fx, fy, fz, env.protocol);
            fx = u[0] * MIN_PUSH;
            fy = u[1] * MIN_PUSH;
            fz = u[2] * MIN_PUSH;
        }
        s.vx += fx;
        s.vy += fy;
        s.vz += fz;
        return true;
    }

    /**
     * FlowingFluid.getFlow, normalized. Each side with no liquid or the same one gives the height
     * difference (a side without liquid that does not block motion counts the same liquid below it, 0.8888889
     * lower); a falling liquid with a solid face beside it (or above that) adds (0, -6, 0) to the normalized sum.
     * Every cell read must not have changed lately ({@link Env#flowChangedAfter}); a block the engine cannot tell is
     * out of the model only where it decides.
     */
    static double[] flow(CollisionSnapshot w, int x, int y, int z, CellInfo c, Env env) {
        float own = c.ownHeight();
        double dx = 0.0;
        double dz = 0.0;
        for (int[] d : FLOW_DIRS) {
            CellInfo n = flowCell(w, x + d[0], y, z + d[1], env);
            if (!affectsFlow(n, c)) {
                continue;
            }
            float nh = n.fluid == c.fluid ? n.ownHeight() : 0.0F;
            float distance = 0.0F;
            if (nh == 0.0F) {
                CellInfo below = flowCell(w, x + d[0], y - 1, z + d[1], env);
                if (affectsFlow(below, c)) {
                    float bh = below.fluid == c.fluid ? below.ownHeight() : 0.0F;
                    if (bh > 0.0F) {
                        float fall = own - (bh - 0.8888889F);
                        // blocksMotion is asked only where it decides
                        if (fall != 0.0F && !blocksFlow(n)) {
                            distance = fall;
                        }
                    }
                }
            } else if (nh > 0.0F) {
                distance = own - nh;
            }
            if (distance != 0.0F) {
                dx += (double) ((float) d[0] * distance);
                dz += (double) ((float) d[1] * distance);
            }
        }
        double dy = 0.0;
        if (c.fluidFalling) {
            boolean solid = false;
            boolean unsure = false;
            for (int[] d : FLOW_DIRS) {
                int side = solidFace(flowCell(w, x + d[0], y, z + d[1], env), c);
                if (side <= 0) {
                    int above = solidFace(flowCell(w, x + d[0], y + 1, z + d[1], env), c);
                    unsure |= side == 0 || above == 0;
                    side = above;
                }
                if (side > 0) {
                    solid = true;
                    break;
                }
            }
            if (solid) {
                double[] u = normalize(dx, 0.0, dz, env.protocol);
                dx = u[0];
                dy = u[1] + -6.0;
                dz = u[2];
            } else if (unsure) {
                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("cascata accanto a un blocco non pieno",
                        "waterfall next to a non-full block"));
            }
        }
        return normalize(dx, dy, dz, env.protocol);
    }

    /** a cell a current reads, if it did not change after Env.flowChangedAfter (the client may not have it). */
    private static CellInfo flowCell(CollisionSnapshot w, int x, int y, int z, Env env) {
        CellInfo c = cell(w, x, y, z);
        long at = w.changedAt(x, y, z);
        if (at != 0L && at > env.flowChangedAfter) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("corrente che cambia", "changing current"));
        }
        return c;
    }

    /**
     * BlockState.blocksMotion of a side without liquid: a full cube and the solid blocks without a collision
     * ({@link CellInfo#flowBarrier}) block, another block without a collision does not (cobweb and bamboo sapling
     * included); a shape that is not a full cube is not decided.
     */
    private static boolean blocksFlow(CellInfo n) {
        if (!n.has(CellInfo.COMPLEX)) {
            if (n.fullCube || n.flowBarrier) {
                return true;
            }
            if (n.boxes.length == 0) {
                return false;
            }
        }
        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("liquido accanto a un blocco non pieno",
                "liquid next to a non-full block"));
    }

    /**
     * FlowingFluid.isSolidFace for a horizontal side: 1 yes, -1 no, 0 the engine cannot tell. The same
     * liquid and ice (IceBlock) are not, a full cube is, a block without a collision is not; the other shapes,
     * powder snow and the complex blocks are not decided.
     */
    private static int solidFace(CellInfo n, CellInfo c) {
        if (n.fluid == c.fluid || n.name.equals("ICE") || n.name.equals("FROSTED_ICE")) {
            return -1;
        }
        if (n.has(CellInfo.COMPLEX) || n.stuck == CellInfo.STUCK_POWDER) {
            return 0;
        }
        if (n.fullCube) {
            return 1;
        }
        return n.boxes.length == 0 ? -1 : 0;
    }

    /** {@code v < limit}: 1 surely, -1 surely not, 0 within FLOW_EDGE of it. */
    private static int under(double v, double limit) {
        return v < limit - FLOW_EDGE ? 1 : v >= limit + FLOW_EDGE ? -1 : 0;
    }

    private static OutOfModel flowEdge() {
        return new OutOfModel(dev.prisma.ac.gui.Lang.t("corrente al limite di una soglia", "current at a threshold edge"));
    }

    /** Vec3.normalize: zero under 1.0E-4 up to 1.21.1, under 1.0E-5F since. */
    private static double[] normalize(double x, double y, double z, int protocol) {
        double len = Math.sqrt(x * x + y * y + z * z);
        return len < normalizeZero(protocol) ? new double[3] : new double[]{x / len, y / len, z / len};
    }

    private static double normalizeZero(int protocol) {
        return protocol <= PROTOCOL_1_21_1 ? 1.0E-4 : FLOAT_TINY;
    }

    // =====================================================================
    //  the bubble columns
    // =====================================================================

    /** an out of model met by the bubble column code, tagged (see {@link PlayerPhysics.Result#bubbleOut}). */
    static OutOfModel bubbleOut(OutOfModel out) {
        return out.bubble ? out : new OutOfModel(out.getMessage(), true);
    }

    /**
     * is there a bubble column in the cells the tick's box swept (the hull of the box at the start and at
     * the end of the move, a little wider than the visit)? A column of unknown direction there is out of the model.
     * An unrecorded move starts and ends where the player stands.
     */
    static boolean bubbleNear(Move mv, double width, double height, CollisionSnapshot w) {
        double half = width / 2.0;
        double e = InsideBlocks.EPSILON - InsideBlocks.EDGE;
        int x0 = CollisionSnapshot.floor(Math.min(mv.fromX, mv.toX) - half + e);
        int x1 = CollisionSnapshot.floor(Math.max(mv.fromX, mv.toX) + half - e);
        int y0 = CollisionSnapshot.floor(Math.min(mv.fromY, mv.toY) + e);
        int y1 = CollisionSnapshot.floor(Math.max(mv.fromY, mv.toY) + height - e);
        int z0 = CollisionSnapshot.floor(Math.min(mv.fromZ, mv.toZ) - half + e);
        int z1 = CollisionSnapshot.floor(Math.max(mv.fromZ, mv.toZ) + half - e);
        boolean found = false;
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    CellInfo c = w.get(x, y, z);
                    if (c == null) {
                        continue;
                    }
                    if (c.has(CellInfo.BUBBLE)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column"));
                    }
                    found |= c.has(CellInfo.BUBBLE_UP | CellInfo.BUBBLE_DOWN);
                }
            }
        }
        return found;
    }

    /**
     * BubbleColumnBlock.entityInside for every cell Entity.checkInsideBlocks visits, in its
     * order ({@link InsideBlocks}). The column pushes only when the box of that step touches it (the flag); its cell
     * is consumed at the first visit either way. A long step, a box at the edge of a column ({@link InsideBlocks#EDGE})
     * and a player who may be flying (Player.onAboveBubbleColumn / onInsideBubbleColumn push only when not flying)
     * are out of the model. A boat ({@link Env#BOAT}) is pushed from inside a column only.
     */
    static void bubbles(State s, Env env, Move mv, double width, double height, CollisionSnapshot w, Trace k,
                        boolean slid) {
        InsideBlocks.visit(mv.fromX, mv.fromY, mv.fromZ, mv.toX, mv.toY, mv.toZ, mv.recorded, mv.askX, mv.askZ,
                width / 2.0, height, (x, y, z, flag, longStep, edge) -> {
                    CellInfo c = cell(w, x, y, z);
                    if (c.has(CellInfo.BUBBLE)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column"));
                    }
                    if (!c.has(CellInfo.BUBBLE_UP | CellInfo.BUBBLE_DOWN)) {
                        return;
                    }
                    if (longStep) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("passo lungo in una colonna di bolle", "long step in a bubble column"));
                    }
                    if (edge) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("al bordo di una colonna di bolle", "at the edge of a bubble column"));
                    }
                    if (!flag) {
                        return;
                    }
                    if (env.mayFly) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("volo vicino a una colonna di bolle", "flight near a bubble column"));
                    }
                    if (slid) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("miele e bolle nello stesso tick", "honey and bubbles in the same tick"));
                    }
                    CellInfo above = bubbleAbove(env, w, x, y, z);
                    boolean onTop = above.boxes.length == 0 && above.fluid == CellInfo.NO_FLUID;
                    if (onTop && env.mover == Env.BOAT) {
                        // AbstractBoat.onAboveBubbleColumn moves nothing on the client
                        return;
                    }
                    if (bubblePush(s, c.has(CellInfo.BUBBLE_DOWN), onTop)) {
                        k.y = 0.0;
                    }
                    k.special = true;
                    k.bubbled = true;
                });
    }

    /**
     * the cell above the column at (x, y, z), which tells a push from above from one from inside. A cell
     * whose shape depends on who touches it (scaffolding, powder snow) or on its position, and a column or a cell above
     * changed too lately for the client to have seen it, are out of the model.
     */
    private static CellInfo bubbleAbove(Env env, CollisionSnapshot w, int x, int y, int z) {
        CellInfo above = cell(w, x, y + 1, z);
        if (above.has(CellInfo.COMPLEX) || above.has(CellInfo.SCAFFOLDING) || above.stuck == CellInfo.STUCK_POWDER) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("blocco incerto sopra una colonna di bolle", "uncertain block above a bubble column"));
        }
        long at = Math.max(w.changedAt(x, y, z), w.changedAt(x, y + 1, z));
        if (at != 0L && at > env.flowChangedAfter) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle appena cambiata", "bubble column just changed"));
        }
        return above;
    }

    /**
     * Entity.onAboveBubbleColumn ({@code onTop}) or onInsideBubbleColumn, which also resets the fall:
     * only the vertical velocity changes. true = a cap was reached (the velocity no longer follows the previous one).
     */
    static boolean bubblePush(State s, boolean down, boolean onTop) {
        double free = down ? s.vy - 0.03 : s.vy + (onTop ? 0.1 : 0.06);
        double pushed = down ? Math.max(onTop ? -0.9 : -0.3, free) : Math.min(onTop ? 1.8 : 0.7, free);
        s.vy = pushed;
        if (!onTop) {
            s.fallDistance = 0.0;
        }
        return pushed != free;
    }

    /**
     * Entity.checkInsideBlocks as 1.21.1 runs it, inside move before the block speed factor: every
     * cell of the box at the new position (shrunk by 1e-7), x then y then z, each column pushing once, flying or not,
     * with the old test of the cell above (BlockState.isAir: only air pushes from above). 0 = no push, 1 = pushed,
     * 2 = pushed with a cap reached. A column that a box moved by {@link InsideBlocks#EDGE} would gain or lose is out
     * of the model.
     */
    static int bubblesLegacy(State s, Env env, double width, double height, CollisionSnapshot w) {
        double[] b = box(s.x, s.y, s.z, width, height);
        double g = 1.0E-7;
        double m = InsideBlocks.EDGE;
        int x0 = CollisionSnapshot.floor(b[0] + g);
        int y0 = CollisionSnapshot.floor(b[1] + g);
        int z0 = CollisionSnapshot.floor(b[2] + g);
        int x1 = CollisionSnapshot.floor(b[3] - g);
        int y1 = CollisionSnapshot.floor(b[4] - g);
        int z1 = CollisionSnapshot.floor(b[5] - g);
        boolean found = false;
        for (int x = CollisionSnapshot.floor(b[0] + g - m); x <= CollisionSnapshot.floor(b[3] - g + m); x++) {
            for (int y = CollisionSnapshot.floor(b[1] + g - m); y <= CollisionSnapshot.floor(b[4] - g + m); y++) {
                for (int z = CollisionSnapshot.floor(b[2] + g - m); z <= CollisionSnapshot.floor(b[5] - g + m); z++) {
                    CellInfo c = w.get(x, y, z);
                    if (c == null) {
                        continue;
                    }
                    if (c.has(CellInfo.BUBBLE)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column"));
                    }
                    if (!c.has(CellInfo.BUBBLE_UP | CellInfo.BUBBLE_DOWN)) {
                        continue;
                    }
                    found = true;
                    boolean inner = x >= CollisionSnapshot.floor(b[0] + g + m) && x <= CollisionSnapshot.floor(b[3] - g - m)
                            && y >= CollisionSnapshot.floor(b[1] + g + m) && y <= CollisionSnapshot.floor(b[4] - g - m)
                            && z >= CollisionSnapshot.floor(b[2] + g + m) && z <= CollisionSnapshot.floor(b[5] - g - m);
                    if (!inner) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("al bordo di una colonna di bolle", "at the edge of a bubble column"));
                    }
                }
            }
        }
        if (!found) {
            return 0;
        }
        int out = 0;
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    CellInfo c = cell(w, x, y, z);
                    if (!c.has(CellInfo.BUBBLE_UP | CellInfo.BUBBLE_DOWN)) {
                        continue;
                    }
                    String above = bubbleAbove(env, w, x, y, z).name;
                    boolean air = above.equals("AIR") || above.equals("CAVE_AIR") || above.equals("VOID_AIR");
                    out = Math.max(out, bubblePush(s, c.has(CellInfo.BUBBLE_DOWN), air) ? 2 : 1);
                }
            }
        }
        return out;
    }
}
