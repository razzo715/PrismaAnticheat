package dev.prisma.ac.check;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.ExactEngine;

/**
 * crawling (the SWIMMING pose out of the water: Player.updatePlayerPose when the 0.6 box fits and the
 * 1.5 one does not) for the checks that need the eyes or the box of the pose.
 *
 * <h3>Sources</h3>
 * The server's pose ({@link MovementContext#crawling}) follows the client's by a tick or two; the exact engine
 * sees the pose of each movement from its own geometry ({@link ExactEngine#crawlPose}). Both agree away from a
 * change: then the pose is certain. Near a change (ping + 300 ms after the server's pose changed, or a movement the
 * engine judged with both poses) or when they disagree, either pose may hold: the checks then try both, as they do
 * for the sneak key.
 */
public final class CrawlPose {

    /** Standing or crouching. */
    public static final int UPRIGHT = 0;
    /** Crawling: the eyes at 0.4, the box 0.6 high. */
    public static final int CRAWLING = 1;
    /** Either pose may hold. */
    public static final int EITHER = 2;

    /** Pose.SWIMMING: EntityDimensions 0.6 x 0.6, eyes at 0.4. */
    public static final double EYE = 0.4;
    public static final double HEIGHT = 0.6;

    private CrawlPose() {
    }

    /** {@link #UPRIGHT}, {@link #CRAWLING} or {@link #EITHER}, now. */
    public static int of(PlayerData data) {
        MovementContext c = data.getContext();
        ExactEngine engine = data.getExactEngine();
        int seen = engine == null ? 0 : engine.crawlPose;
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        if (seen == 3 || MovementContext.recent(c.crawlChangedAt, hold)) {
            return EITHER;
        }
        if (seen == 0) {
            // the engine did not judge the last movement: the server's pose, steady for ping + 300 ms
            return c.crawling ? CRAWLING : UPRIGHT;
        }
        if ((seen == 2) != c.crawling) {
            return EITHER;
        }
        return c.crawling ? CRAWLING : UPRIGHT;
    }

    /**
     * The eye heights to try: {@code upright} (the standing or crouching ones, already scaled) when upright, the
     * crawling one alone when crawling, all of them in doubt.
     */
    public static double[] eyes(PlayerData data, double[] upright, double scale) {
        switch (of(data)) {
            case CRAWLING:
                return new double[]{EYE * scale};
            case EITHER: {
                double[] all = java.util.Arrays.copyOf(upright, upright.length + 1);
                all[upright.length] = EYE * scale;
                return all;
            }
            default:
                return upright;
        }
    }
}
