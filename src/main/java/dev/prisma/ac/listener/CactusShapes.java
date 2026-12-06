package dev.prisma.ac.listener;

import dev.prisma.ac.check.movement.AntiCactusCheck;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

/**
 * 0.12: the real shapes of the world for the anticactus check (main thread), and the
 * cactus prick when the check asks for it.
 */
public final class CactusShapes implements AntiCactusCheck.Shapes {

    private final World world;

    private CactusShapes(World world) {
        this.world = world;
    }

    /** MAIN THREAD, once per tick for each player with something to look at. */
    public static void judge(Player player, PlayerData data) {
        AntiCactusCheck check = data.getAntiCactusCheck();
        if (!check.hasCandidates()) {
            return;
        }
        World world = player.getWorld();
        org.bukkit.Location at = player.getLocation();
        // near the world border the collision belongs to the border: not judged
        try {
            if (!world.getWorldBorder().isInside(at.clone().add(2, 0, 2))
                    || !world.getWorldBorder().isInside(at.clone().add(-2, 0, -2))) {
                return;
            }
        } catch (Throwable ignored) {
            // border API not available: judged anyway
        }
        if (check.judge(new CactusShapes(world), data.getContext().attrScale)) {
            sting(player);
        }
    }

    /** The cactus damage, as in vanilla (1 point, with its source if the API is there). */
    private static void sting(Player player) {
        try {
            player.damage(1.0, org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.CACTUS).build());
        } catch (Throwable olderApi) {
            player.damage(1.0);
        }
    }

    @Override
    public boolean cactus(int x, int y, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return false;
        }
        return world.getBlockAt(x, y, z).getType().name().equals("CACTUS");
    }

    @Override
    public boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (!world.isChunkLoaded((int) Math.floor(minX) >> 4, (int) Math.floor(minZ) >> 4)
                || !world.isChunkLoaded((int) Math.floor(maxX) >> 4, (int) Math.floor(maxZ) >> 4)) {
            // chunk not loaded: better to say "something is there" (no flag)
            return true;
        }
        return dev.prisma.ac.compat.Compat.hasCollisions(world, new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ));
    }
}
