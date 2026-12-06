package dev.prisma.ac.fabric;

import dev.prisma.ac.esp.SightModel;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link SightModel.Voxels} on a Fabric world (main thread), as the plugin's BukkitVoxels: the kind of every
 * block state is computed once (states are shared objects). Unloaded chunks count as "visible" (a ray never
 * loads a chunk).
 */
final class FabricVoxels implements SightModel.Voxels {

    private static final Map<BlockState, Byte> KINDS = new ConcurrentHashMap<>();

    /** Solid non-full blocks: they stop the view where their shape is. */
    private static final Set<String> SHAPED_NAMES = Set.of(
            "SNOW", "FARMLAND", "DIRT_PATH", "CHEST", "TRAPPED_CHEST", "ENDER_CHEST", "PISTON", "STICKY_PISTON",
            "PISTON_HEAD", "DAYLIGHT_DETECTOR", "STONECUTTER", "ENCHANTING_TABLE", "END_PORTAL_FRAME", "LECTERN",
            "MOSS_CARPET", "PALE_MOSS_CARPET", "SCULK_SENSOR", "CALIBRATED_SCULK_SENSOR", "SCULK_SHRIEKER");

    private final ServerLevel level;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private long lastChunk = Long.MIN_VALUE;
    private boolean lastChunkLoaded;

    FabricVoxels(ServerLevel level) {
        this.level = level;
    }

    ServerLevel level() {
        return level;
    }

    /** New tick: the loaded chunks may have changed. */
    void clear() {
        lastChunk = Long.MIN_VALUE;
    }

    private BlockState state(int x, int y, int z) {
        return level.getBlockState(cursor.set(x, y, z));
    }

    @Override
    public byte kind(int x, int y, int z) {
        if (y < level.getMinY() || y > level.getMaxY()) {
            return SightModel.AIR;
        }
        long chunk = ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
        if (chunk != lastChunk) {
            lastChunk = chunk;
            lastChunkLoaded = level.hasChunk(x >> 4, z >> 4);
        }
        if (!lastChunkLoaded) {
            return SightModel.SEE;
        }
        BlockState state = state(x, y, z);
        Byte k = KINDS.get(state);
        if (k == null) {
            k = classify(state);
            KINDS.put(state, k);
        }
        return k;
    }

    private static byte classify(BlockState state) {
        try {
            if (state.isAir()) {
                return SightModel.AIR;
            }
            if (state.is(Blocks.LAVA)) {
                return SightModel.LAVA;
            }
            if (state.is(BlockTags.LEAVES)) {
                return SightModel.LEAVES;
            }
            String name = FabricBlockWorld.blockName(state);
            if (seeThroughAnyway(name)) {
                return SightModel.SEE;
            }
            if (state.isSolidRender()) {
                return SightModel.OPAQUE;
            }
            if (state.is(BlockTags.SLABS) || state.is(BlockTags.STAIRS) || state.is(BlockTags.WALLS)
                    || state.is(BlockTags.BEDS) || state.is(BlockTags.WOOL_CARPETS)
                    || state.is(BlockTags.SHULKER_BOXES) || SHAPED_NAMES.contains(name)) {
                return SightModel.SHAPED;
            }
        } catch (Throwable odd) {
            // odd block: you can see through it
        }
        return SightModel.SEE;
    }

    /** Blocks with a full collision that you can see through: barriers, spawner cages, slime, ice, grates... */
    private static boolean seeThroughAnyway(String name) {
        return name.contains("GLASS") || name.endsWith("_GRATE") || name.equals("BARRIER") || name.endsWith("SPAWNER")
                || name.equals("VAULT") || name.equals("SLIME_BLOCK") || name.equals("HONEY_BLOCK")
                || name.equals("ICE") || name.equals("FROSTED_ICE") || name.equals("BEACON")
                || name.equals("MANGROVE_ROOTS") || name.equals("CONDUIT") || name.equals("STRUCTURE_VOID")
                || name.equals("LIGHT") || name.equals("MOVING_PISTON") || name.equals("POWDER_SNOW")
                || name.equals("CHORUS_PLANT") || name.equals("CHORUS_FLOWER") || name.endsWith("_PORTAL")
                || name.equals("END_GATEWAY") || name.equals("BUBBLE_COLUMN") || name.equals("COBWEB");
    }

    @Override
    public double[] shape(int x, int y, int z) {
        try {
            BlockState state = state(x, y, z);
            List<AABB> boxes = state.getCollisionShape(level, cursor).toAabbs();
            // walls: collision 1.5 high, but the low sides look 14/16 high
            double top = state.is(BlockTags.WALLS) ? 0.875 : 1.0;
            double[] s = new double[boxes.size() * 6];
            int i = 0;
            for (AABB b : boxes) {
                s[i++] = b.minX;
                s[i++] = b.minY;
                s[i++] = b.minZ;
                s[i++] = b.maxX;
                s[i++] = Math.min(top, b.maxY);
                s[i++] = b.maxZ;
            }
            return s;
        } catch (Throwable error) {
            return new double[0]; // unreadable shape: you can see through it
        }
    }

    @Override
    public double fluidHeight(int x, int y, int z) {
        try {
            if (state(x, y + 1, z).is(Blocks.LAVA)) {
                return 1.0; // lava above too: the block is full
            }
            BlockState state = state(x, y, z);
            int amount = state.hasProperty(LiquidBlock.LEVEL) ? state.getValue(LiquidBlock.LEVEL) : 0;
            return amount >= 8 ? 1.0 : (8 - amount) / 9.0;
        } catch (Throwable error) {
            return 0.0;
        }
    }
}
