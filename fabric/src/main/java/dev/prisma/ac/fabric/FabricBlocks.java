package dev.prisma.ac.fabric;

import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.CellInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The server's blocks for the exact physics engine (MAIN THREAD), like the plugin's BukkitBlocks: the game's own
 * collision shapes, computed once per block state (states are shared objects) unless the shape depends on the
 * position.
 */
final class FabricBlocks implements BlockSource {

    private static final Map<BlockState, CellInfo> STATES = new ConcurrentHashMap<>();

    private final ServerLevel level;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

    FabricBlocks(ServerLevel level) {
        this.level = level;
    }

    @Override
    public CellInfo cell(int x, int y, int z) {
        if (y < level.getMinY() || y > level.getMaxY()) {
            return CellInfo.AIR;
        }
        if (!level.hasChunk(x >> 4, z >> 4)) {
            return CellInfo.UNLOADED;
        }
        BlockState state = level.getBlockState(cursor.set(x, y, z));
        if (state.isAir()) {
            return CellInfo.AIR;
        }
        CellInfo info = STATES.get(state);
        if (info == null) {
            info = compute(state);
            if (!info.has(CellInfo.COMPLEX)) {
                STATES.putIfAbsent(state, info);
                info = STATES.get(state);
                linkToggle(state, info);
            }
        }
        return info;
    }

    /**
     * like BukkitBlocks.linkToggle. A door whose BlockSetType the hand opens (not iron), a trapdoor
     * other than the iron one (TrapDoorBlock asks BlockSetType.canOpenByHand too, only IRON says no) and every
     * fence gate get the cell of their other state, for the clicks the server has not answered yet.
     */
    private void linkToggle(BlockState state, CellInfo info) {
        if (info.toggled != null || !state.hasProperty(BlockStateProperties.OPEN)) {
            return;
        }
        Block block = state.getBlock();
        boolean door = block instanceof DoorBlock;
        if (!(door && ((DoorBlock) block).type().canOpenByHand()
                || block instanceof TrapDoorBlock && !state.is(Blocks.IRON_TRAPDOOR)
                || block instanceof FenceGateBlock)) {
            return;
        }
        BlockState other = state.cycle(BlockStateProperties.OPEN);
        CellInfo cell = STATES.get(other);
        if (cell == null) {
            cell = compute(other);
            if (cell.has(CellInfo.COMPLEX)) {
                return;
            }
            STATES.putIfAbsent(other, cell);
            cell = STATES.get(other);
        }
        int half = door ? state.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER ? 1 : -1 : 0;
        CellInfo.linkToggle(info, cell, half);
    }

    private CellInfo compute(BlockState state) {
        double[] boxes;
        try {
            VoxelShape shape = state.getCollisionShape(level, cursor);
            List<AABB> parts = shape.toAabbs();
            boxes = new double[parts.size() * 6];
            int i = 0;
            for (AABB b : parts) {
                boxes[i++] = b.minX;
                boxes[i++] = b.minY;
                boxes[i++] = b.minZ;
                boxes[i++] = b.maxX;
                boxes[i++] = b.maxY;
                boxes[i++] = b.maxZ;
            }
        } catch (Throwable unknown) {
            boxes = CellInfo.FULL.boxes;
        }
        String name = FabricBlockWorld.blockName(state);
        boolean liquid = state.getBlock() instanceof LiquidBlock;
        boolean waterlogged = !liquid && state.hasProperty(BlockStateProperties.WATERLOGGED)
                && state.getValue(BlockStateProperties.WATERLOGGED);
        int fluidLevel = liquid && state.hasProperty(LiquidBlock.LEVEL) ? state.getValue(LiquidBlock.LEVEL) : -1;
        boolean open = state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN);
        // the direction of a bubble column (DRAG true: down, over magma)
        int drag = state.hasProperty(BlockStateProperties.DRAG) ? state.getValue(BlockStateProperties.DRAG) ? 1 : 0 : -1;
        return CellInfo.fromName(name, boxes, waterlogged, fluidLevel, open, drag);
    }
}
