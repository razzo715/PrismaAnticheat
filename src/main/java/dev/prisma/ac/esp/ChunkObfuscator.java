package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.Palette;

import java.util.ArrayList;
import java.util.List;

/**
 * v9 (anti-xray): rewrites ONE chunk before it is sent to the client. No
 * Bukkit dependency: it works on the packet data, and it is tested on the bench.
 *
 * <h3>The rule</h3>
 * The client can see a block only if at least one of its six faces touches
 * a block that can be seen through (air, water, glass, leaves, slabs...). An
 * ore, a container or a spawner with all six faces against
 * full blocks cannot be seen in any way: it reaches the client as the nearby filler
 * block (stone, deepslate, sand...). The xray has nothing
 * to show.
 *
 * <ul>
 *   <li>The blocks to hide count as "full" for their neighbors: they will be
 *       replaced by stone (two adjacent ores are both covered).
 *       For side-by-side containers (double chest), if one half is visible
 *       the other is visible too.</li>
 *   <li>At the chunk edges the neighbors are in the adjacent chunk: they are read from the
 *       {@link EdgeCache}. If they are not known yet, the block is hidden and
 *       ends up among the "pending" ones, which are revealed when the adjacent chunk
 *       arrives (see AntiXrayService).</li>
 *   <li>Fake mode: in addition, covered filler blocks below
 *       {@code maxY} become, with probability {@code density}, fake
 *       ores. Deterministic choice per position: the same spot is always
 *       the same, for all players and on every resend, so the fake cannot be
 *       told apart from the real by comparing two sends.</li>
 * </ul>
 * The block-entity data (chests, spawners) of hidden blocks is
 * removed from the packet: otherwise reading it would be enough.
 */
public final class ChunkObfuscator {

    /** State of a neighbor in the adjacent chunk. */
    public static final int COVERING = 1;
    public static final int VISIBLE = 0;
    public static final int UNKNOWN = -1;

    /** The adjacent chunk: does it cover the world block (x, y, z)? */
    public interface Neighbors {
        int covering(int x, int y, int z);
    }

    public static final class Settings {
        public boolean fake;
        public double density = 0.08;
        public int maxY = 64;
        /** 0 overworld, 1 nether, 2 end: the default filler. */
        public int env;
        public long salt = 0x5EED_ACL;
    }

    public static final class Result {
        public boolean modified;
        /** positions (key) of the hidden containers/rare blocks. */
        public final List<Long> hiddenSpecial = new ArrayList<>();
        /** {key, real state} hidden only because the adjacent chunk was not known. */
        public final List<long[]> pending = new ArrayList<>();
        /** removed block-entity data, for the reveal. */
        public final List<TileEntity> removedTiles = new ArrayList<>();
        /** chunk edges (REAL data), for the EdgeCache. */
        public long[] edges;
        public int hidden;
        public int faked;
    }

    private ChunkObfuscator() {
    }

    public static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }

    public static int keyX(long key) {
        return (int) (key >> 38);
    }

    public static int keyZ(long key) {
        return (int) ((key << 26) >> 38);
    }

    public static int keyY(long key) {
        return (int) ((key << 52) >> 52);
    }

    /**
     * @param minY height of the first block of the first section
     */
    public static Result process(BaseChunk[] sections, int minY, int chunkX, int chunkZ, TileEntity[] tiles,
                                 BlockTable table, Neighbors neighbors, Settings settings) {
        return process(sections, minY, chunkX, chunkZ, tiles, table, neighbors, settings, Integer.MIN_VALUE);
    }

    /**
     * @param skipBelowY sections entirely below this height are not processed
     *                   (DepthMask takes care of them, replacing them): only their
     *                   edges are written, which stay the real ones.
     */
    public static Result process(BaseChunk[] sections, int minY, int chunkX, int chunkZ, TileEntity[] tiles,
                                 BlockTable table, Neighbors neighbors, Settings settings, int skipBelowY) {
        Result result = new Result();
        int n = sections.length;
        int[][] data = new int[n][];
        boolean[] decoded = new boolean[n];
        result.edges = new long[n * 16];

        // 1. decode only the sections that are needed (and the neighboring ones, when needed)
        boolean[] work = new boolean[n];
        for (int i = 0; i < n; i++) {
            BaseChunk section = sections[i];
            if (section == null || section.isEmpty()) {
                continue;
            }
            if (minY + i * 16 + 16 <= skipBelowY) {
                // section that DepthMask will replace entirely: for anyone
                // looking at it from above it is solid rock. This way an ore just
                // above, touching an "erased" cave, stays hidden.
                int[] rock = new int[4096];
                java.util.Arrays.fill(rock, table.defaultFiller(settings.env, minY + i * 16));
                data[i] = rock;
                decoded[i] = true;
                continue;
            }
            boolean fakeHere = settings.fake && minY + i * 16 <= settings.maxY && table.fakes().length > 0;
            work[i] = fakeHere || containsHideable(section, table);
        }
        for (int i = 0; i < n; i++) {
            // the edges are always needed (even for sections without ores), but
            // reading the four faces is enough, not the whole section
            if (work[i]) {
                ensure(sections, data, decoded, i);
                writeEdges(data[i], table, result.edges, i);
            } else {
                writeEdgesDirect(sections[i], table, result.edges, i);
            }
        }

        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        List<int[]> changes = new ArrayList<>();
        List<Integer> hiddenContainers = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            if (!work[i]) {
                continue;
            }
            int[] arr = data[i];
            if (arr == null) {
                continue;
            }
            int sectionY = minY + i * 16;
            // First pass: direct exposure.
            for (int idx = 0; idx < 4096; idx++) {
                int id = arr[idx];
                byte f = table.flags(id);
                boolean hide = (f & BlockTable.HIDE) != 0;
                boolean base = (f & BlockTable.BASE) != 0;
                if (!hide && !base) {
                    continue;
                }
                int x = idx & 15;
                int z = (idx >> 4) & 15;
                int ly = idx >> 8;
                int y = sectionY + ly;
                boolean fakeHere = settings.fake && y <= settings.maxY && table.fakes().length > 0;
                if (!hide && !fakeHere) {
                    continue;
                }
                int state = exposure(sections, data, decoded, i, x, ly, z, n, minY, baseX, baseZ, table, neighbors);
                if (state == VISIBLE) {
                    continue;
                }
                boolean pending = state == UNKNOWN;
                if (hide) {
                    if ((f & BlockTable.CONTAINER) != 0 && (f & BlockTable.OCCLUDING) == 0) {
                        // decides later: one visible half of a double chest makes the other visible
                        hiddenContainers.add(i * 4096 + idx);
                        continue;
                    }
                    int replacement = pickReplacement(sections, data, decoded, i, x, ly, z, n, minY, table,
                            settings, y);
                    if (fakeHere && !pending) {
                        int fake = fakeFor(baseX + x, y, baseZ + z, table, settings);
                        if (fake > 0) {
                            replacement = fake;
                        }
                    }
                    changes.add(new int[]{i, idx, replacement});
                    result.hidden++;
                    long k = key(baseX + x, y, baseZ + z);
                    if ((f & (BlockTable.CONTAINER | BlockTable.RARE)) != 0) {
                        result.hiddenSpecial.add(k);
                    }
                    if (pending) {
                        result.pending.add(new long[]{k, id});
                    }
                } else if (!pending) {
                    int fake = fakeFor(baseX + x, y, baseZ + z, table, settings);
                    if (fake > 0) {
                        changes.add(new int[]{i, idx, fake});
                        result.faked++;
                    }
                }
            }
        }

        // Second pass: non-full containers (chests). Visible if a neighboring
        // "container" is directly visible.
        java.util.Set<Integer> hiddenSet = new java.util.HashSet<>(hiddenContainers);
        for (int packed : hiddenContainers) {
            int i = packed / 4096;
            int idx = packed % 4096;
            int x = idx & 15;
            int z = (idx >> 4) & 15;
            int ly = idx >> 8;
            int y = minY + i * 16 + ly;
            boolean visibleNeighbor = false;
            int[][] offsets = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};
            for (int[] o : offsets) {
                int nx = x + o[0];
                int nz = z + o[2];
                int nly = ly + o[1];
                int ni = i;
                if (nly < 0) {
                    ni--;
                    nly += 16;
                } else if (nly > 15) {
                    ni++;
                    nly -= 16;
                }
                if (nx < 0 || nx > 15 || nz < 0 || nz > 15 || ni < 0 || ni >= n) {
                    continue;
                }
                ensure(sections, data, decoded, ni);
                int[] narr = data[ni];
                if (narr == null) {
                    continue;
                }
                int nidx = (nly << 8) | (nz << 4) | nx;
                int nid = narr[nidx];
                byte nf = table.flags(nid);
                if ((nf & BlockTable.CONTAINER) != 0 && (nf & BlockTable.OCCLUDING) == 0
                        && !hiddenSet.contains(ni * 4096 + nidx)) {
                    visibleNeighbor = true;
                    break;
                }
            }
            if (visibleNeighbor) {
                continue;
            }
            int[] arr = data[i];
            int id = arr[idx];
            int state = exposure(sections, data, decoded, i, x, ly, z, n, minY, baseX, baseZ, table, neighbors);
            int replacement = pickReplacement(sections, data, decoded, i, x, ly, z, n, minY, table, settings, y);
            changes.add(new int[]{i, idx, replacement});
            result.hidden++;
            long k = key(baseX + x, y, baseZ + z);
            result.hiddenSpecial.add(k);
            if (state == UNKNOWN) {
                result.pending.add(new long[]{k, id});
            }
        }

        // 3. apply
        if (!changes.isEmpty()) {
            for (int[] c : changes) {
                int idx = c[1];
                sections[c[0]].set(idx & 15, idx >> 8, (idx >> 4) & 15, c[2]);
            }
            result.modified = true;
        }
        // 4. block-entity data of the hidden ones
        if (tiles != null && !result.hiddenSpecial.isEmpty()) {
            java.util.Set<Long> hs = new java.util.HashSet<>(result.hiddenSpecial);
            for (TileEntity tile : tiles) {
                if (tile == null) {
                    continue;
                }
                long k = key(baseX + tile.getX(), tile.getY(), baseZ + tile.getZ());
                if (hs.contains(k)) {
                    result.removedTiles.add(tile);
                }
            }
        }
        return result;
    }

    /** Copy of {@code tiles} without the removed ones. */
    public static TileEntity[] withoutRemoved(TileEntity[] tiles, List<TileEntity> removed) {
        if (removed.isEmpty() || tiles == null) {
            return tiles;
        }
        List<TileEntity> keep = new ArrayList<>(tiles.length);
        java.util.Set<TileEntity> r = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        r.addAll(removed);
        for (TileEntity t : tiles) {
            if (!r.contains(t)) {
                keep.add(t);
            }
        }
        return keep.toArray(new TileEntity[0]);
    }

    // ---------------------------------------------------------------------

    private static boolean containsHideable(BaseChunk section, BlockTable table) {
        if (section instanceof Chunk_v1_18) {
            DataPalette dp = ((Chunk_v1_18) section).getChunkData();
            if (dp != null && dp.palette != null && !(dp.palette instanceof GlobalPalette)) {
                Palette p = dp.palette;
                for (int j = 0; j < p.size(); j++) {
                    if (table.hideable(p.idToState(j))) {
                        return true;
                    }
                }
                return false;
            }
        }
        return true; // global palette: we have to look
    }

    private static void ensure(BaseChunk[] sections, int[][] data, boolean[] decoded, int i) {
        if (decoded[i]) {
            return;
        }
        decoded[i] = true;
        BaseChunk section = sections[i];
        data[i] = section == null || section.isEmpty() ? null : decodeSection(section);
    }

    /**
     * The states of the 4096 blocks of a section, in the (y, z, x) order of the indices used here.
     *
     * <p>0.12.1 (performance): in the load test (20 bots exploring) decoding was 30% of the
     * anti-xray's work on the network thread: 4096 {@code storage.get(k)} one by one, each with its own
     * division, and the palette queried for every block. Now the raw longs are unpacked in sequence (the
     * "padded" format of 1.16+: values never straddle a long, as in BitStorage.get) and the small palette
     * becomes a table. Same result block by block (bancoUnita).
     */
    public static int[] decodeSection(BaseChunk section) {
        int[] arr = new int[4096];
        if (section instanceof Chunk_v1_18) {
            DataPalette dp = ((Chunk_v1_18) section).getChunkData();
            if (dp != null && dp.palette != null) {
                if (dp.storage == null) {
                    java.util.Arrays.fill(arr, dp.palette.idToState(0));
                    return arr;
                }
                if (dp.storage instanceof com.github.retrooper.packetevents.protocol.world.chunk.storage.BitStorage
                        && decodeBits(dp.storage.getData(), dp.storage.getBitsPerEntry(), dp.palette, arr)) {
                    return arr;
                }
                Palette p = dp.palette;
                for (int k = 0; k < 4096; k++) {
                    arr[k] = p.idToState(dp.storage.get(k));
                }
                return arr;
            }
        }
        for (int ly = 0; ly < 16; ly++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    arr[(ly << 8) | (z << 4) | x] = section.getBlockId(x, ly, z);
                }
            }
        }
        return arr;
    }

    /** The raw longs of a BitStorage, in sequence. @return false if the format is not the expected one. */
    private static boolean decodeBits(long[] raw, int bits, Palette palette, int[] arr) {
        if (raw == null || bits <= 0 || bits > 32) {
            return false;
        }
        int perLong = 64 / bits;
        if ((long) raw.length * perLong < 4096) {
            return false;
        }
        long mask = (1L << bits) - 1;
        int[] lut = null;
        if (bits <= 8) {
            // small palette (list or map): an id -> state table
            lut = new int[1 << bits];
            try {
                for (int id = 0; id < lut.length; id++) {
                    lut[id] = palette.idToState(id);
                }
            } catch (RuntimeException outOfPalette) {
                return false;
            }
        }
        int k = 0;
        for (int li = 0; k < 4096; li++) {
            long word = raw[li];
            for (int j = 0; j < perLong && k < 4096; j++) {
                int id = (int) (word & mask);
                arr[k++] = lut != null ? lut[id] : palette.idToState(id);
                word >>>= bits;
            }
        }
        return true;
    }

    /** Edges: for each face (0 west x=0, 1 east x=15, 2 north z=0, 3 south z=15) 256 "covers" bits. */
    private static void writeEdges(int[] arr, BlockTable table, long[] edges, int section) {
        int base = section * 16;
        if (arr == null) {
            return; // air: all zeros
        }
        for (int ly = 0; ly < 16; ly++) {
            for (int a = 0; a < 16; a++) {
                int bit = ly * 16 + a;
                int w = base + (bit >> 6);
                long m = 1L << (bit & 63);
                if (table.covers(arr[(ly << 8) | (a << 4)])) {
                    edges[w] |= m; // west: x=0, along z
                }
                if (table.covers(arr[(ly << 8) | (a << 4) | 15])) {
                    edges[w + 4] |= m; // east: x=15
                }
                if (table.covers(arr[(ly << 8) | a])) {
                    edges[w + 8] |= m; // north: z=0, along x
                }
                if (table.covers(arr[(ly << 8) | (15 << 4) | a])) {
                    edges[w + 12] |= m; // south: z=15
                }
            }
        }
    }

    private static void writeEdgesDirect(BaseChunk section, BlockTable table, long[] edges, int i) {
        if (section == null || section.isEmpty()) {
            return;
        }
        int base = i * 16;
        if (section instanceof Chunk_v1_18) {
            DataPalette dp = ((Chunk_v1_18) section).getChunkData();
            if (dp != null && dp.palette != null) {
                Palette p = dp.palette;
                if (dp.storage == null) {
                    // single-block section: edges all the same
                    if (table.covers(p.idToState(0))) {
                        for (int k = 0; k < 16; k++) {
                            edges[base + k] = -1L;
                        }
                    }
                    return;
                }
                for (int ly = 0; ly < 16; ly++) {
                    for (int a = 0; a < 16; a++) {
                        int bit = ly * 16 + a;
                        int w = base + (bit >> 6);
                        long m = 1L << (bit & 63);
                        int row = ly << 8;
                        if (table.covers(p.idToState(dp.storage.get(row | (a << 4))))) {
                            edges[w] |= m;
                        }
                        if (table.covers(p.idToState(dp.storage.get(row | (a << 4) | 15)))) {
                            edges[w + 4] |= m;
                        }
                        if (table.covers(p.idToState(dp.storage.get(row | a)))) {
                            edges[w + 8] |= m;
                        }
                        if (table.covers(p.idToState(dp.storage.get(row | (15 << 4) | a)))) {
                            edges[w + 12] |= m;
                        }
                    }
                }
                return;
            }
        }
        for (int ly = 0; ly < 16; ly++) {
            for (int a = 0; a < 16; a++) {
                int bit = ly * 16 + a;
                int w = base + (bit >> 6);
                long m = 1L << (bit & 63);
                if (table.covers(section.getBlockId(0, ly, a))) {
                    edges[w] |= m;
                }
                if (table.covers(section.getBlockId(15, ly, a))) {
                    edges[w + 4] |= m;
                }
                if (table.covers(section.getBlockId(a, ly, 0))) {
                    edges[w + 8] |= m;
                }
                if (table.covers(section.getBlockId(a, ly, 15))) {
                    edges[w + 12] |= m;
                }
            }
        }
    }

    /** Reads an edge bit: face 0..3, local height in the section, coordinate along the edge. */
    public static boolean edgeBit(long[] edges, int section, int face, int ly, int along) {
        int bit = ly * 16 + along;
        int w = section * 16 + face * 4 + (bit >> 6);
        return w >= 0 && w < edges.length && (edges[w] & (1L << (bit & 63))) != 0;
    }

    private static int exposure(BaseChunk[] sections, int[][] data, boolean[] decoded, int i, int x, int ly, int z,
                                int n, int minY, int baseX, int baseZ, BlockTable table, Neighbors neighbors) {
        boolean unknown = false;
        int y = minY + i * 16 + ly;
        // six neighbors
        for (int dir = 0; dir < 6; dir++) {
            int nx = x;
            int nly = ly;
            int nz = z;
            switch (dir) {
                case 0: nx--; break;
                case 1: nx++; break;
                case 2: nz--; break;
                case 3: nz++; break;
                case 4: nly--; break;
                default: nly++; break;
            }
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15) {
                int c = neighbors == null ? UNKNOWN : neighbors.covering(baseX + nx, y, baseZ + nz);
                if (c == VISIBLE) {
                    return VISIBLE;
                }
                if (c == UNKNOWN) {
                    unknown = true;
                }
                continue;
            }
            int ni = i;
            if (nly < 0) {
                ni--;
                nly += 16;
            } else if (nly > 15) {
                ni++;
                nly -= 16;
            }
            if (ni < 0) {
                continue; // below the bottom of the world: covered
            }
            if (ni >= n) {
                return VISIBLE; // above the world top: air
            }
            ensure(sections, data, decoded, ni);
            int[] narr = data[ni];
            if (narr == null) {
                return VISIBLE; // empty section: air
            }
            if (!table.covers(narr[(nly << 8) | (nz << 4) | nx])) {
                return VISIBLE;
            }
        }
        return unknown ? UNKNOWN : COVERING;
    }

    /** The filler: a full, non-hideable neighbor, otherwise the world's default one. */
    private static int pickReplacement(BaseChunk[] sections, int[][] data, boolean[] decoded, int i, int x, int ly,
                                       int z, int n, int minY, BlockTable table, Settings settings, int y) {
        int[][] offsets = {{0, -1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};
        for (int[] o : offsets) {
            int nx = x + o[0];
            int nz = z + o[2];
            int nly = ly + o[1];
            int ni = i;
            if (nly < 0) {
                ni--;
                nly += 16;
            } else if (nly > 15) {
                ni++;
                nly -= 16;
            }
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15 || ni < 0 || ni >= n) {
                continue;
            }
            ensure(sections, data, decoded, ni);
            int[] narr = data[ni];
            if (narr == null) {
                continue;
            }
            int id = narr[(nly << 8) | (nz << 4) | nx];
            byte f = table.flags(id);
            if ((f & BlockTable.OCCLUDING) != 0 && (f & BlockTable.HIDE) == 0) {
                return id;
            }
        }
        return table.defaultFiller(settings.env, y);
    }

    /** Fake ore for that position, or -1: deterministic. */
    static int fakeFor(int x, int y, int z, BlockTable table, Settings settings) {
        int[] fakes = table.fakes();
        if (fakes.length == 0 || settings.density <= 0.0) {
            return -1;
        }
        long h = settings.salt;
        h ^= x * 0x9E3779B97F4A7C15L;
        h ^= y * 0xC2B2AE3D27D4EB4FL;
        h ^= z * 0x165667B19E3779F9L;
        h ^= (h >>> 31);
        h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 29);
        double u = ((h >>> 11) & ((1L << 53) - 1)) / (double) (1L << 53);
        if (u >= settings.density) {
            return -1;
        }
        return fakes[(int) ((h >>> 3) % fakes.length + fakes.length) % fakes.length];
    }
}
