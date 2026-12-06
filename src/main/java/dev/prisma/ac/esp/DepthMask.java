package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Depth-based anti-xray: "below the deepslate you cannot see".
 *
 * <h3>The rule</h3>
 * For each player there is a "floor": {@code min(layerY, player y - below)},
 * rounded down to the section (16 blocks).
 * <ul>
 *   <li>whoever is above the deepslate has the floor at {@code layerY} (0): they do not
 *       receive anything of what lies below the deepslate;</li>
 *   <li>whoever is already in the deepslate receives nothing beyond {@code below}
 *       blocks (and up to 15 more, because of the rounding) below themselves.</li>
 * </ul>
 *
 * <h3>What arrives in place of the real blocks</h3>
 * Solid rock: deepslate below y 0, stone above, with FAKE ores
 * of the same type as the rock (deepslate_diamond_ore in the deepslate,
 * diamond_ore in the stone), chosen deterministically by position.
 * Never air: the void would be noticed immediately. The topmost layer of the
 * fake part is plain rock, without ores: if someone gets to see it from a
 * ravine, it looks like the bottom of any ordinary cave.
 *
 * Empty sections (all air: void worlds, skyblock) stay empty: there
 * is nothing to hide there, and filling them would create a fake floor
 * the client would fall onto.
 *
 * Overworld only. The block-entity data (chests, spawners) of the
 * replaced sections is removed from the packet.
 */
public final class DepthMask {

    /** No floor: nothing to hide. */
    public static final int NONE = Integer.MIN_VALUE;

    private DepthMask() {
    }

    /** The floor for a player with feet at {@code y}, with {@code extra} additional blocks of margin. */
    public static int floorFor(double y, int layerY, int below) {
        return floorFor(y, layerY, below, 0.0);
    }

    public static int floorFor(double y, int layerY, int below, double extra) {
        int floor = (int) Math.min(layerY, Math.floor(y - extra) - below);
        return Math.floorDiv(floor, 16) * 16;
    }

    /** The fake ores split by rock: the "deepslate_" ones in the deepslate, the others in the stone. */
    public static final class Palette {
        final int[] stone;
        final int[] deep;

        Palette(int[] stone, int[] deep) {
            this.stone = stone;
            this.deep = deep;
        }
    }

    private static final Set<String> NOT_IN_ROCK = Set.of(
            "ancient_debris", "nether_gold_ore", "nether_quartz_ore", "gilded_blackstone");

    /** From the names in the list of fakes (config). Unknown names: skipped. */
    public static Palette palette(ClientVersion version, Collection<String> names) {
        List<Integer> stone = new ArrayList<>();
        List<Integer> deep = new ArrayList<>();
        for (String raw : names) {
            String name = raw.toLowerCase(Locale.ROOT).replace("minecraft:", "").trim();
            if (NOT_IN_ROCK.contains(name)) {
                continue;
            }
            StateType type = StateTypes.getByName(name);
            if (type == null) {
                continue;
            }
            int id = WrappedBlockState.getDefaultState(version, type).getGlobalId();
            if (id <= 0) {
                continue;
            }
            (name.startsWith("deepslate_") ? deep : stone).add(id);
        }
        if (deep.isEmpty()) {
            deep.addAll(stone);
        }
        if (stone.isEmpty()) {
            stone.addAll(deep);
        }
        return new Palette(stone.stream().mapToInt(Integer::intValue).toArray(),
                deep.stream().mapToInt(Integer::intValue).toArray());
    }

    /** What was hidden. */
    public static final class Result {
        public int maskedSections;
        /** top (exclusive) of the highest fake section; NONE if nothing */
        public int maskedTop = NONE;
        /** bit i = section i (from the bottom) is fake */
        public long maskedBits;
        public final List<TileEntity> removedTiles = new ArrayList<>();
    }

    /**
     * Replaces the sections that lie entirely below {@code floorY}.
     *
     * @param sections the chunk's sections, from the bottom; they are replaced in place
     * @param palette  the fake ores per rock; null = the anti-xray ones
     */
    public static Result apply(BaseChunk[] sections, int minY, int chunkX, int chunkZ, int floorY,
                               TileEntity[] tiles, BlockTable table, ChunkObfuscator.Settings settings,
                               Palette palette) {
        Result result = new Result();
        if (floorY == NONE) {
            return result;
        }
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        int topSection = -1;
        for (int i = 0; i < sections.length; i++) {
            if (minY + i * 16 + 16 > floorY) {
                break;
            }
            topSection = i;
        }
        for (int i = 0; i <= topSection; i++) {
            int sectionY = minY + i * 16;
            BaseChunk old = sections[i];
            if (old == null || old.isEmpty()) {
                continue; // all air (void worlds): stays empty
            }
            DataPalette biomes = old instanceof Chunk_v1_18 ? ((Chunk_v1_18) old).getBiomeData() : null;
            if (biomes == null) {
                continue; // a format we do not know: better not to touch it
            }
            DataPalette blocks = DataPalette.createForChunk();
            for (int ly = 0; ly < 16; ly++) {
                int y = sectionY + ly;
                int filler = table.defaultFiller(settings.env, y);
                // the last layer at the top: plain rock
                boolean plain = i == topSection && ly == 15;
                int[] choices = palette == null ? null : (y < 0 ? palette.deep : palette.stone);
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int id = filler;
                        if (!plain) {
                            int fake = choices == null
                                    ? ChunkObfuscator.fakeFor(baseX + x, y, baseZ + z, table, settings)
                                    : pick(baseX + x, y, baseZ + z, choices, settings);
                            if (fake > 0) {
                                id = fake;
                            }
                        }
                        blocks.set(x, ly, z, id);
                    }
                }
            }
            sections[i] = new Chunk_v1_18(4096, 0, blocks, biomes);
            result.maskedSections++;
            result.maskedBits |= 1L << Math.min(63, i);
            result.maskedTop = sectionY + 16;
        }
        if (result.maskedSections > 0 && tiles != null) {
            for (TileEntity tile : tiles) {
                if (tile != null && isMasked(result.maskedBits, minY, tile.getY())) {
                    result.removedTiles.add(tile);
                }
            }
        }
        return result;
    }

    /** Does height y fall in a replaced section? */
    public static boolean isMasked(long bits, int minY, int y) {
        int index = (y - minY) >> 4;
        return bits != 0 && index >= 0 && index < 64 && (bits & (1L << index)) != 0;
    }

    /** Fake ore for that position, or -1: deterministic (same point = same fake). */
    static int pick(int x, int y, int z, int[] choices, ChunkObfuscator.Settings settings) {
        if (choices.length == 0 || settings.density <= 0.0) {
            return -1;
        }
        long h = settings.salt ^ 0x5DEECE66DL;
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
        return choices[(int) (((h >>> 3) % choices.length + choices.length) % choices.length)];
    }
}
