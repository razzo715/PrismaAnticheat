package dev.prisma.ac.record;

import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

/**
 * The #AIM rows of {@code /prisma record} ({@link RecorderService#recordAim}), one at every client tick end: the eyes
 * at tick start, the target as the client drew it, the player and the mob closest to the crosshair, and whether a
 * click arrived in the tick. With them any killaura's aim can be recomputed outside the server on the real data (the
 * bench Traccia replays them). Without a recording running nothing is written.
 */
public final class AimRecorder {

    private final PlayerData data;
    private final ClientEntityView view;

    // ---- eyes at tick start ----
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    /** a click (ATTACK or SWING) arrived in this client tick. */
    private boolean clickThisTick;

    public AimRecorder(PlayerData data, ClientEntityView view) {
        this.data = data;
        this.view = view;
    }

    /** Every packet signal of the player, after the checks ({@link PlayerData#handlePacketSignal}). */
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case MOVE:
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY() + eyeHeight();
                    eyeZ = data.getLastZ();
                }
                break;
            case ATTACK:
            case SWING:
                clickThisTick = true;
                break;
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                } finally {
                    moveSeen = false;
                    clickThisTick = false;
                }
                break;
            default:
                break;
        }
    }

    private double eyeHeight() {
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        return (data.getContext().packetSneaking ? 1.27 : 1.62) * scale;
    }

    private void endTick() {
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY() + eyeHeight();
            eyeZ = data.getLastZ();
        }
        record(data.getRotation().getX(), data.getRotation().getY());
    }

    /**
     * 0.12.1: with /prisma record active, the tick's #AIM line: eyes at tick start, target as the client drew it, box
     * size. Target not judgeable = empty columns.
     * then how long ago the last hit was, and the player closest to the crosshair within
     * {@link RecorderService#NEAR_DISTANCE} blocks, hit or not: who the view is on before the first hit. Then
     * whether a click arrived in the tick: without a hit the aim checks count a tick only with a click.
     * last: the same as for the near player for the mob closest to the crosshair, whose box the target
     * columns do not hold before the first hit on it (the zombie of /prisma target).
     */
    private void record(float yaw, float pitch) {
        dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
        if (plugin == null || plugin.recorder() == null || !plugin.recorder().isRecording(data.getUuid())) {
            return;
        }
        int id = data.getLastAttackedEntityId();
        double[] shown = view.isAcking() ? view.displayCenter(id) : null;
        double[] dims = shown == null ? null : view.boxDims(id);
        StringBuilder sb = new StringBuilder(160);
        sb.append(id).append(',').append(round(eyeX)).append(',').append(round(eyeY)).append(',').append(round(eyeZ));
        if (shown != null && dims != null) {
            for (int i : new int[]{0, 1, 2, 4, 5, 6}) {
                sb.append(',').append(round(shown[i]));
            }
            sb.append(',').append(round(dims[0])).append(',').append(round(dims[1]));
        } else {
            sb.append(",,,,,,,,");
        }
        sb.append(',').append(yaw).append(',').append(pitch);
        long lastHit = data.getLastAttack();
        double[] near = view.isAcking() ? view.nearestToCrosshair(eyeX, eyeY, eyeZ, yaw, pitch,
                RecorderService.NEAR_DISTANCE) : null;
        appendNear(sb, lastHit > 0L ? dev.prisma.ac.util.Clock.millis() - lastHit : -1L, view.isAcking(), near,
                near == null ? null : view.displayCenter((int) near[0]),
                near == null ? null : view.boxDims((int) near[0]));
        sb.append(',').append(clickThisTick ? 1 : 0);
        double[] mob = view.isAcking() ? view.nearestMobToCrosshair(eyeX, eyeY, eyeZ, yaw, pitch,
                RecorderService.NEAR_DISTANCE) : null;
        appendNearest(sb, view.isAcking(), mob, mob == null ? null : view.displayCenter((int) mob[0]),
                mob == null ? null : view.boxDims((int) mob[0]));
        plugin.recorder().recordAim(data.getUuid(), sb.toString());
    }

    /**
     * The #AIM columns after pitch: {@code hitAgo,players,near,nearAngle,nearDistance}, the early and
     * late positions of the near player and its box size.
     *
     * @param hitAgo ms since the last hit given, below 0 = never (empty column)
     * @param known  false when the replica is not in step: nothing is known about who is near (empty columns)
     * @param near   {@code ClientEntityView.nearestToCrosshair}, null = nobody within the distance
     * @param shown  {@code displayCenter} of the near player
     * @param dims   its box size
     */
    public static void appendNear(StringBuilder sb, long hitAgo, boolean known, double[] near, double[] shown,
                                  double[] dims) {
        sb.append(',');
        if (hitAgo >= 0L) {
            sb.append(hitAgo);
        }
        appendNearest(sb, known, near, shown, dims);
    }

    /**
     * The 12 columns of the entity closest to the crosshair (a player or a mob): how
     * many there are within the distance, the id, the angle, the distance, the early and late positions and the box
     * size.
     *
     * @param known false when the replica is not in step: nothing is known (all empty)
     * @param near  {@code ClientEntityView.nearestToCrosshair} or {@code nearestMobToCrosshair}, null = none within
     *              the distance (the count, then empty columns)
     * @param shown its {@code displayCenter}
     * @param dims  its box size
     */
    public static void appendNearest(StringBuilder sb, boolean known, double[] near, double[] shown,
                                     double[] dims) {
        sb.append(',');
        if (known) {
            sb.append(near == null ? 0 : (int) near[3]);
        }
        if (near == null || shown == null || dims == null) {
            sb.append(",,,,,,,,,,,");
            return;
        }
        sb.append(',').append((int) near[0]).append(',').append(Math.round(near[1] * 100.0) / 100.0)
                .append(',').append(Math.round(near[2] * 100.0) / 100.0);
        for (int i : new int[]{0, 1, 2, 4, 5, 6}) {
            sb.append(',').append(round(shown[i]));
        }
        sb.append(',').append(round(dims[0])).append(',').append(round(dims[1]));
    }

    private static double round(double v) {
        return Math.round(v * 100000.0) / 100000.0;
    }
}
