package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

/**
 * v9: CHECK - Nuker (breaking blocks without looking at them, through walls, in
 * bursts). Ideas from Grim's "breaking" family (WrongBreak, etc.),
 * rewritten.
 *
 * The client breaks ONLY the block its ray lands on at the start of the tick: the
 * first block (selection shape, like vanilla) along the view, within
 * reach. A nuker breaks the surrounding blocks without looking at them, or through
 * other blocks.
 *
 * The server redoes the ray with the exact rotation of the action (the one of the
 * movement in the same client tick, see PlayerData#rotationsForAction)
 * and with the possible eye heights:
 * <ul>
 *   <li><b>A - not looking at it</b>: no ray passes through the broken
 *       block;</li>
 *   <li><b>B - through a block</b>: the ray passes through the block, but
 *       first meets another block (one that has not just changed);</li>
 *   <li><b>C - hidden face</b>: the face declared in the packet is
 *       turned away from the eyes;</li>
 *   <li><b>D - burst</b> (client without tick end): more than
 *       {@code maxPerSecond} blocks broken in one second. On 1.21.2+ breaking C
 *       already covers it (two blocks in the same tick).</li>
 * </ul>
 * Breaks done by other plugins (vein miner, tree feller) have no
 * digging packet for that block and are not judged.
 */
public final class NukerCheck extends Check {

    /**
     * Stamps of the digging packets: {x, y, z, rotation seq, client tick, ms, face, start (1 = START), position
     * it started from x, y, z (double bits, NaN if unknown)}.
     */
    private final java.util.concurrent.ConcurrentLinkedDeque<long[]> stamps =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.ArrayDeque<Long> breaks = new java.util.ArrayDeque<>();

    public NukerCheck(PlayerData data) {
        super(data, "World", "nuker");
    }

    /** Netty: START or FINISHED on a block (without knowing which one or from where: the bench). */
    public void onDigPacket(int x, int y, int z, int faceId) {
        onDigPacket(x, y, z, faceId, false, null);
    }

    /**
     * Netty: START or FINISHED on a block.
     *
     * @param start 0.12.1: true for START (the click that fires PlayerInteractEvent LEFT_CLICK_BLOCK)
     * @param from  0.12.1: the last position that arrived. The client sends the dig BEFORE its tick's movement:
     *              it is the position it aimed from, while the main thread, when it handles the click, may
     *              already have the movements of later ticks (many clicks in a row arrive together).
     */
    public void onDigPacket(int x, int y, int z, int faceId, boolean start, double[] from) {
        long nan = Double.doubleToRawLongBits(Double.NaN);
        boolean known = from != null && from.length >= 3 && !Double.isNaN(from[0]);
        stamps.addLast(new long[]{x, y, z, data.getRotationSeq(), data.getClientTick(), Clock.millis(), faceId,
                start ? 1 : 0,
                known ? Double.doubleToRawLongBits(from[0]) : nan,
                known ? Double.doubleToRawLongBits(from[1]) : nan,
                known ? Double.doubleToRawLongBits(from[2]) : nan});
        while (stamps.size() > 32) {
            stamps.pollFirst();
        }
    }

    /**
     * 0.12.1: the clicks (START) on that block in the last {@code withinMs}, most recent first. With high CPS
     * the same block is clicked several times in a row and the packets arrive together: when the main thread
     * handles a click, the "most recent" stamp may already be the one of the next click (different rotation,
     * different eyes).
     */
    public java.util.List<long[]> recentClicks(int x, int y, int z, long withinMs) {
        long now = Clock.millis();
        java.util.List<long[]> out = new java.util.ArrayList<>(4);
        java.util.Iterator<long[]> it = stamps.descendingIterator();
        while (it.hasNext()) {
            long[] s = it.next();
            if (now - s[5] > withinMs) {
                break;
            }
            if (s.length > 7 && s[7] == 1 && s[0] == x && s[1] == y && s[2] == z) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * 0.12.1: did the player dig (START or FINISHED) that block in the last {@code withinMs}? Then their
     * client may already have removed it from its own world (predicted break) while the server still has it:
     * break rejected, protected zone, lag. The client does not see a "wall" like that.
     */
    public boolean dugRecently(int x, int y, int z, long withinMs) {
        long now = Clock.millis();
        java.util.Iterator<long[]> it = stamps.descendingIterator();
        while (it.hasNext()) {
            long[] s = it.next();
            if (now - s[5] > withinMs) {
                return false;
            }
            if (s[0] == x && s[1] == y && s[2] == z) {
                return true;
            }
        }
        return false;
    }

    /** 0.12.1: the position (feet) the click of a stamp started from, or null if unknown. */
    public static double[] stampPosition(long[] s) {
        if (s == null || s.length < 11) {
            return null;
        }
        double x = Double.longBitsToDouble(s[8]);
        if (Double.isNaN(x)) {
            return null;
        }
        return new double[]{x, Double.longBitsToDouble(s[9]), Double.longBitsToDouble(s[10])};
    }

    /** Main thread: the most recent digging packet for that block (within 3 s), or null. */
    public long[] findStamp(int x, int y, int z) {
        long now = Clock.millis();
        java.util.Iterator<long[]> it = stamps.descendingIterator();
        while (it.hasNext()) {
            long[] s = it.next();
            if (now - s[5] > 3000L) {
                break;
            }
            if (s[0] == x && s[1] == y && s[2] == z) {
                return s;
            }
        }
        return null;
    }

    /**
     * Main thread, after the ray redone by WorldListener.
     *
     * @param rayHitsTarget a candidate ray meets the broken block FIRST
     * @param rayCrosses    a candidate ray crosses the broken block (even after others)
     * @param blockerInfo   what was in front, for the message
     * @param faceHidden    the declared face is behind all the eyes
     */
    public void onBreakJudged(boolean rayHitsTarget, boolean rayCrosses, String blockerInfo, boolean faceHidden,
                              int x, int y, int z) {
        if (!isEnabled()) {
            return;
        }
        double weight = 0.0;
        StringBuilder reason = new StringBuilder();
        if (!rayHitsTarget) {
            if (!rayCrosses) {
                weight += 1.0;
                reason.append(dev.prisma.ac.gui.Lang.t("A: rotto senza guardarlo (", "A: broken without looking at it (")).append(x).append(',').append(y).append(',').append(z)
                        .append(") ");
            } else if (blockerInfo != null) {
                weight += 1.0;
                reason.append(dev.prisma.ac.gui.Lang.t("B: rotto attraverso ", "B: broken through ")).append(blockerInfo).append(' ');
            }
        }
        if (faceHidden) {
            weight += 1.0;
            reason.append(dev.prisma.ac.gui.Lang.t("C: faccia nascosta ", "C: hidden face "));
        }
        if (weight > 0.0) {
            increaseBuffer(weight, setting("maxBuffer", 3.0), reason.toString().trim());
        } else {
            decreaseBuffer(setting("reward", 0.25));
        }
    }

    /** Main thread: a break by the player (for D, client without tick end). */
    public void onBreakCounted() {
        if (!isEnabled() || data.supportsTickEnd()) {
            return;
        }
        long now = Clock.millis();
        breaks.addLast(now);
        while (!breaks.isEmpty() && now - breaks.peekFirst() > 1000L) {
            breaks.pollFirst();
        }
        int max = (int) setting("maxPerSecond", 22.0);
        if (breaks.size() > max) {
            breaks.clear();
            increaseBuffer(1.0, setting("maxBuffer", 3.0), dev.prisma.ac.gui.Lang.t("D: piu' di ", "D: more than ") + max + dev.prisma.ac.gui.Lang.t(" blocchi in un secondo", " blocks in one second"));
        }
    }

    /**
     * Is the face {@code face} (0 down, 1 up, 2 north, 3 south, 4 west, 5 east)
     * of the block shape {@code box} (world coordinates) turned
     * away from ALL the possible eyes?
     */
    public static boolean faceHidden(int face, double[] box, double feetX, double feetY, double feetZ,
                                     double minEye, double maxEye, double slack) {
        double minX = feetX - slack;
        double maxX = feetX + slack;
        double minY = feetY + minEye - slack;
        double maxY = feetY + maxEye + slack;
        double minZ = feetZ - slack;
        double maxZ = feetZ + slack;
        // 0.12.1 (found with a Baritone test run): eyes inside the broken block. The vanilla ray that starts inside the block's shape
        // hits it immediately and declares the face OPPOSITE to the view (VoxelShape.clip: looking down, the
        // "up" face), whatever the eye position. It happens when breaking powder snow from inside (depth
        // 2: the eyes are in the snow) or the block where the head got stuck: every face is possible, as
        // in scaffold C.
        if (maxX > box[0] && minX < box[3] && maxY > box[1] && minY < box[4] && maxZ > box[2] && minZ < box[5]) {
            return false;
        }
        switch (face) {
            case 0: return minY > box[1];   // down: eyes above the bottom
            case 1: return maxY < box[4];   // up: eyes below the top
            case 2: return minZ > box[2];   // north (-z)
            case 3: return maxZ < box[5];   // south (+z)
            case 4: return minX > box[0];   // west (-x)
            case 5: return maxX < box[3];   // east (+x)
            default: return false;
        }
    }

    /** Version for a full cube at (bx, by, bz). */
    public static boolean faceHidden(int face, int bx, int by, int bz, double feetX, double feetY, double feetZ,
                                     double minEye, double maxEye, double slack) {
        return faceHidden(face, new double[]{bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0},
                feetX, feetY, feetZ, minEye, maxEye, slack);
    }
}
