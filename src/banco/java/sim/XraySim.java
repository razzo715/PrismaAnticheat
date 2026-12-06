package sim;

import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.stream.NetStreamInput;
import com.github.retrooper.packetevents.protocol.stream.NetStreamOutput;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import dev.prisma.ac.esp.BlockTable;
import dev.prisma.ac.esp.ChunkObfuscator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

/** Anti-xray tests on the data of a chunk, without a server. */
public final class XraySim {

    static final ClientVersion V = ClientVersion.V_1_21_11;
    static int failures;
    static BlockTable table;

    static int id(String name) {
        return WrappedBlockState.getDefaultState(V, StateTypes.getByName(name)).getGlobalId();
    }

    static void expect(String what, boolean ok) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %s%n", ok ? "OK" : "ERROR", what);
    }

    /** 24 sections from -64: stone up to y=62 (deepslate below 0), air above. */
    static BaseChunk[] solidChunk() {
        BaseChunk[] s = new BaseChunk[24];
        int stone = id("stone");
        int deep = id("deepslate");
        for (int i = 0; i < 24; i++) {
            Chunk_v1_18 c = new Chunk_v1_18();
            // a new palette is empty: air must be registered first
            // (in real packets the palette arrives already full)
            c.set(0, 0, 0, 0);
            int sy = -64 + i * 16;
            if (sy <= 62) {
                for (int ly = 0; ly < 16; ly++) {
                    int y = sy + ly;
                    if (y > 62) {
                        break;
                    }
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            c.set(x, ly, z, y < 0 ? deep : stone);
                        }
                    }
                }
            }
            s[i] = c;
        }
        return s;
    }

    static void set(BaseChunk[] s, int x, int y, int z, int state) {
        s[(y + 64) >> 4].set(x & 15, (y + 64) & 15, z & 15, state);
    }

    static int get(BaseChunk[] s, int x, int y, int z) {
        return s[(y + 64) >> 4].getBlockId(x & 15, (y + 64) & 15, z & 15);
    }

    public static void main(String[] args) throws Exception {
        PeStub.install();
        long t0 = System.nanoTime();
        table = BlockTable.build(V, BlockTable.Heuristics::occluding,
                List.of("diamond_ore", "deepslate_diamond_ore", "iron_ore", "gold_ore", "coal_ore"),
                List.of("chest", "barrel"), List.of("spawner"),
                List.of("diamond_ore", "gold_ore", "iron_ore"));
        System.out.printf("table: %d states in %d ms%n", table.size(), (System.nanoTime() - t0) / 1_000_000);
        int diamond = id("diamond_ore");
        int deepDiamond = id("deepslate_diamond_ore");
        int stone = id("stone");
        int deep = id("deepslate");
        int air = id("air");
        int chest = id("chest");
        int spawner = id("spawner");
        int glass = id("glass");
        int water = id("water");

        // ---------- hide mode ----------
        BaseChunk[] s = solidChunk();
        set(s, 5, 20, 5, diamond);            // buried
        set(s, 6, -20, 6, deepDiamond);       // buried in deepslate
        set(s, 7, 30, 7, diamond);            // with a cave next to it
        set(s, 8, 30, 7, air);
        set(s, 9, 10, 9, diamond);            // two adjacent, buried
        set(s, 10, 10, 9, diamond);
        set(s, 3, 40, 3, chest);              // buried chest
        set(s, 12, 40, 12, chest);            // double chest, one half sees the air
        set(s, 13, 40, 12, chest);
        set(s, 11, 40, 12, air);
        set(s, 4, 50, 11, spawner);           // spawner in a room
        set(s, 4, 51, 11, air);
        set(s, 2, 15, 13, diamond);           // behind glass
        set(s, 2, 15, 14, glass);
        set(s, 5, 25, 2, diamond);            // next to water
        set(s, 5, 26, 2, water);
        set(s, 0, 22, 8, diamond);            // on the west edge (unknown neighbor)
        set(s, 15, 23, 8, diamond);           // on the east edge (known neighbor: air)
        set(s, 8, 24, 0, diamond);            // on the north edge (known neighbor: full)
        NBTCompound nbt = new NBTCompound();
        TileEntity chestTile = new TileEntity((byte) ((3 << 4) | 3), (short) 40, 1, nbt);
        TileEntity chest2 = new TileEntity((byte) ((12 << 4) | 12), (short) 40, 1, new NBTCompound());
        TileEntity[] tiles = {chestTile, chest2};
        ChunkObfuscator.Settings st = new ChunkObfuscator.Settings();
        ChunkObfuscator.Neighbors nb = (x, y, z) -> {
            if (x < 0) {
                return ChunkObfuscator.UNKNOWN;          // west chunk not yet sent
            }
            if (x > 15) {
                return ChunkObfuscator.VISIBLE;          // east chunk: air on the border
            }
            return ChunkObfuscator.COVERING;             // north/south: full
        };
        long t1 = System.nanoTime();
        ChunkObfuscator.Result r = ChunkObfuscator.process(s, -64, 0, 0, tiles, table, nb, st);
        long hideNs = System.nanoTime() - t1;
        expect("buried diamond -> stone", get(s, 5, 20, 5) == stone);
        expect("diamond buried in deepslate -> deepslate", get(s, 6, -20, 6) == deep);
        expect("diamond on the cave wall stays", get(s, 7, 30, 7) == diamond);
        expect("two adjacent buried diamonds -> both hidden",
                get(s, 9, 10, 9) != diamond && get(s, 10, 10, 9) != diamond);
        expect("buried chest hidden", get(s, 3, 40, 3) != chest);
        expect("double chest with one half in the air: both visible",
                get(s, 12, 40, 12) == chest && get(s, 13, 40, 12) == chest);
        expect("spawner in a room stays", get(s, 4, 50, 11) == spawner);
        expect("diamond behind glass stays", get(s, 2, 15, 13) == diamond);
        expect("diamond next to water stays", get(s, 5, 25, 2) == diamond);
        expect("west edge (unknown neighbor): hidden and pending",
                get(s, 0, 22, 8) != diamond && r.pending.stream().anyMatch(p -> p[0] == ChunkObfuscator.key(0, 22, 8)));
        expect("east edge (air neighbor): stays", get(s, 15, 23, 8) == diamond);
        expect("north edge (full neighbor): hidden, not pending",
                get(s, 8, 24, 0) != diamond && r.pending.stream().noneMatch(p -> p[0] == ChunkObfuscator.key(8, 24, 0)));
        expect("data of the buried chest removed from the packet", r.removedTiles.contains(chestTile)
                && !r.removedTiles.contains(chest2));
        expect("buried chest among the hidden 'special' blocks", r.hiddenSpecial.contains(ChunkObfuscator.key(3, 40, 3)));
        // edges: x=0 at y=22 was diamond (covers), at y=100 air
        expect("west edge recorded: full at y=22, air at y=100",
                ChunkObfuscator.edgeBit(r.edges, (22 + 64) >> 4, 0, (22 + 64) & 15, 8)
                        && !ChunkObfuscator.edgeBit(r.edges, (100 + 64) >> 4, 0, (100 + 64) & 15, 8));

        // the rewritten data encode and re-encode identically
        boolean roundTrip = true;
        for (BaseChunk c : s) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            Chunk_v1_18.write(new NetStreamOutput(bytes), (Chunk_v1_18) c);
            Chunk_v1_18 back = Chunk_v1_18.read(new NetStreamInput(new ByteArrayInputStream(bytes.toByteArray())));
            for (int i = 0; i < 4096 && roundTrip; i++) {
                if (back.getBlockId(i & 15, i >> 8, (i >> 4) & 15) != c.getBlockId(i & 15, i >> 8, (i >> 4) & 15)) {
                    roundTrip = false;
                }
            }
        }
        expect("rewritten sections: encoding and decoding identical", roundTrip);

        // ---------- fake mode ----------
        BaseChunk[] f1 = solidChunk();
        set(f1, 7, 30, 7, diamond);
        set(f1, 8, 30, 7, air);
        ChunkObfuscator.Settings fs = new ChunkObfuscator.Settings();
        fs.fake = true;
        fs.salt = 1234L;
        long t2 = System.nanoTime();
        ChunkObfuscator.Result fr = ChunkObfuscator.process(f1, -64, 3, 5, null, table,
                (x, y, z) -> ChunkObfuscator.COVERING, fs);
        long fakeNs = System.nanoTime() - t2;
        int fakes = 0;
        int covered = 0;
        boolean exposedFake = false;
        boolean aboveMax = false;
        for (int y = -63; y <= 61; y++) {
            for (int z = 1; z < 15; z++) {
                for (int x = 1; x < 15; x++) {
                    int b = get(f1, x, y, z);
                    boolean isFake = b != stone && b != deep && b != air && !(x == 7 && y == 30 && z == 7);
                    if (y <= 64 && !(x == 8 && y == 30 && z == 7)) {
                        covered++;
                    }
                    if (isFake) {
                        fakes++;
                        if (y > 64) {
                            aboveMax = true;
                        }
                    }
                }
            }
        }
        // surface (y=62) and cave walls never faked
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int b = get(f1, x, 62, z);
                if (b != stone) {
                    exposedFake = true;
                    System.out.println("  fake on the surface at " + x + ",62," + z + " = " + b);
                }
            }
        }
        int nearCave = get(f1, 8, 31, 7);
        if (nearCave != stone && nearCave != deep) {
            System.out.println("  fake above the cave = " + nearCave);
            exposedFake = true;
        }
        double ratio = fakes / (double) covered;
        expect(String.format("fake: %.1f%% of the covered rock faked (expected ~8%%)", ratio * 100), ratio > 0.06 && ratio < 0.10);
        expect("fake: no fakes exposed to the air (surface, cave)", !exposedFake);
        expect("fake: no fakes above maxY", !aboveMax);
        BaseChunk[] f2 = solidChunk();
        set(f2, 7, 30, 7, diamond);
        set(f2, 8, 30, 7, air);
        ChunkObfuscator.process(f2, -64, 3, 5, null, table, (x, y, z) -> ChunkObfuscator.COVERING, fs);
        boolean same = true;
        for (int i = 0; i < 24 && same; i++) {
            for (int k = 0; k < 4096; k++) {
                if (f1[i].getBlockId(k & 15, k >> 8, (k >> 4) & 15) != f2[i].getBlockId(k & 15, k >> 8, (k >> 4) & 15)) {
                    same = false;
                    break;
                }
            }
        }
        expect("fake: same chunk -> same fakes (two sends cannot be told apart by comparing them)", same);

        // steady-state time (after JVM warm-up)
        long hideTotal = 0;
        long fakeTotal = 0;
        int rounds = 30;
        for (int k = 0; k < rounds; k++) {
            BaseChunk[] a = solidChunk();
            for (int q = 0; q < 40; q++) {
                set(a, (q * 7) & 15, -60 + q * 3, (q * 5) & 15, diamond);
            }
            long ta = System.nanoTime();
            ChunkObfuscator.process(a, -64, k, 0, null, table, (x, y, z) -> ChunkObfuscator.COVERING, st);
            hideTotal += System.nanoTime() - ta;
            BaseChunk[] b2 = solidChunk();
            long tb = System.nanoTime();
            ChunkObfuscator.process(b2, -64, k, 0, null, table, (x, y, z) -> ChunkObfuscator.COVERING, fs);
            fakeTotal += System.nanoTime() - tb;
        }
        System.out.printf("steady-state time: hide %.2f ms/chunk, fake %.2f ms/chunk (first time %.1f / %.1f ms)%n",
                hideTotal / 1e6 / rounds, fakeTotal / 1e6 / rounds, hideNs / 1e6, fakeNs / 1e6);
        System.out.println(failures == 0 ? "ANTI-XRAY: ALL TESTS PASSED" : "ANTI-XRAY: " + failures + " TESTS FAILED");
    }
}
