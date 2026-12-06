package sim;

/**
 * currents and bubble columns for the ridden mobs (horse, pig, strider), carved into the worlds of their
 * benches so that a mount driven at random spends much of its ride in them: a river across an arena, curtains of
 * falling water against walls, a pool full of bubble columns, trenches of columns a mount crosses from the bank. Each
 * method changes the world it is given and returns it; {@link #inForce} tells the ticks spent in them.
 */
final class MountWorlds {

    private MountWorlds() {
    }

    /**
     * A river cut into the floor of an arena (its top at y 64, the floor block at 63) from x0 to x1 and z0 to z1, the
     * bed at y 63 - depth with stone walls under the floor around it, water from y 64 - depth to 63. The top layer
     * flows along +x in stretches of eight cells (levels 0 to 7, a source again after each); the layers under it are
     * falling (liquid above them), the ones against a wall push down. {@code lava}: the same in lava.
     */
    static World river(World w, int x0, int x1, int z0, int z1, int depth, boolean lava) {
        int bed = 63 - depth;
        w.floor(x0 - 1, x1 + 1, z0 - 1, z1 + 1, bed, "STONE");
        for (int y = bed + 1; y <= 62; y++) {
            for (int x = x0 - 1; x <= x1 + 1; x++) {
                w.block(x, y, z0 - 1, "STONE").block(x, y, z1 + 1, "STONE");
            }
            for (int z = z0; z <= z1; z++) {
                w.block(x0 - 1, y, z, "STONE").block(x1 + 1, y, z, "STONE");
            }
        }
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                w.set(x, 63, z, "AIR");
            }
        }
        if (lava) {
            w.lava(x0, x1, bed + 1, 63, z0, z1);
        } else {
            w.water(x0, x1, bed + 1, 63, z0, z1);
        }
        for (int x = x0; x <= x1; x++) {
            int level = Math.floorMod(x - x0, 8);
            if (level > 0) {
                w.level(x, x, 63, 63, z0, z1, level);
            }
            if (depth > 1) {
                w.level(x, x, bed + 1, 62, z0, z1, 8);
            }
        }
        return w;
    }

    /**
     * Curtains of falling water on an arena floor (its top at y 64), every {@code step} cells along x from x0 to x1:
     * two cells of falling water (y 64 to 66, under sources at y 67) from z0 to z1, against a stone wall (y 64 to 67)
     * on their +x side. The cells against the wall push down (a solid side), the others only sideways.
     */
    static World curtains(World w, int x0, int x1, int step, int z0, int z1) {
        for (int x = x0; x + 2 <= x1; x += step) {
            w.water(x, x + 1, 64, 67, z0, z1);
            w.level(x, x + 1, 64, 66, z0, z1, 8);
            for (int y = 64; y <= 67; y++) {
                for (int z = z0; z <= z1; z++) {
                    w.block(x + 2, y, z, "STONE");
                }
            }
        }
        return w;
    }

    /**
     * Bubble columns all over a pool of radius r whose surface is in the cells at y 62, {@code depth} cells deep
     * ({@link BoatLaps#pool}): one every five cells each way, two to four cells wide, up and down in turn; the last
     * one of a row reaches the pool's side, where a mount driven at random spends much of its time. Three in four
     * reach the surface (air above them: pushed from above there), the others stop under a layer of plain water
     * (pushed from inside only).
     */
    static World bubblePool(World w, int r, int depth) {
        int b = 63 - depth;
        int i = 0;
        for (int x0 = -r; x0 < r; x0 += 5) {
            for (int z0 = -r; z0 < r; z0 += 5) {
                int size = 2 + i % 3;
                int top = i % 4 == 3 && depth > 1 ? 61 : 62;
                w.bubbles(x0, side(x0 + size - 1, r), b, top, z0, side(z0 + size - 1, r), i % 2 == 1);
                i++;
            }
        }
        return w;
    }

    /** The far end of a column: the pool's side when the strip left there would be under four cells. */
    private static int side(int end, int r) {
        return r - end < 4 ? r : end;
    }

    /**
     * Trenches two cells deep cut into an arena floor (its top at y 64) from x0 to x1, three cells wide, one every
     * six cells along z from z0 to z1 (the last one against z1 when z1 - z0 - 2 is a multiple of six, so that a mount
     * running along the walls meets them too), filled with water up to y 63 in stretches of three cells along x: a
     * column up, a column down, plain water, again. A mount crosses them from the bank, in and out of the columns
     * from the side.
     */
    static World bubbleTrenches(World w, int x0, int x1, int z0, int z1) {
        for (int z = z0; z + 2 <= z1; z += 6) {
            river(w, x0, x1, z, z + 2, 2, false);
            for (int x = x0; x <= x1; x++) {
                w.level(x, x, 62, 63, z, z + 2, 0);
                int kind = (x - x0) / 3 % 3;
                if (kind < 2) {
                    w.bubbles(x, x, 62, 63, z, z + 2, kind == 1);
                }
            }
        }
        return w;
    }

    /**
     * Does the box with its feet at (x, y, z) touch a cell of flowing or falling liquid or a bubble column? (A still
     * source next to a current flows too: these are the ticks surely in a force, not all of them.)
     */
    static boolean inForce(World w, double x, double y, double z, double width, double height) {
        double half = width / 2.0;
        for (int cx = (int) Math.floor(x - half); cx <= (int) Math.floor(x + half); cx++) {
            for (int cy = (int) Math.floor(y); cy <= (int) Math.floor(y + height); cy++) {
                for (int cz = (int) Math.floor(z - half); cz <= (int) Math.floor(z + half); cz++) {
                    if (w.bubbleAt(cx, cy, cz) != null
                            || (w.isWater(cx, cy, cz) || w.isLava(cx, cy, cz)) && w.fluidLevel(cx, cy, cz) > 0) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
