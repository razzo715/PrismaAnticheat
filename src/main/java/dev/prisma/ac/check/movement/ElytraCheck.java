package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;

/**
 * CHECK - Elytra (elytra fly and impossible gliding packets).
 *
 * <h3>Why there was nothing before</h3>
 * During gliding the prediction engine stays silent ("elytra": it is a
 * different physics), and no other check was looking. An elytra fly could
 * stop in mid-air, accelerate without rockets or climb vertically undisturbed.
 *
 * <h3>The physics (vanilla, rewritten from scratch; the use of candidates comes
 * from Grim's PredictionEngineElytra)</h3>
 * Every tick the client starts from the previous tick's velocity and applies:
 * <pre>
 *   vy += g * (-1 + cos(pitch)^2 * 0.75)                  attenuated gravity
 *   if vy < 0:  vy -> forward push      (vy * -0.1 * cos^2)  the fall becomes speed
 *   if pitch < 0: horizontal speed -> climb (*0.04, *3.2)
 *   the horizontal part realigns to the look direction by 10% per tick
 *   then drag: x0.99 horizontal, x0.98 vertical
 * </pre>
 * The look of the tick is in the packet, so the expected movement is almost
 * exact. The candidates cover the real uncertainties: gravity (Slow Falling,
 * attribute), the server pushes within their window, and the ROCKET, which in
 * vanilla adds {@code sguardo*0.1 + (sguardo*1.5 - v)*0.5} (sguardo = look)
 * on every tick in which it is active (the window comes from Paper's boost
 * event). Collisions can only shorten: climbing or going faster than the
 * best candidate cannot be explained.
 *
 * <h3>Gliding packets (ideas from Grim's ElytraA..I, rewritten)</h3>
 * The client sends "start gliding" only if: it is in the air, not already
 * gliding, not in a vehicle, not in water, has no Levitation, is wearing the
 * elytra, and has just PRESSED jump (1.21.2+). Each of these is a client
 * rule, not a threshold.
 */
public final class ElytraCheck extends AdvantageCheck {

    private double lastDx;
    private double lastDy;
    private double lastDz;
    private boolean hasLast;
    private boolean lastCollided;
    private int glideTicks;
    private long lastStartAt;
    private boolean expectJump;
    private volatile long pendingNoElytraAt;

    public ElytraCheck(PlayerData data) {
        super(data, "Movement", "elytra");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.0); // config.yml
    }

    @Override
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.3); // config.yml
    }

    // =====================================================================
    //  "start gliding" packet (Netty thread)
    // =====================================================================

    public void onStartGlide(boolean claimedGround, boolean alreadyGliding) {
        if (!isEnabled()) {
            return;
        }
        MovementContext c = data.getContext();
        judgeNoElytra(c);
        long now = Clock.millis();
        if (c.creative || data.recentlyTeleported()) {
            lastStartAt = now;
            return;
        }
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        // v8: "without elytra" is not decided now. Someone who equips the elytra
        // from the hotbar and glides right away sends the two packets in a row, and the
        // server only sees them equipped afterwards: it is checked again after a ping.
        if (c.attributesKnown && !c.elytraWorn && !MovementContext.recent(c.lastElytraWornAt, hold)
                && pendingNoElytraAt == 0L) {
            pendingNoElytraAt = now;
        }
        String reason = null;
        // v8: in a vehicle only if the server has known it for a while (mounting is decided
        // by the server, the client finds out half a ping later).
        boolean mounted = data.isInVehicle() && c.vehicleId >= 0 && now - c.vehicleMountedAt > hold;
        if (mounted) {
            reason = dev.prisma.ac.gui.Lang.t("in un veicolo", "in a vehicle");
        } else if (claimedGround) {
            reason = dev.prisma.ac.gui.Lang.t("da terra", "from the ground");
        } else if (c.inWaterNowOrRecently() && MovementContext.recent(c.lastWaterAt, 50L)) {
            reason = dev.prisma.ac.gui.Lang.t("in acqua", "in water");
        } else if (MovementContext.recent(c.lastLevitationAt, 100L)) {
            reason = dev.prisma.ac.gui.Lang.t("con Levitazione", "with Levitation");
        } else if (now - lastStartAt < 100L) {
            reason = dev.prisma.ac.gui.Lang.t("ripetuto (", "repeated (") + (now - lastStartAt) + " ms)";
        } else if (data.supportsTickEnd() && c.inputKnown && c.inputJump) {
            reason = dev.prisma.ac.gui.Lang.t("senza premere il salto (gia' tenuto premuto)", "without pressing jump (already held down)");
        }
        lastStartAt = now;
        if (reason != null) {
            increaseBuffer(1.0, setting("packetMaxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("A: inizio planata ", "A: glide start ") + reason);
            return;
        }
        // The key packet with jump pressed must arrive before the
        // next movement.
        expectJump = data.supportsTickEnd() && c.inputKnown;
        glideTicks = 0;
    }

    /** The deferred judgment on "glide start without elytra". */
    private void judgeNoElytra(MovementContext c) {
        long at = pendingNoElytraAt;
        if (at == 0L) {
            return;
        }
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        long now = Clock.millis();
        if (now - at < hold) {
            return;
        }
        pendingNoElytraAt = 0L;
        // Seen equipped at any moment from shortly before until now: legit.
        if (c.lastElytraWornAt >= at - hold || c.elytraWorn || c.creative) {
            return;
        }
        increaseBuffer(1.0, setting("packetMaxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("A: inizio planata senza elytra", "A: glide start without elytra"));
    }

    // =====================================================================
    //  gliding physics (Netty thread)
    // =====================================================================

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        MovementContext c = data.getContext();
        judgeNoElytra(c);
        if (expectJump) {
            expectJump = false;
            if (c.inputKnown && !c.inputJump) {
                increaseBuffer(1.0, setting("packetMaxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("A: inizio planata senza salto", "A: glide start without jump"));
            }
        }

        boolean gliding = (data.isGliding() || MovementContext.recent(c.lastGlideAt, 120L))
                && data.isGlidingPacket();
        boolean exempt = !gliding || c.creative || data.canFlyLegitimately() || data.isInVehicle()
                || c.riptiding || data.recentlyTeleported() || update.isOnGround()
                || MovementContext.recent(c.lastWaterAt, 150L) || MovementContext.recent(c.lastLavaAt, 150L)
                || MovementContext.recent(c.lastWebAt, 150L) || MovementContext.recent(c.lastPistonAt, 1000L)
                || MovementContext.recent(c.lastBubbleAt, 150L) || MovementContext.recent(c.lastLevitationAt, 500L)
                || update.getTicks() != 1;
        if (exempt) {
            glideTicks = 0;
            remember(update);
            idle();
            return;
        }
        glideTicks++;
        if (!hasLast || glideTicks < 3) {
            remember(update);
            return;
        }

        double yaw = Math.toRadians(c.yaw);
        double pitch = Math.toRadians(c.pitch);
        double lx = -Math.sin(yaw) * Math.cos(pitch);
        double ly = -Math.sin(pitch);
        double lz = Math.cos(yaw) * Math.cos(pitch);

        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        double gMin = c.attributesKnown ? c.attrGravityMin : 0.08;
        double gMax = c.attributesKnown ? c.attrGravityMax : 0.08;
        boolean slowFall = MovementContext.recent(c.lastSlowFallingAt, hold);

        List<double[]> starts = new ArrayList<>(4);
        starts.add(new double[]{lastDx, lastDy, lastDz});
        for (PendingVelocity p : data.getPendingVelocities().recent()) {
            if (p.kind == PendingVelocity.Kind.SET) {
                starts.add(new double[]{p.x, p.y, p.z});
            } else {
                starts.add(new double[]{lastDx + p.x, lastDy + p.y, lastDz + p.z});
            }
        }
        if (lastCollided || MovementContext.recent(c.lastWallAt, 150L)) {
            // After a collision the client zeroes the velocity on the axis that was hit.
            starts.add(new double[]{0.0, lastDy, lastDz});
            starts.add(new double[]{lastDx, lastDy, 0.0});
            starts.add(new double[]{0.0, lastDy, 0.0});
        }
        boolean firework = Clock.millis() <= c.fireworkUntil;
        if (firework) {
            int n = starts.size();
            for (int i = 0; i < n; i++) {
                double[] v = starts.get(i);
                starts.add(new double[]{
                        v[0] + lx * 0.1 + (lx * 1.5 - v[0]) * 0.5,
                        v[1] + ly * 0.1 + (ly * 1.5 - v[1]) * 0.5,
                        v[2] + lz * 0.1 + (lz * 1.5 - v[2]) * 0.5});
            }
        }

        double pushSlack = 0.0708 * Math.min(4, c.nearbyPushers);
        double best = Double.MAX_VALUE;
        double[] bestExpected = null;
        for (double[] v : starts) {
            for (double g : new double[]{gMin, gMax}) {
                double gravity = slowFall && v[1] <= 0.0 ? Math.min(g, 0.01) : g;
                double[] e = glide(v[0], v[1], v[2], lx, ly, lz, pitch, gravity);
                double h = unexplained(update.getDeltaX(), update.getDeltaZ(), e[0], e[2]);
                double up = Math.max(0.0, update.getDeltaY() - e[1]);
                double score = Math.hypot(Math.max(0.0, h - pushSlack), up);
                if (score < best) {
                    best = score;
                    bestExpected = e;
                }
            }
        }
        double speed = Math.sqrt(lastDx * lastDx + lastDy * lastDy + lastDz * lastDz);
        double tolerance = setting("baseTolerance", 0.004) + setting("speedTolerance", 0.003) * speed;
        double excess = best - tolerance;
        String detail = dev.prisma.ac.gui.Lang.t("scarto=", "offset=") + MathUtil.round(best, 4)
                + " v=" + MathUtil.round(Math.sqrt(update.getDeltaXZ() * update.getDeltaXZ()
                + update.getDeltaY() * update.getDeltaY()), 3)
                + (bestExpected == null ? "" : dev.prisma.ac.gui.Lang.t(" atteso dY=", " expected dY=") + MathUtil.round(bestExpected[1], 4))
                + " dY=" + MathUtil.round(update.getDeltaY(), 4)
                + (firework ? dev.prisma.ac.gui.Lang.t(" (razzo)", " (firework)") : "");
        feedAdvantage(excess, detail);
        remember(update);
    }

    private void remember(MovementUpdate update) {
        lastDx = update.getDeltaX();
        lastDy = update.getDeltaY();
        lastDz = update.getDeltaZ();
        lastCollided = update.isHorizontalCollision();
        hasLast = true;
    }

    /** One vanilla gliding tick, from velocity v with look (lx, ly, lz). */
    static double[] glide(double vx, double vy, double vz, double lx, double ly, double lz,
                          double pitch, double gravity) {
        double hLook = Math.sqrt(lx * lx + lz * lz);
        double hSpeed = Math.sqrt(vx * vx + vz * vz);
        double cos = Math.cos(pitch);
        double cos2 = cos * cos;
        vy += gravity * (-1.0 + cos2 * 0.75);
        if (vy < 0.0 && hLook > 0.0) {
            double d = vy * -0.1 * cos2;
            vx += lx * d / hLook;
            vy += d;
            vz += lz * d / hLook;
        }
        if (pitch < 0.0 && hLook > 0.0) {
            double d = hSpeed * -Math.sin(pitch) * 0.04;
            vx += -lx * d / hLook;
            vy += d * 3.2;
            vz += -lz * d / hLook;
        }
        if (hLook > 0.0) {
            vx += (lx / hLook * hSpeed - vx) * 0.1;
            vz += (lz / hLook * hSpeed - vz) * 0.1;
        }
        return new double[]{vx * 0.99, vy * 0.98, vz * 0.99};
    }

    /** Horizontal part that collisions (which only shorten) do not explain. */
    private static double unexplained(double dx, double dz, double px, double pz) {
        double ex = axis(dx, px);
        double ez = axis(dz, pz);
        return Math.sqrt(ex * ex + ez * ez);
    }

    private static double axis(double d, double p) {
        if (Math.abs(d) < 1.0e-9) {
            return 0.0;
        }
        if ((d > 0.0) != (p > 0.0)) {
            return Math.abs(d);
        }
        return Math.max(0.0, Math.abs(d) - Math.abs(p));
    }
}
