package dev.prisma.ac.check.combat;

import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.platform.BlockWorld;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.PlayerHandle;
import dev.prisma.ac.prediction.KnockbackTrajectory;

/**
 * v9.4 - FORCED KNOCKBACK: whoever does not take the knockback is put where the
 * knockback would have carried them (Grim's KnockbackHandler setback,
 * rewritten).
 *
 * <h3>How it works</h3>
 * The engine recorded the player's state at the start of the knockback tick
 * (position, starting velocity, ground). On the main thread the trajectory
 * is replayed with {@link KnockbackTrajectory} against the real blocks, for
 * the ticks elapsed since then, and the player is teleported there with the
 * velocity they have left (an honest client continues the flight as if
 * nothing happened; an antiknockback that also cancels this push at least
 * stays where the knockback had already carried it).
 *
 * Repeat offender (a forced knockback in the last 30 s): the ENTIRE trajectory
 * is replayed up to the landing. The antiknockback becomes useless: the hit
 * moves the player anyway, just a moment later.
 *
 * <h3>Why it is safe</h3>
 * The trajectory is the one WITHOUT keys, stopped at the landing, at walls
 * (no steps), before water and special blocks: never farther than where
 * vanilla would have carried it. If the player is already far enough along
 * the push, nothing is done. Nothing if they are far from the starting point
 * (another teleport, death), flying, gliding, in a vehicle,
 * in creative/spectator, with prisma.bypass.
 */
public final class KnockbackEnforcer {

    /** Less than this (blocks along the push) is not worth a teleport. */
    private static final double MIN_CORRECTION = 0.25;
    private static final int MAX_TICKS = 20;

    private KnockbackEnforcer() {
    }

    /** Bench only: receives the forced knockbacks instead of the main thread. */
    public static volatile java.util.function.BiConsumer<PendingVelocity, Boolean> testHook;

    /**
     * From the Netty thread. Schedules the forced knockback on the main thread.
     *
     * @return false if there is nothing to force (unknown starting state)
     */
    public static boolean request(PlayerData data, PendingVelocity push, boolean full, String why) {
        if (push == null || push.getStart() == null) {
            return false;
        }
        Platform plugin = Platform.get();
        if (plugin == null) {
            java.util.function.BiConsumer<PendingVelocity, Boolean> hook = testHook;
            if (hook != null) {
                hook.accept(push, full);
            }
            return true; // bench: only counted
        }
        plugin.runSync(() -> {
            try {
                execute(plugin, data, push, full, why);
            } catch (RuntimeException error) {
                plugin.logger().warning(dev.prisma.ac.gui.Lang.t("Spinta forzata non riuscita per ", "Forced knockback failed for ") + data.getName()
                        + ": " + error);
            }
        });
        return true;
    }

    /** Where to put the player, and how much is left along the push. */
    public static final class Plan {
        public final KnockbackTrajectory.State end;
        public final double correction;

        Plan(KnockbackTrajectory.State end, double correction) {
            this.end = end;
            this.correction = correction;
        }
    }

    /**
     * The knockback trajectory from the tick in which it should have been
     * taken, for the ticks elapsed since then ({@code full}: up to the
     * landing). null if the player is already far enough along the push, or
     * if it is not possible (start inside a block, too far).
     */
    public static Plan plan(KnockbackTrajectory.Collider world, PendingVelocity push, boolean full,
                            long moveIndex, double curX, double curY, double curZ,
                            double width, double height, double gravityMax) {
        double[] s = push.getStart();
        if (s == null) {
            return null;
        }
        double sx = s[0];
        double sy = s[1];
        double sz = s[2];
        double cx = curX - sx;
        double cy = curY - sy;
        double cz = curZ - sz;
        if (cx * cx + cy * cy + cz * cz > 12.0 * 12.0) {
            return null;
        }
        double vx = s[3] * push.getMinSlow();
        double vz = s[5] * push.getMinSlow();
        double along = Math.hypot(s[3], s[5]);
        // With stronger gravity the trajectory is shorter: never farther
        // than vanilla.
        double gravity = Math.max(0.08, gravityMax);
        long elapsed = Math.max(1L, moveIndex - push.getStartMove() + 1L);
        int minTicks = (int) Math.min(MAX_TICKS, elapsed);
        KnockbackTrajectory.State end = KnockbackTrajectory.simulate(world,
                sx, sy, sz, vx, s[4], vz, push.isStartGround(),
                width, height, gravity, minTicks, MAX_TICKS, full);
        if (end == null) {
            return null;
        }
        double owed;
        double have;
        if (along >= 0.05) {
            double ux = s[3] / along;
            double uz = s[5] / along;
            owed = (end.x - sx) * ux + (end.z - sz) * uz;
            have = cx * ux + cz * uz;
        } else {
            owed = end.y - sy;
            have = cy;
        }
        if (owed - have < MIN_CORRECTION) {
            return null;
        }
        return new Plan(end, owed - have);
    }

    private static void execute(Platform platform, PlayerData data, PendingVelocity push, boolean full, String why) {
        PlayerHandle player = platform.player(data.getUuid());
        if (player == null || !player.isOnline() || player.isDead() || player.hasBypass()
                || player.isCreativeOrSpectator() || player.isFlying() || player.isGliding()
                || player.isInsideVehicle()) {
            return;
        }
        // Another teleport in the meantime (pearl, respawn, world
        // change, another setback): the starting point is no longer valid.
        if (data.recentlyTeleported()) {
            return;
        }
        double[] current = player.location();
        BlockWorld world = platform.world(data.getUuid());
        if (world == null) {
            return;
        }
        double[] s = push.getStart();
        // Start from soul sand, honey or slime: the first tick there
        // slows down (or bounces) in ways the trajectory does not know.
        if (s == null || slowBelow(world, s[0], s[1], s[2])) {
            return;
        }
        dev.prisma.ac.data.MovementContext c = data.getContext();
        double gravityMax = c.attributesKnown ? c.attrGravityMax : 0.08;
        Plan plan = plan(new WorldCollider(world), push, full, data.getMoveIndex(),
                current[0], current[1], current[2], player.width(), player.height(), gravityMax);
        if (plan == null) {
            return;
        }
        KnockbackTrajectory.State end = plan.end;
        if (!player.insideBorder(end.x, end.z)) {
            return;
        }
        if (!player.teleport(end.x, end.y, end.z, (float) current[3], (float) current[4])) {
            return;
        }
        if (!end.stopped && end.vx * end.vx + end.vy * end.vy + end.vz * end.vz > 1.0e-4) {
            player.setVelocity(end.vx, end.vy, end.vz);
        }
        data.getVelocityCheck().onEnforced();
        data.debug(dev.prisma.ac.gui.Lang.t("&cvelocity: spinta forzata (", "&cvelocity: forced knockback (") + why + ") +" + MathUtil.round(plan.correction, 2)
                + dev.prisma.ac.gui.Lang.t(" blocchi, ", " blocks, ") + end.ticks + dev.prisma.ac.gui.Lang.t(" tick", " ticks") + (full ? dev.prisma.ac.gui.Lang.t(", traiettoria intera", ", full trajectory") : ""));
    }

    /** Every column under the bounding box (since 1.20 the block actually stood on counts). */
    private static boolean slowBelow(BlockWorld world, double x, double y, double z) {
        for (double ox : new double[]{-0.3, 0.3}) {
            for (double oz : new double[]{-0.3, 0.3}) {
                int bx = (int) Math.floor(x + ox);
                int bz = (int) Math.floor(z + oz);
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    return true;
                }
                for (double dy : new double[]{-0.5000001, 0.0}) {
                    String name = world.blockName(bx, (int) Math.floor(y + dy), bz);
                    if (name.equals("SOUL_SAND") || name.equals("HONEY_BLOCK") || name.equals("SLIME_BLOCK")
                            || name.equals("POWDER_SNOW") || name.equals("COBWEB")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The real collision shapes of the blocks, from the main thread. */
    static final class WorldCollider implements KnockbackTrajectory.Collider {
        private final BlockWorld world;

        WorldCollider(BlockWorld world) {
            this.world = world;
        }

        @Override
        public double clip(double[] b, int axis, double move) {
            if (move == 0.0) {
                return 0.0;
            }
            double minX = b[0];
            double minY = b[1];
            double minZ = b[2];
            double maxX = b[3];
            double maxY = b[4];
            double maxZ = b[5];
            if (axis == 0) {
                minX = Math.min(minX, minX + move);
                maxX = Math.max(maxX, maxX + move);
            } else if (axis == 1) {
                minY = Math.min(minY, minY + move);
                maxY = Math.max(maxY, maxY + move);
            } else {
                minZ = Math.min(minZ, minZ + move);
                maxZ = Math.max(maxZ, maxZ + move);
            }
            int x0 = floor(minX - 1.0e-7);
            int x1 = floor(maxX + 1.0e-7);
            int y0 = floor(minY - 1.0e-7) - 1; // fences and walls: 1.5 tall
            int y1 = floor(maxY + 1.0e-7);
            int z0 = floor(minZ - 1.0e-7);
            int z1 = floor(maxZ + 1.0e-7);
            for (int bx = x0; bx <= x1; bx++) {
                for (int bz = z0; bz <= z1; bz++) {
                    boolean loaded = world.isChunkLoaded(bx >> 4, bz >> 4);
                    for (int by = y0; by <= y1; by++) {
                        if (!loaded) {
                            // chunk not loaded: like a full block
                            move = KnockbackTrajectory.clipAgainst(b, axis, move,
                                    bx, by, bz, bx + 1, by + 1, bz + 1);
                            continue;
                        }
                        for (double[] part : world.collisionBoxes(bx, by, bz)) {
                            move = KnockbackTrajectory.clipAgainst(b, axis, move,
                                    part[0], part[1], part[2], part[3], part[4], part[5]);
                        }
                    }
                }
            }
            return move;
        }

        @Override
        public boolean collides(double[] b) {
            return world.collides(new double[]{b[0] + 1.0e-7, b[1] + 1.0e-7, b[2] + 1.0e-7,
                    b[3] - 1.0e-7, b[4] - 1.0e-7, b[5] - 1.0e-7});
        }

        @Override
        public boolean special(double[] b) {
            int x0 = floor(b[0]);
            int x1 = floor(b[3] - 1.0e-7);
            int y0 = floor(b[1]);
            int y1 = floor(b[4] - 1.0e-7);
            int z0 = floor(b[2]);
            int z1 = floor(b[5] - 1.0e-7);
            for (int bx = x0; bx <= x1; bx++) {
                for (int bz = z0; bz <= z1; bz++) {
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        return true;
                    }
                    for (int by = y0; by <= y1; by++) {
                        String name = world.blockName(bx, by, bz);
                        if (name.endsWith("AIR")) {
                            continue;
                        }
                        if (isSpecial(name) || world.isWaterlogged(bx, by, bz)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private static boolean isSpecial(String name) {
            return name.contains("WATER") || name.contains("LAVA") || name.equals("COBWEB")
                    || name.equals("POWDER_SNOW") || name.contains("BERRY_BUSH") || name.equals("BUBBLE_COLUMN")
                    || name.equals("SCAFFOLDING") || name.equals("LADDER") || name.contains("VINE")
                    || name.equals("HONEY_BLOCK") || name.equals("SLIME_BLOCK") || name.contains("PORTAL")
                    || name.contains("CAULDRON") || name.contains("KELP") || name.contains("SEAGRASS")
                    || name.contains("CORAL") || name.equals("SEA_PICKLE");
        }

        private static int floor(double v) {
            return (int) Math.floor(v);
        }
    }
}
