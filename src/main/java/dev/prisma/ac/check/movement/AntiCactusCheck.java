package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - Anti Cactus.
 *
 * <h3>The vanilla rule</h3>
 * Cactus is not a full block: its collision shape is inset by
 * 1/16 of a block on each side and is 15/16 high. Someone walking against it
 * stops with the bounding box 1/16 INSIDE the cactus cell, and the server pricks them
 * (the damage arrives when the bounding box enters the cell). Someone standing on top
 * stays at 15/16, inside the cell, and gets pricked all the same.
 *
 * <h3>The cheat</h3>
 * Anti cactus (Wurst AntiCactus, Meteor Collisions, LiquidBounce...) turns the
 * cactus into a FULL block client side: the player stops exactly on the
 * edge of the cell, outside the cell, and the server never pricks them. The
 * position it sends is therefore impossible for a vanilla client:
 * <ul>
 *   <li><b>A - invisible wall</b>: it declares it bumped into something
 *       (collision flag of 1.21.2+) while moving towards a cactus, with the
 *       bounding box stopped EXACTLY on the edge of the cell, and in the sixteenth of a
 *       block separating it from the real shape of the cactus there is nothing
 *       (no block, no entity): a vanilla client would have moved
 *       forward by 1/16;</li>
 *   <li><b>B - standing on nothing</b>: it declares it is on the ground with its feet
 *       EXACTLY at the height of the top of a cactus cell, with
 *       nothing below in the sixteenth separating it from the real top (15/16).</li>
 * </ul>
 * The positions arrive from the client as exact doubles and vanilla
 * computes them against the real shapes: the exact edge of the cell (within 1e-7) with
 * 1/16 of empty space in front does not come out of an unmodified client. A wrong
 * bounding box (scale, height) only makes the match fail: never a flag.
 *
 * <h3>Mitigation</h3>
 * With {@code damage 1} the server pricks anyway: one cactus damage as in
 * vanilla for each case, and for as long as the player stays still at that point.
 *
 * Packets are read on the Netty thread, the world is looked at on the main
 * thread with {@link #judge}: the geometry goes through {@link Shapes}, so the
 * bench tests it without a server.
 */
public final class AntiCactusCheck extends Check {

    /** The REAL shapes of the world, as the server sees them. */
    public interface Shapes {
        /** Is there a cactus in the cell? */
        boolean cactus(int x, int y, int z);

        /** Does the region touch a real collision shape (blocks, solid entities)? */
        boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
    }

    /** The gap between the edge of the cell and the real shape of the cactus. */
    private static final double GAP = 1.0 / 16.0;
    /** "Exactly on the edge": vanilla positions against a full block land there within 1e-12. */
    private static final double EDGE = 1.0E-7;

    // ---- from the Netty thread ----
    /** Last movement with a declared collision: {x, y, z, dx, dz, ms}. */
    private volatile double[] wallCandidate;
    /** Last "on ground" movement with the feet at an integer height: {x, y, z, ms}. */
    private volatile double[] topCandidate;

    // ---- main thread ----
    private double score;
    /**
     * Where they were last caught, to prick them as long as they stay against the
     * cactus (even sliding along the wall): {axis 0=x 1=y 2=z, direction,
     * coordinate of the position on that axis}.
     */
    private double[] contact;
    private long lastSting;

    public AntiCactusCheck(PlayerData data) {
        super(data, "Movement", "anticactus");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (update.isHorizontalCollision()) {
            wallCandidate = new double[]{update.getX(), update.getY(), update.getZ(),
                    update.getDeltaX(), update.getDeltaZ(), now};
        }
        double y = update.getY();
        if (update.isOnGround() && Math.abs(y - Math.rint(y)) < EDGE) {
            topCandidate = new double[]{update.getX(), y, update.getZ(), now};
        }
    }

    /** true if there is something to look at in the world (avoids the scan when not needed). */
    public boolean hasCandidates() {
        return wallCandidate != null || topCandidate != null || contact != null;
    }

    /**
     * MAIN THREAD, once per tick.
     *
     * @param world the real shapes around the player
     * @param scale the player's scale (attribute), for the width of the bounding box
     * @return true if the server must prick the player now (mitigation)
     */
    public boolean judge(Shapes world, double scale) {
        long now = dev.prisma.ac.util.Clock.millis();
        double[] wall = wallCandidate;
        wallCandidate = null;
        double[] top = topCandidate;
        topCandidate = null;
        boolean judgeable = isEnabled() && !data.isBedrockClient() && !data.isInVehicle()
                && !data.recentlyTeleported() && !data.isSpectator() && !data.getContext().creative;
        boolean sting = false;
        double half = 0.3 * (scale > 0.0 ? scale : 1.0);
        double height = 1.8 * (scale > 0.0 ? scale : 1.0);
        long fresh = Math.max(0, data.getTransactionPing()) + 300L;
        if (judgeable && wall != null && now - (long) wall[5] < 1000L) {
            String hit = wall(world, wall[0], wall[1], wall[2], wall[3], wall[4], half, height);
            if (hit != null && changedNear(wall[0], wall[1], wall[2], half + GAP, height, fresh)) {
                // a block that just changed: the client may have bumped into the old one
                hit = null;
            }
            if (hit != null) {
                bump(dev.prisma.ac.gui.Lang.t("A: fermo contro un cactus sul bordo della cella ", "A: stopped against a cactus at the cell edge ") + hit
                        + dev.prisma.ac.gui.Lang.t(" (il cactus vero e' 1/16 piu' in la': vuoto)", " (the real cactus is 1/16 further away: empty)"));
                boolean alongX = hit.startsWith("x");
                double sign = alongX ? Math.signum(wall[3]) : Math.signum(wall[4]);
                contact = new double[]{alongX ? 0 : 2, sign, alongX ? wall[0] : wall[2]};
                sting = true;
            }
        }
        if (judgeable && top != null && now - (long) top[3] < 1000L) {
            String on = top(world, top[0], top[1], top[2], half);
            if (on != null && changedNear(top[0], top[1] - 1.0, top[2], half, 1.0, fresh)) {
                on = null;
            }
            if (on != null) {
                bump(dev.prisma.ac.gui.Lang.t("B: in piedi sopra un cactus ", "B: standing on top of a cactus ") + on + dev.prisma.ac.gui.Lang.t(" a quota ", " at height ") + round(top[1])
                        + dev.prisma.ac.gui.Lang.t(" (la cima vera e' 1/16 piu' in basso: vuoto)", " (the real top is 1/16 lower: empty)"));
                contact = new double[]{1, -1, top[1]};
                sting = true;
            }
        }
        // As long as they stay against the cactus (same coordinate on the axis of
        // contact, cactus still next to them), the cactus pricks.
        double[] c = contact;
        if (c != null && !sting) {
            double px = data.getLastX();
            double py = data.getLastY();
            double pz = data.getLastZ();
            double along = c[0] == 0 ? px : c[0] == 1 ? py : pz;
            if (along != c[2] || !stillTouching(world, (int) c[0], c[1], px, py, pz, half, height)) {
                contact = null;
            } else {
                sting = now - lastSting >= 500L;
            }
        }
        if (sting && judgeable && setting("damage", 1.0) >= 0.5) {
            lastSting = now;
            return true;
        }
        return false;
    }

    /** Is the cactus still next to the contact face? */
    private static boolean stillTouching(Shapes world, int axis, double sign, double x, double y, double z,
                                         double half, double height) {
        int y0 = floor(y + EDGE);
        int y1 = floor(y + height - EDGE);
        if (axis == 1) {
            int by = (int) Math.rint(y) - 1;
            return anyCactus(world, floor(x - half + EDGE), floor(x + half - EDGE), by, by,
                    floor(z - half + EDGE), floor(z + half - EDGE));
        }
        if (axis == 0) {
            double face = sign > 0 ? x + half : x - half;
            int cell = sign > 0 ? (int) Math.rint(face) : (int) Math.rint(face) - 1;
            return anyCactus(world, cell, cell, y0, y1, floor(z - half + EDGE), floor(z + half - EDGE));
        }
        double face = sign > 0 ? z + half : z - half;
        int cell = sign > 0 ? (int) Math.rint(face) : (int) Math.rint(face) - 1;
        return anyCactus(world, floor(x - half + EDGE), floor(x + half - EDGE), y0, y1, cell, cell);
    }

    /**
     * A: bounding box stopped on the edge of a cactus cell, while moving towards
     * it, with 1/16 of empty space in front. Returns "x ..." or "z ..." with the cell,
     * or null.
     */
    static String wall(Shapes world, double x, double y, double z, double dx, double dz,
                       double half, double height) {
        int y0 = floor(y + EDGE);
        int y1 = floor(y + height - EDGE);
        // +X / -X
        if (dx > 1.0E-4 || dx < -1.0E-4) {
            double face = dx > 0 ? x + half : x - half;
            if (Math.abs(face - Math.rint(face)) < EDGE) {
                int cell = dx > 0 ? (int) Math.rint(face) : (int) Math.rint(face) - 1;
                int z0 = floor(z - half + EDGE);
                int z1 = floor(z + half - EDGE);
                if (anyCactus(world, cell, cell, y0, y1, z0, z1)) {
                    double a = dx > 0 ? face : face - GAP + 1.0E-3;
                    double b = dx > 0 ? face + GAP - 1.0E-3 : face;
                    if (!world.collides(a, y + EDGE, z - half + EDGE, b, y + height, z + half - EDGE)) {
                        return "x " + cell + "," + y0 + "," + z0;
                    }
                }
            }
        }
        // +Z / -Z
        if (dz > 1.0E-4 || dz < -1.0E-4) {
            double face = dz > 0 ? z + half : z - half;
            if (Math.abs(face - Math.rint(face)) < EDGE) {
                int cell = dz > 0 ? (int) Math.rint(face) : (int) Math.rint(face) - 1;
                int x0 = floor(x - half + EDGE);
                int x1 = floor(x + half - EDGE);
                if (anyCactus(world, x0, x1, y0, y1, cell, cell)) {
                    double a = dz > 0 ? face : face - GAP + 1.0E-3;
                    double b = dz > 0 ? face + GAP - 1.0E-3 : face;
                    if (!world.collides(x - half + EDGE, y + EDGE, a, x + half - EDGE, y + height, b)) {
                        return "z " + x0 + "," + y0 + "," + cell;
                    }
                }
            }
        }
        return null;
    }

    /** B: feet at the top of a cactus cell, with 1/16 of empty space below. Returns the cell, or null. */
    static String top(Shapes world, double x, double y, double z, double half) {
        int by = (int) Math.rint(y) - 1;
        int x0 = floor(x - half + EDGE);
        int x1 = floor(x + half - EDGE);
        int z0 = floor(z - half + EDGE);
        int z1 = floor(z + half - EDGE);
        if (!anyCactus(world, x0, x1, by, by, z0, z1)) {
            return null;
        }
        if (world.collides(x - half + EDGE, y - GAP + 1.0E-3, z - half + EDGE, x + half - EDGE, y - EDGE,
                z + half - EDGE)) {
            return null;
        }
        return x0 + "," + by + "," + z0;
    }

    /** Has some block around the bounding box changed recently (the client may see the old one)? */
    private boolean changedNear(double x, double y, double z, double half, double height, long millis) {
        for (int bx = floor(x - half); bx <= floor(x + half); bx++) {
            for (int by = floor(y); by <= floor(y + height); by++) {
                for (int bz = floor(z - half); bz <= floor(z + half); bz++) {
                    if (data.blockChangedRecently(bx, by, bz, millis)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean anyCactus(Shapes world, int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int bx = x0; bx <= x1; bx++) {
            for (int by = y0; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    if (world.cactus(bx, by, bz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void bump(String info) {
        score += 1.0;
        data.debug("&7anticactus: " + info);
        if (score > setting("maxBuffer", 1.0)) {
            score = 0.0;
            fail(info);
        }
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
