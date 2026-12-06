package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * v9 (anti-xray): a table for every block state of the protocol, with
 * a few properties in one byte. It is built only once (off the main
 * thread) and then read without locks from the network threads.
 *
 * <ul>
 *   <li>OCCLUDING: full, opaque block, hides what's behind it
 *       (Bukkit's {@code Material#isOccluding});</li>
 *   <li>ORE / CONTAINER / RARE: the three categories that can be hidden;</li>
 *   <li>BASE: the "filler" (stone, deepslate, netherrack...) that can
 *       become a fake ore in fake mode.</li>
 * </ul>
 */
public final class BlockTable {

    public static final byte OCCLUDING = 1;
    public static final byte ORE = 2;
    public static final byte CONTAINER = 4;
    public static final byte RARE = 8;
    public static final byte BASE = 16;
    public static final byte HIDE = ORE | CONTAINER | RARE;

    private final byte[] flags;
    private final int stone;
    private final int deepslate;
    private final int netherrack;
    private final int endStone;
    private final int[] fakes;
    private final Map<String, Byte> byName;

    private BlockTable(byte[] flags, int stone, int deepslate, int netherrack, int endStone, int[] fakes,
                       Map<String, Byte> byName) {
        this.flags = flags;
        this.stone = stone;
        this.deepslate = deepslate;
        this.netherrack = netherrack;
        this.endStone = endStone;
        this.fakes = fakes;
        this.byName = byName;
    }

    /** Stone, deepslate and tuff are the filler; netherrack, basalt and end stone in the other worlds. */
    public static final Set<String> DEFAULT_BASE = Set.of(
            "stone", "deepslate", "tuff", "andesite", "diorite", "granite", "calcite",
            "netherrack", "basalt", "blackstone", "end_stone");

    /**
     * Builds the table for the server version.
     *
     * @param occluding  block name (e.g. "stone") -> full, opaque block
     * @param ores       names of the ores to hide (empty = category off)
     * @param containers names of the containers
     * @param rare       names of the rare blocks
     * @param fakeNames  blocks used as fake ores
     */
    public static BlockTable build(ClientVersion version, Predicate<String> occluding, Collection<String> ores,
                                   Collection<String> containers, Collection<String> rare,
                                   Collection<String> fakeNames) {
        Set<String> oreSet = normalize(ores);
        Set<String> containerSet = normalize(containers);
        Set<String> rareSet = normalize(rare);
        Map<String, Boolean> occlusionCache = new HashMap<>();
        Map<String, Byte> byName = new HashMap<>();
        List<byte[]> chunks = new ArrayList<>();
        int max = -1;
        byte[] flags = new byte[70000];
        int misses = 0;
        for (int id = 0; id < flags.length; id++) {
            WrappedBlockState state;
            try {
                state = WrappedBlockState.getByGlobalId(version, id, false);
            } catch (Throwable error) {
                state = null;
            }
            if (state == null || state.getGlobalId() != id) {
                if (++misses > 2000 && max >= 0) {
                    break;
                }
                continue;
            }
            misses = 0;
            max = id;
            String name = nameOf(state);
            boolean occ = occlusionCache.computeIfAbsent(name, n -> {
                try {
                    return occluding.test(n);
                } catch (Throwable error) {
                    return Heuristics.occluding(n);
                }
            });
            byte f = 0;
            if (occ) {
                f |= OCCLUDING;
            }
            if (oreSet.contains(name)) {
                f |= ORE;
            }
            if (containerSet.contains(name)) {
                f |= CONTAINER;
            }
            if (rareSet.contains(name)) {
                f |= RARE;
            }
            if (DEFAULT_BASE.contains(name) && occ) {
                f |= BASE;
            }
            flags[id] = f;
            byName.merge(name, f, (a, b) -> (byte) (a | b));
        }
        byte[] exact = new byte[max + 1];
        System.arraycopy(flags, 0, exact, 0, max + 1);
        List<Integer> fakeIds = new ArrayList<>();
        for (String n : normalize(fakeNames)) {
            int id = defaultId(version, n);
            if (id > 0) {
                fakeIds.add(id);
            }
        }
        int[] fakes = fakeIds.stream().mapToInt(Integer::intValue).toArray();
        return new BlockTable(exact, defaultId(version, "stone"), defaultId(version, "deepslate"),
                defaultId(version, "netherrack"), defaultId(version, "end_stone"), fakes, byName);
    }

    private static int defaultId(ClientVersion version, String name) {
        try {
            com.github.retrooper.packetevents.protocol.world.states.type.StateType type = StateTypes.getByName(name);
            if (type == null) {
                return -1;
            }
            return WrappedBlockState.getDefaultState(version, type).getGlobalId();
        } catch (Throwable error) {
            return -1;
        }
    }

    static String nameOf(WrappedBlockState state) {
        String n = String.valueOf(state.getType().getName()).toLowerCase(Locale.ROOT);
        int colon = n.indexOf(':');
        return colon >= 0 ? n.substring(colon + 1) : n;
    }

    private static Set<String> normalize(Collection<String> names) {
        Set<String> out = new HashSet<>();
        if (names == null) {
            return out;
        }
        for (String n : names) {
            if (n == null) {
                continue;
            }
            String s = n.trim().toLowerCase(Locale.ROOT);
            int colon = s.indexOf(':');
            if (colon >= 0) {
                s = s.substring(colon + 1);
            }
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------------

    public int size() {
        return flags.length;
    }

    public byte flags(int id) {
        return id >= 0 && id < flags.length ? flags[id] : 0;
    }

    /** Hides what's behind it: opaque, or itself hidden (it will be replaced by stone). */
    public boolean covers(int id) {
        return (flags(id) & (OCCLUDING | HIDE)) != 0;
    }

    public boolean hideable(int id) {
        return (flags(id) & HIDE) != 0;
    }

    /** Flags by block name (Bukkit Material), for the main thread. */
    public byte flagsByName(String name) {
        Byte f = byName.get(name.toLowerCase(Locale.ROOT));
        return f == null ? 0 : f;
    }

    /** Default filler for the world and the Y level. */
    public int defaultFiller(int env, int y) {
        if (env == 1 && netherrack > 0) {
            return netherrack;
        }
        if (env == 2 && endStone > 0) {
            return endStone;
        }
        if (y < 0 && deepslate > 0) {
            return deepslate;
        }
        return stone;
    }

    public int[] fakes() {
        return fakes;
    }

    /** Names recognized as full and opaque, for tests without a server. */
    public static final class Heuristics {
        private Heuristics() {
        }

        private static final String[] TRANSPARENT = {
                "air", "water", "lava", "glass", "pane", "leaves", "ice", "slab", "stairs", "fence", "wall",
                "door", "trapdoor", "bars", "chest", "spawner", "carpet", "snow", "farmland", "path", "barrier",
                "beacon", "hopper", "cauldron", "anvil", "bed", "bell", "lantern", "torch", "sign", "banner",
                "head", "skull", "pot", "sapling", "flower", "grass", "fern", "mushroom", "crop", "wheat",
                "carrots", "potatoes", "beetroots", "vine", "ladder", "rail", "plate", "button", "lever",
                "cobweb", "scaffolding", "honey_block", "slime", "piston_head", "candle", "chain", "rod",
                "conduit", "powder_snow", "amethyst_cluster", "bud", "dripstone", "roots", "azalea", "kelp",
                "seagrass", "coral", "sculk_sensor", "sculk_shrieker", "sculk_vein", "shulker_box", "vault",
                "trial_spawner", "end_portal_frame", "cake", "brewing_stand", "enchanting_table", "lectern",
                "grindstone", "stonecutter", "campfire", "composter", "daylight_detector", "repeater",
                "comparator", "redstone_wire", "tripwire", "flower_pot", "frame", "moss_carpet",
                "big_dripleaf", "small_dripleaf", "pickle", "turtle_egg", "sniffer_egg", "decorated_pot",
                "crafter", "heavy_core", "creaking_heart", "leaf_litter", "bush", "cactus", "bamboo",
                "sugar_cane", "chorus", "dragon_egg", "egg", "structure_void", "moving_piston", "fire",
                "portal", "end_gateway", "bubble_column", "tinted_glass", "mangrove_roots", "hanging",
                "pale_moss_carpet", "resin_clump", "firefly_bush", "dried_ghast", "copper_grate", "shelf",
                "lightning_rod", "golem"};

        private static final Set<String> SOLID = Set.of("grass_block", "mushroom_stem", "red_mushroom_block",
                "brown_mushroom_block", "snow_block", "packed_ice", "blue_ice", "chain_command_block",
                "wall_torch_unused");

        public static boolean occluding(String name) {
            if (SOLID.contains(name)) {
                return true;
            }
            if (name.equals("light")) {
                return false;
            }
            for (String t : TRANSPARENT) {
                if (name.contains(t)) {
                    return false;
                }
            }
            return true;
        }
    }
}
