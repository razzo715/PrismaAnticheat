package dev.prisma.ac.esp;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.util.BoundingBox;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * {@link SightModel.Voxels} on the real world (main thread). Keeps in memory the
 * blocks already read in this tick: many rays pass through the same blocks.
 * Unloaded chunks count as "visible" (never load a chunk for a
 * ray).
 */
public final class BukkitVoxels implements SightModel.Voxels {

    /** Type for each Material (index = ordinal); built on first use (the server tags are needed). */
    private static volatile byte[] table;

    private final World world;
    private final int minY;
    private final int maxY;
    private final LongByteCache cache = new LongByteCache(1 << 15);
    private final Map<Long, double[]> shapes = new HashMap<>();
    private final Map<Long, Double> fluid = new HashMap<>();
    private long lastChunk = Long.MIN_VALUE;
    private boolean lastChunkLoaded;

    public BukkitVoxels(World world) {
        if (table == null) {
            table = buildTable();
        }
        this.world = world;
        this.minY = world.getMinHeight();
        this.maxY = world.getMaxHeight();
    }

    public World getWorld() {
        return world;
    }

    /** New tick: the blocks may have changed. */
    public void clear() {
        cache.clear();
        shapes.clear();
        fluid.clear();
        lastChunk = Long.MIN_VALUE;
    }

    @Override
    public byte kind(int x, int y, int z) {
        if (y < minY || y >= maxY) {
            return SightModel.AIR;
        }
        long key = key(x, y, z);
        int cached = cache.get(key);
        if (cached >= 0) {
            return (byte) cached;
        }
        byte k;
        long chunk = ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
        if (chunk != lastChunk) {
            lastChunk = chunk;
            lastChunkLoaded = world.isChunkLoaded(x >> 4, z >> 4);
        }
        if (!lastChunkLoaded) {
            k = SightModel.SEE;
        } else {
            Material m = world.getType(x, y, z);
            k = table[m.ordinal()];
        }
        cache.put(key, k);
        return k;
    }

    @Override
    public double[] shape(int x, int y, int z) {
        long key = key(x, y, z);
        double[] s = shapes.get(key);
        if (s != null) {
            return s;
        }
        try {
            org.bukkit.block.Block block = world.getBlockAt(x, y, z);
            Collection<BoundingBox> boxes = block.getCollisionShape().getBoundingBoxes();
            // walls: collision 1.5 high, but the low sides look 14/16 high
            double top = Tag.WALLS.isTagged(block.getType()) ? 0.875 : 1.0;
            s = new double[boxes.size() * 6];
            int i = 0;
            for (BoundingBox b : boxes) {
                // the shapes come in block coordinates (0..1)
                s[i++] = b.getMinX();
                s[i++] = b.getMinY();
                s[i++] = b.getMinZ();
                s[i++] = b.getMaxX();
                s[i++] = Math.min(top, b.getMaxY());
                s[i++] = b.getMaxZ();
            }
        } catch (Throwable error) {
            s = new double[0]; // unreadable shape: you can see through it
        }
        shapes.put(key, s);
        return s;
    }

    @Override
    public double fluidHeight(int x, int y, int z) {
        long key = key(x, y, z);
        Double h = fluid.get(key);
        if (h != null) {
            return h;
        }
        double height;
        try {
            if (y + 1 < maxY && world.getType(x, y + 1, z) == Material.LAVA) {
                height = 1.0; // lava above too: the block is full
            } else {
                BlockData data = world.getBlockData(x, y, z);
                int level = data instanceof Levelled ? ((Levelled) data).getLevel() : 0;
                height = level >= 8 ? 1.0 : (8 - level) / 9.0;
            }
        } catch (Throwable error) {
            height = 0.0;
        }
        fluid.put(key, height);
        return height;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    // =====================================================================
    //  block table
    // =====================================================================

    /** Solid non-full blocks: they stop the view where their shape is. */
    private static final String[] SHAPED_NAMES = {
            "SNOW", "FARMLAND", "DIRT_PATH", "CHEST", "TRAPPED_CHEST", "ENDER_CHEST", "PISTON", "STICKY_PISTON",
            "PISTON_HEAD", "DAYLIGHT_DETECTOR", "STONECUTTER", "ENCHANTING_TABLE", "END_PORTAL_FRAME", "LECTERN",
            "MOSS_CARPET", "PALE_MOSS_CARPET", "SCULK_SENSOR", "CALIBRATED_SCULK_SENSOR", "SCULK_SHRIEKER"};

    /**
     * Blocks with full collision (hence "occluding" for Bukkit, which on
     * 1.21 checks whether they conduct redstone) but that you can see through:
     * invisible barriers, spawner cages, slime, ice, grates...
     */
    private static boolean seeThroughAnyway(String name) {
        return name.contains("GLASS") || name.endsWith("_GRATE") || name.equals("BARRIER") || name.endsWith("SPAWNER")
                || name.equals("VAULT") || name.equals("SLIME_BLOCK") || name.equals("HONEY_BLOCK")
                || name.equals("ICE") || name.equals("FROSTED_ICE") || name.equals("BEACON")
                || name.equals("MANGROVE_ROOTS") || name.equals("CONDUIT") || name.equals("STRUCTURE_VOID")
                || name.equals("LIGHT") || name.equals("MOVING_PISTON") || name.equals("POWDER_SNOW")
                || name.equals("CHORUS_PLANT") || name.equals("CHORUS_FLOWER") || name.endsWith("_PORTAL")
                || name.equals("END_GATEWAY") || name.equals("BUBBLE_COLUMN") || name.equals("COBWEB");
    }

    static byte[] buildTable() {
        Material[] all = Material.values();
        byte[] table = new byte[all.length];
        java.util.Set<String> shaped = new java.util.HashSet<>(java.util.Arrays.asList(SHAPED_NAMES));
        for (Material m : all) {
            byte k = SightModel.SEE;
            try {
                if (isLegacy(m)) {
                    k = SightModel.SEE;
                } else if (m.isAir()) {
                    k = SightModel.AIR;
                } else if (m == Material.LAVA) {
                    k = SightModel.LAVA;
                } else if (Tag.LEAVES.isTagged(m)) {
                    k = SightModel.LEAVES;
                } else if (seeThroughAnyway(m.name())) {
                    k = SightModel.SEE;
                } else if (m.isOccluding()) {
                    k = SightModel.OPAQUE;
                } else if (Tag.SLABS.isTagged(m) || Tag.STAIRS.isTagged(m) || Tag.WALLS.isTagged(m)
                        || Tag.BEDS.isTagged(m) || Tag.WOOL_CARPETS.isTagged(m) || Tag.SHULKER_BOXES.isTagged(m)
                        || shaped.contains(m.name())) {
                    k = SightModel.SHAPED;
                }
            } catch (Throwable error) {
                k = SightModel.SEE; // odd material: you can see through it
            }
            table[m.ordinal()] = k;
        }
        return table;
    }

    @SuppressWarnings("deprecation")
    private static boolean isLegacy(Material m) {
        return m.isLegacy();
    }

    /** Object-free long -> byte map (open addressing), cleared every tick. */
    static final class LongByteCache {
        private final long[] keys;
        private final byte[] values;
        private final boolean[] used;
        private final int mask;
        private int size;

        LongByteCache(int capacity) {
            keys = new long[capacity];
            values = new byte[capacity];
            used = new boolean[capacity];
            mask = capacity - 1;
        }

        int get(long key) {
            int i = (int) mix(key) & mask;
            while (used[i]) {
                if (keys[i] == key) {
                    return values[i];
                }
                i = (i + 1) & mask;
            }
            return -1;
        }

        void put(long key, byte value) {
            if (size >= (mask + 1) * 3 / 4) {
                clear(); // full: start over (it is just a cache)
            }
            int i = (int) mix(key) & mask;
            while (used[i]) {
                if (keys[i] == key) {
                    values[i] = value;
                    return;
                }
                i = (i + 1) & mask;
            }
            used[i] = true;
            keys[i] = key;
            values[i] = value;
            size++;
        }

        void clear() {
            if (size > 0) {
                java.util.Arrays.fill(used, false);
                size = 0;
            }
        }

        private static long mix(long k) {
            k ^= k >>> 33;
            k *= 0xff51afd7ed558ccdL;
            k ^= k >>> 33;
            return k;
        }
    }
}
