package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Kill Aura "switch": impossible target switch (0.11).
 *
 * Auras in switch mode hit all players in range in turn,
 * even one in front and one behind. Here: a hit on a player different from
 * the one hit 1-2 ticks before ({@code switchTicks}), with the two at least
 * {@code switchAngle} degrees apart BETWEEN THE EDGES of the hitboxes (not between the
 * centers: two opponents pressed against either side can be hit with little
 * mouse movement). The positions are the ones the client was drawing (the entity replica
 * of triggerbot and backtrack), the first target taken at the tick of
 * ITS hit: an opponent strafing at one block shifts its direction by
 * tens of degrees in two ticks.
 *
 * Within the same tick the killaura check already catches it ("two targets in the
 * same tick"). Here the crosshair would have to turn 60+ degrees and land
 * on target in 50-100 ms, several times: score +1 per switch, -switchDecay on every normal
 * hit. Bedrock players excluded (with touch you hit by touching the entity). On 1.9 - 1.21.1 clients the ticks
 * are their movement packets: only hits in windows that are surely one tick, with nothing uncertain in between.
 */
public final class SwitchAuraCheck extends Check {

    /** Half horizontal diagonal of a player's hitbox (0.6 x 0.6). */
    private static final double HALF_DIAGONAL = 0.43;
    /** 0.12.1: half diagonal of the previous target (wide mobs have their own). */
    private double lastHalf = HALF_DIAGONAL;

    private int lastId = Integer.MIN_VALUE;
    private long lastTick = Long.MIN_VALUE;
    /** direction (yaw) and distance of the previous target at the tick of its hit */
    private double lastYaw;
    private double lastDistance;
    private boolean lastKnown;
    private double score;

    private boolean moveSeen;
    private double eyeX;
    private double eyeZ;

    public SwitchAuraCheck(PlayerData data) {
        super(data, "Combat", "switchaura");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                onAttack(signal.getValue());
                break;
            case MOVE:
                // this tick's hit starts from the position BEFORE the movement
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
                moveSeen = false;
                break;
            case PACKET_TICK:
                moveSeen = false;
                if (signal.getValue() == 0) {
                    // 1.9 - 1.21.1: ticks standing still may be merged here, the count to the next hit is not known
                    lastKnown = false;
                }
                break;
            default:
                break;
        }
    }

    private void onAttack(int id) {
        long tick = data.getClientTick();
        double ex = moveSeen ? eyeX : data.getLastX();
        double ez = moveSeen ? eyeZ : data.getLastZ();
        ClientEntityView view = data.getEntityView();
        double[] shown = view.isAcking() ? view.displayCenter(id) : null;
        // 0.12.1: mobs too, with their width (a golem or a ravager is 1.4-2 blocks wide: with the half
        // diagonal of a player the gap between two nearby wide mobs looked huge). Mobs of unknown size: no.
        double[] dims = shown == null ? null : view.boxDims(id);
        boolean known = shown != null && dims != null && data.isTickViewSettled();
        double half = dims == null ? HALF_DIAGONAL : dims[0] * Math.sqrt(2.0) / 2.0;
        double yaw = 0.0;
        double distance = 0.0;
        if (known) {
            double dx = shown[0] - ex;
            double dz = shown[2] - ez;
            distance = Math.sqrt(dx * dx + dz * dz);
            yaw = Math.toDegrees(Math.atan2(-dx, dz));
        }

        if (judgeable() && known && lastKnown && id != lastId && tick != lastTick
                && tick - lastTick <= (long) setting("switchTicks", 2.0)) {
            double minDistance = setting("minDistance", 1.5);
            if (distance >= minDistance && lastDistance >= minDistance) {
                double centers = Math.abs(MathUtil.wrapDegrees((float) (yaw - lastYaw)));
                // between the edges: the angular half widths of the two hitboxes are subtracted
                double gap = centers - Math.toDegrees(Math.atan2(half, distance))
                        - Math.toDegrees(Math.atan2(lastHalf, lastDistance));
                if (gap >= setting("switchAngle", 60.0)) {
                    score += 1.0;
                    data.debug("&7switchaura " + Math.round(gap) + dev.prisma.ac.gui.Lang.t(" gradi, punteggio ", " degrees, score ") + MathUtil.round(score, 2));
                    if (score > setting("maxBuffer", 2.0)) {
                        score = 0.0;
                        fail(dev.prisma.ac.gui.Lang.t("cambio bersaglio di ", "target switch of ") + Math.round(gap) + dev.prisma.ac.gui.Lang.t(" gradi in ", " degrees in ") + (tick - lastTick) + " tick");
                    }
                } else {
                    score = Math.max(0.0, score - setting("switchDecay", 0.1));
                }
            }
        } else {
            // normal hit (same target or after enough time)
            score = Math.max(0.0, score - setting("switchDecay", 0.1));
        }
        lastId = id;
        lastTick = tick;
        lastKnown = known;
        lastYaw = yaw;
        lastDistance = distance;
        lastHalf = half;
    }

    private boolean judgeable() {
        return isEnabled() && data.hasTickClock()
                && data.getUuid().getMostSignificantBits() != 0L
                && !data.recentlyTeleported() && !data.isInVehicle();
    }
}
