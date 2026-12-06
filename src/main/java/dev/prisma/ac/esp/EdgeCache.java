package dev.prisma.ac.esp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v9 (anti-xray): the chunk edges, to decide the blocks on the border.
 *
 * For every chunk that has already gone through the filter (for any player: the world is
 * the same for everyone) the four side faces are kept, one bit per block:
 * "covers" or "lets you see". 3 KB per chunk. They are updated when a block on the
 * edge changes and thrown away when the chunk unloads.
 */
public final class EdgeCache {

    private static final class Entry {
        final int minY;
        final long[] edges;

        Entry(int minY, long[] edges) {
            this.minY = minY;
            this.edges = edges;
        }
    }

    private final Map<String, Map<Long, Entry>> worlds = new ConcurrentHashMap<>();

    /**
     * 0.12.1 (performance): the key is mixed (reversibly, so it stays unique). Long.hashCode of
     * {@code cx << 32 | cz} is {@code cx ^ cz}: all the chunks on the same "diagonal" ended up in the same
     * bucket of the map, which became a tree to walk on every query.
     */
    private static long chunkKey(int cx, int cz) {
        long k = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }

    private Map<Long, Entry> world(String world) {
        return worlds.computeIfAbsent(world == null ? "?" : world, w -> new ConcurrentHashMap<>());
    }

    public void put(String world, int cx, int cz, int minY, long[] edges) {
        world(world).put(chunkKey(cx, cz), new Entry(minY, edges));
    }

    public boolean has(String world, int cx, int cz) {
        return world(world).containsKey(chunkKey(cx, cz));
    }

    public void remove(String world, int cx, int cz) {
        Map<Long, Entry> w = worlds.get(world == null ? "?" : world);
        if (w != null) {
            w.remove(chunkKey(cx, cz));
        }
    }

    public void clearWorld(String world) {
        worlds.remove(world);
    }

    public int size() {
        int n = 0;
        for (Map<Long, Entry> w : worlds.values()) {
            n += w.size();
        }
        return n;
    }

    /**
     * Does the world block (x, y, z), which sits on the edge of ITS chunk, cover?
     *
     * @return {@link ChunkObfuscator#COVERING}, VISIBLE or UNKNOWN
     */
    public int covering(String world, int x, int y, int z) {
        return covering(world(world).get(chunkKey(x >> 4, z >> 4)), x, y, z);
    }

    /**
     * 0.12.1: the neighbors of ONE chunk, for {@link ChunkObfuscator#process}. The filter asks about the edges
     * ~24 000 times per chunk (every block on the border): before, every query was two lookups in the concurrent
     * maps with a new Long, and on the load test (20 bots) it cost as much as the whole rest of the filter. Now the
     * 9 surrounding chunks are looked up only once, at the first query.
     */
    public ChunkObfuscator.Neighbors around(String world, int cx, int cz) {
        final Map<Long, Entry> w = world(world);
        return new ChunkObfuscator.Neighbors() {
            private final Entry[] near = new Entry[9];
            private final boolean[] looked = new boolean[9];

            @Override
            public int covering(int x, int y, int z) {
                int dx = (x >> 4) - cx;
                int dz = (z >> 4) - cz;
                Entry e;
                if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                    int i = (dx + 1) * 3 + dz + 1;
                    if (!looked[i]) {
                        looked[i] = true;
                        near[i] = w.get(chunkKey(cx + dx, cz + dz));
                    }
                    e = near[i];
                } else {
                    e = w.get(chunkKey(x >> 4, z >> 4));
                }
                return EdgeCache.covering(e, x, y, z);
            }
        };
    }

    private static int covering(Entry e, int x, int y, int z) {
        if (e == null) {
            return ChunkObfuscator.UNKNOWN;
        }
        int lx = x & 15;
        int lz = z & 15;
        int face;
        int along;
        if (lx == 0) {
            face = 0;
            along = lz;
        } else if (lx == 15) {
            face = 1;
            along = lz;
        } else if (lz == 0) {
            face = 2;
            along = lx;
        } else if (lz == 15) {
            face = 3;
            along = lx;
        } else {
            return ChunkObfuscator.UNKNOWN;
        }
        int rel = y - e.minY;
        if (rel < 0) {
            return ChunkObfuscator.COVERING;
        }
        int section = rel >> 4;
        if (section * 16 >= e.edges.length) {
            return ChunkObfuscator.VISIBLE;
        }
        return ChunkObfuscator.edgeBit(e.edges, section, face, rel & 15, along)
                ? ChunkObfuscator.COVERING : ChunkObfuscator.VISIBLE;
    }

    /** A block on the edge changed (main thread). */
    public void update(String world, int x, int y, int z, boolean covers) {
        Entry e = world(world).get(chunkKey(x >> 4, z >> 4));
        if (e == null) {
            return;
        }
        int lx = x & 15;
        int lz = z & 15;
        int rel = y - e.minY;
        if (rel < 0 || (rel >> 4) * 16 >= e.edges.length) {
            return;
        }
        int section = rel >> 4;
        int ly = rel & 15;
        if (lx == 0) {
            set(e.edges, section, 0, ly, lz, covers);
        }
        if (lx == 15) {
            set(e.edges, section, 1, ly, lz, covers);
        }
        if (lz == 0) {
            set(e.edges, section, 2, ly, lx, covers);
        }
        if (lz == 15) {
            set(e.edges, section, 3, ly, lx, covers);
        }
    }

    private static void set(long[] edges, int section, int face, int ly, int along, boolean value) {
        int bit = ly * 16 + along;
        int w = section * 16 + face * 4 + (bit >> 6);
        long m = 1L << (bit & 63);
        synchronized (edges) {
            if (value) {
                edges[w] |= m;
            } else {
                edges[w] &= ~m;
            }
        }
    }
}
