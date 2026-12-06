package dev.prisma.ac.compat;

import dev.prisma.ac.platform.BlockWorld;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** {@link BlockWorld} over a Bukkit world (main thread). */
public final class BukkitBlockWorld implements BlockWorld {

    private final World world;

    public BukkitBlockWorld(World world) {
        this.world = world;
    }

    public World world() {
        return world;
    }

    /** The Bukkit block at coordinates {x, y, z}, or null. */
    public static Block blockAt(World world, int[] at) {
        return world == null || at == null ? null : world.getBlockAt(at[0], at[1], at[2]);
    }

    public static int[] coords(Block block) {
        return block == null ? null : new int[]{block.getX(), block.getY(), block.getZ()};
    }

    @Override
    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        return world.isChunkLoaded(chunkX, chunkZ);
    }

    @Override
    public boolean isSolid(int x, int y, int z) {
        Block block = world.getBlockAt(x, y, z);
        return !block.isPassable();
    }

    @Override
    public String blockName(int x, int y, int z) {
        return world.getBlockAt(x, y, z).getType().name();
    }

    @Override
    public List<double[]> collisionBoxes(int x, int y, int z) {
        java.util.Collection<BoundingBox> parts = world.getBlockAt(x, y, z).getCollisionShape().getBoundingBoxes();
        if (parts.isEmpty()) {
            return Collections.emptyList();
        }
        List<double[]> out = new ArrayList<>(parts.size());
        for (BoundingBox p : parts) {
            out.add(new double[]{x + p.getMinX(), y + p.getMinY(), z + p.getMinZ(),
                    x + p.getMaxX(), y + p.getMaxY(), z + p.getMaxZ()});
        }
        return out;
    }

    @Override
    public double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                             boolean collision) {
        RayTraceResult hit = world.rayTraceBlocks(new Location(world, x, y, z), new Vector(dx, dy, dz), distance,
                FluidCollisionMode.NEVER, collision);
        if (hit == null || hit.getHitPosition() == null) {
            return null;
        }
        Vector at = hit.getHitPosition();
        Block block = hit.getHitBlock();
        if (block == null) {
            return null;
        }
        return new double[]{at.getX(), at.getY(), at.getZ(), block.getX(), block.getY(), block.getZ()};
    }

    @Override
    public boolean isWaterlogged(int x, int y, int z) {
        Block block = world.getBlockAt(x, y, z);
        if (block.isLiquid()) {
            return true;
        }
        BlockData data = block.getBlockData();
        return data instanceof Waterlogged && ((Waterlogged) data).isWaterlogged();
    }

    @Override
    public boolean collides(double[] box) {
        return Compat.blockCollisions(world, new BoundingBox(box[0], box[1], box[2], box[3], box[4], box[5]));
    }
}
