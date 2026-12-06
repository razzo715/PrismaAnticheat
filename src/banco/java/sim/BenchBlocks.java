package sim;

import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.CellInfo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 0.12.1: the test world's blocks for the exact engine (in place of Paper). */
final class BenchBlocks implements BlockSource {

    private final World world;
    /** One instance per cell type: snapshots are compared by identity, as on the server. */
    private final Map<String, CellInfo> canonical = new HashMap<>();

    BenchBlocks(World world) {
        this.world = world;
    }

    /**
     * the cell of a state that opens and closes, linked to the cell of its other state as BukkitBlocks
     * does (CellInfo.linkToggle), except the iron door: no hand opens it.
     */
    private CellInfo toggleCell(String state, boolean water) {
        String key = "T:" + state + (water ? "~w" : "");
        CellInfo info = canonical.get(key);
        if (info != null) {
            return info;
        }
        List<World.Box> boxes = new World().toggleBlock(0, 0, 0, state).inCell(0, 0, 0);
        double[] rel = new double[boxes.size() * 6];
        int i = 0;
        for (World.Box b : boxes) {
            rel[i++] = b.minX;
            rel[i++] = b.minY;
            rel[i++] = b.minZ;
            rel[i++] = b.maxX;
            rel[i++] = b.maxY;
            rel[i++] = b.maxZ;
        }
        info = CellInfo.fromName(World.toggleName(state), rel, water, -1, World.isOpen(state));
        canonical.put(key, info);
        if (!state.startsWith("IRON_")) {
            int half = state.startsWith("DOOR_") ? state.contains("LOWER") ? 1 : -1 : 0;
            CellInfo.linkToggle(info, toggleCell(World.toggled(state), water), half);
        }
        return info;
    }

    @Override
    public CellInfo cell(int x, int y, int z) {
        LoadGate.cellReads++; // one getBlockAt on the server (BukkitBlocks)
        List<World.Box> boxes = world.inCell(x, y, z);
        boolean water = world.isWater(x, y, z);
        boolean lava = world.isLava(x, y, z);
        String toggle = world.toggleAt(x, y, z);
        if (toggle != null) {
            // a door half, a trapdoor or a gate: one instance per state, as Paper has one BlockData each
            return toggleCell(toggle, water);
        }
        if (boxes.isEmpty() && !water && !lava) {
            // 0.12.1: the cobweb and the special cells (vines, bushes, snow) have no collision
            String special = world.isWeb(x, y, z) ? "COBWEB" : world.specialAt(x, y, z);
            return special == null ? CellInfo.AIR : canonical.computeIfAbsent(special,
                    k -> CellInfo.fromName(k, CellInfo.NO_BOXES, false));
        }
        Boolean down = boxes.isEmpty() && water ? world.bubbleAt(x, y, z) : null;
        if (down != null) {
            // a bubble column with its direction (BubbleColumn.isDrag), as BukkitBlocks reads it
            int drag = world.bubbleUnknown ? -1 : down ? 1 : 0;
            return canonical.computeIfAbsent("BUBBLE_COLUMN~" + drag,
                    k -> CellInfo.fromName("BUBBLE_COLUMN", CellInfo.NO_BOXES, false, -1, false, drag));
        }
        // 0.12.1 (phase 2): water and lava are still sources (level 0); with a box, a block with water inside
        // or flowing, with the level of the cell
        String name = !boxes.isEmpty() ? boxes.get(0).name : water ? "WATER" : "LAVA";
        int level = boxes.isEmpty() ? world.fluidLevel(x, y, z) : -1;
        boolean waterlogged = !boxes.isEmpty() && water;
        double[] rel = new double[boxes.size() * 6];
        StringBuilder key = new StringBuilder(name).append(waterlogged ? "~w" : "").append(level);
        int i = 0;
        for (World.Box b : boxes) {
            rel[i++] = b.minX - x;
            rel[i++] = b.minY - y;
            rel[i++] = b.minZ - z;
            rel[i++] = b.maxX - x;
            rel[i++] = b.maxY - y;
            rel[i++] = b.maxZ - z;
        }
        for (double v : rel) {
            key.append(',').append(v);
        }
        // scaffolding with its state, as BukkitBlocks reads it (hanging: BOTTOM with a distance above 0)
        Boolean hanging = world.scaffoldAt(x, y, z);
        if (hanging != null) {
            key.append(hanging ? "~hanging" : "~standing");
            return canonical.computeIfAbsent(key.toString(), k -> CellInfo.scaffolding(rel, waterlogged, hanging));
        }
        return canonical.computeIfAbsent(key.toString(),
                k -> CellInfo.fromName(name, rel, waterlogged, level, false));
    }
}
