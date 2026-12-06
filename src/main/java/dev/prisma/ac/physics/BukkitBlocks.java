package dev.prisma.ac.physics;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.util.BoundingBox;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: the server's blocks for physics (MAIN THREAD).
 *
 * The collision shapes are the game's own, state by state, without a hand-written table: from Paper's
 * {@code BlockData#getCollisionShape(Location)}, on Spigot (which does not have it) from the block itself,
 * {@code Block#getCollisionShape()}. They are computed once per state and kept: a material with a single state
 * (stone, dirt, ores...) costs one type read, without creating objects.
 */
public final class BukkitBlocks implements BlockSource {

    /** false once the server turned out not to have Paper's BlockData#getCollisionShape (Spigot). */
    private static volatile boolean paperShapes = true;

    /** Materials with a single state: the cell is always the same. */
    private static final Map<Material, CellInfo> SIMPLE = new ConcurrentHashMap<>();
    /** For each material: true if it has a single state (computed once). */
    private static final Map<Material, Boolean> SINGLE_STATE = new ConcurrentHashMap<>();
    private static final Map<BlockData, CellInfo> STATES = new ConcurrentHashMap<>();

    private final World world;

    public BukkitBlocks(World world) {
        this.world = world;
    }

    @Override
    public CellInfo cell(int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            return CellInfo.AIR;
        }
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return CellInfo.UNLOADED;
        }
        Material type = world.getType(x, y, z);
        if (type.isAir()) {
            return CellInfo.AIR;
        }
        CellInfo simple = SIMPLE.get(type);
        if (simple != null) {
            return simple;
        }
        if (SINGLE_STATE.computeIfAbsent(type, BukkitBlocks::singleState)) {
            return SIMPLE.computeIfAbsent(type, m -> compute(world.getBlockData(x, y, z), new Location(world, x, y, z)));
        }
        BlockData data = world.getBlockData(x, y, z);
        CellInfo info = STATES.get(data);
        if (info == null) {
            info = compute(data, new Location(world, x, y, z));
            if (!info.has(CellInfo.COMPLEX) || info.has(CellInfo.SCAFFOLDING)) {
                // shapes that depend on the position (bamboo) are not kept; scaffolding depends on its state only
                STATES.putIfAbsent(data, info);
                info = STATES.get(data);
                linkToggle(data, info, new Location(world, x, y, z));
            }
        }
        return info;
    }

    /**
     * a door, a trapdoor or a fence gate the hand opens and closes gets the cell of its other state
     * ({@link CellInfo#toggled}), for the clicks the server has not answered yet ({@link ClientEdits#TOGGLE}).
     * Not the iron door and trapdoor: their BlockSetType (IRON) cannot be opened by hand, a click does nothing
     * on the client either. Not every Openable: a barrel is one, and a click does not change its shape. Only with
     * Paper's shapes: on Spigot the shape comes from the block in the world, which has this state.
     */
    private static void linkToggle(BlockData data, CellInfo info, Location at) {
        if (!paperShapes || info.toggled != null) {
            return;
        }
        Material type = data.getMaterial();
        if (type == Material.IRON_DOOR || type == Material.IRON_TRAPDOOR
                || !(data instanceof org.bukkit.block.data.type.Door || data instanceof org.bukkit.block.data.type.TrapDoor
                || data instanceof org.bukkit.block.data.type.Gate)) {
            return;
        }
        org.bukkit.block.data.Openable open = (org.bukkit.block.data.Openable) data.clone();
        open.setOpen(!open.isOpen());
        BlockData other = open;
        CellInfo cell = STATES.get(other);
        if (cell == null) {
            cell = compute(other, at);
            if (!paperShapes || cell.has(CellInfo.COMPLEX)) {
                return;
            }
            STATES.putIfAbsent(other, cell);
            cell = STATES.get(other);
        }
        int half = data instanceof org.bukkit.block.data.type.Door
                ? ((org.bukkit.block.data.type.Door) data).getHalf() == org.bukkit.block.data.Bisected.Half.BOTTOM ? 1 : -1
                : 0;
        CellInfo.linkToggle(info, cell, half);
    }

    private static boolean singleState(Material type) {
        try {
            String text = type.createBlockData().getAsString();
            return text.indexOf('[') < 0;
        } catch (Throwable notABlock) {
            return false;
        }
    }

    private static CellInfo compute(BlockData data, Location at) {
        double[] boxes;
        try {
            java.util.Collection<BoundingBox> shape = null;
            if (paperShapes) {
                try {
                    shape = data.getCollisionShape(at).getBoundingBoxes();
                } catch (NoSuchMethodError spigot) {
                    paperShapes = false;
                    if (dev.prisma.ac.platform.Platform.running()) {
                        dev.prisma.ac.platform.Platform.get().logger().info(
                                "Physics: Spigot server, block shapes read with Block#getCollisionShape");
                    }
                }
            }
            if (shape == null) {
                // the block at that position has this very state: it was just read from the world
                shape = at.getBlock().getCollisionShape().getBoundingBoxes();
            }
            boxes = new double[shape.size() * 6];
            int i = 0;
            for (BoundingBox b : shape) {
                boxes[i++] = b.getMinX();
                boxes[i++] = b.getMinY();
                boxes[i++] = b.getMinZ();
                boxes[i++] = b.getMaxX();
                boxes[i++] = b.getMaxY();
                boxes[i++] = b.getMaxZ();
            }
        } catch (Throwable unknown) {
            boxes = CellInfo.FULL.boxes;
        }
        boolean waterlogged = data instanceof Waterlogged && ((Waterlogged) data).isWaterlogged();
        // 0.12.1 (phase 2): the level of liquid blocks (source, flowing, falling) and open trapdoors
        Material type = data.getMaterial();
        int level = (type == Material.WATER || type == Material.LAVA) && data instanceof org.bukkit.block.data.Levelled
                ? ((org.bukkit.block.data.Levelled) data).getLevel() : -1;
        boolean open = data instanceof org.bukkit.block.data.Openable && ((org.bukkit.block.data.Openable) data).isOpen();
        if (data instanceof org.bukkit.block.data.type.Scaffolding) {
            // its shape depends on who touches it (PlayerPhysics); hanging = BOTTOM with a distance above 0
            org.bukkit.block.data.type.Scaffolding scaffolding = (org.bukkit.block.data.type.Scaffolding) data;
            return CellInfo.scaffolding(boxes, waterlogged, scaffolding.isBottom() && scaffolding.getDistance() != 0);
        }
        // the direction of a bubble column (DRAG true: down, over magma)
        int drag = data instanceof org.bukkit.block.data.type.BubbleColumn
                ? ((org.bukkit.block.data.type.BubbleColumn) data).isDrag() ? 1 : 0 : -1;
        return CellInfo.fromName(type.name(), boxes, waterlogged, level, open, drag);
    }
}
