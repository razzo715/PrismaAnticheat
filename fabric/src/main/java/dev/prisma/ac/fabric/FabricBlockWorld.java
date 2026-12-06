package dev.prisma.ac.fabric;

import dev.prisma.ac.platform.BlockWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** {@link BlockWorld} over a Fabric server level (main thread). */
public final class FabricBlockWorld implements BlockWorld {

    private final ServerLevel level;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

    public FabricBlockWorld(ServerLevel level) {
        this.level = level;
    }

    public ServerLevel level() {
        return level;
    }

    /** Bukkit-style material name of a block: the registry path in upper case (AIR, OAK_SLAB, WATER...). */
    public static String blockName(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toUpperCase(Locale.ROOT);
    }

    private BlockState state(int x, int y, int z) {
        return level.getBlockState(cursor.set(x, y, z));
    }

    @Override
    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        return level.hasChunk(chunkX, chunkZ);
    }

    @Override
    public boolean isSolid(int x, int y, int z) {
        return !state(x, y, z).getCollisionShape(level, cursor).isEmpty();
    }

    @Override
    public String blockName(int x, int y, int z) {
        return blockName(state(x, y, z));
    }

    @Override
    public List<double[]> collisionBoxes(int x, int y, int z) {
        VoxelShape shape = state(x, y, z).getCollisionShape(level, cursor);
        if (shape.isEmpty()) {
            return Collections.emptyList();
        }
        List<AABB> parts = shape.toAabbs();
        List<double[]> out = new ArrayList<>(parts.size());
        for (AABB p : parts) {
            out.add(new double[]{x + p.minX, y + p.minY, z + p.minZ, x + p.maxX, y + p.maxY, z + p.maxZ});
        }
        return out;
    }

    @Override
    public double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                             boolean collision) {
        Vec3 from = new Vec3(x, y, z);
        Vec3 to = new Vec3(x + dx * distance, y + dy * distance, z + dz * distance);
        BlockHitResult hit = level.clip(new ClipContext(from, to,
                collision ? ClipContext.Block.COLLIDER : ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE,
                CollisionContext.empty()));
        if (hit == null || hit.getType() == HitResult.Type.MISS) {
            return null;
        }
        Vec3 at = hit.getLocation();
        BlockPos pos = hit.getBlockPos();
        return new double[]{at.x, at.y, at.z, pos.getX(), pos.getY(), pos.getZ()};
    }

    @Override
    public boolean isWaterlogged(int x, int y, int z) {
        return !state(x, y, z).getFluidState().isEmpty();
    }
}
