package sim;

import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.stream.NetStreamInput;
import com.github.retrooper.packetevents.protocol.stream.NetStreamOutput;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import dev.prisma.ac.esp.BlockTable;
import dev.prisma.ac.esp.ChunkObfuscator;
import dev.prisma.ac.esp.DepthMask;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Tests of "below the deepslate you cannot see" ({@link DepthMask}) on the data of a
 * chunk, without a server. Uses the same fake chunk as {@link XraySim}.
 */
public final class DepthSim {

    static int failures;

    static void expect(String what, boolean ok, Object detail) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-62s %s%n", ok ? "OK" : "ERROR", what, detail == null ? "" : detail);
    }

    public static void main(String[] args) throws Exception {
        PeStub.install();
        BlockTable table = BlockTable.build(XraySim.V, BlockTable.Heuristics::occluding,
                List.of("diamond_ore", "deepslate_diamond_ore", "iron_ore", "gold_ore", "coal_ore"),
                List.of("chest", "barrel"), List.of("spawner"),
                List.of("diamond_ore", "gold_ore", "iron_ore"));
        XraySim.table = table;
        int air = XraySim.id("air");
        int deep = XraySim.id("deepslate");
        int stone = XraySim.id("stone");
        int diamond = XraySim.id("diamond_ore");
        int deepDiamond = XraySim.id("deepslate_diamond_ore");
        int chest = XraySim.id("chest");
        Set<Integer> fakes = new HashSet<>();
        for (int f : table.fakes()) {
            fakes.add(f);
        }
        // the fakes for the rock: as in the config (ancient_debris excluded)
        List<String> fakeNames = List.of("diamond_ore", "deepslate_diamond_ore", "gold_ore", "deepslate_gold_ore",
                "iron_ore", "deepslate_iron_ore", "ancient_debris");
        DepthMask.Palette palette = DepthMask.palette(XraySim.V, fakeNames);
        Set<Integer> deepFakes = new HashSet<>();
        for (String n : fakeNames) {
            if (n.startsWith("deepslate_")) {
                deepFakes.add(XraySim.id(n));
            }
        }

        // --- the floor ---
        expect("above the deepslate (y 64): floor at 0", DepthMask.floorFor(64.0, 0, 24) == 0,
                DepthMask.floorFor(64.0, 0, 24));
        expect("just above (y 24): floor at 0", DepthMask.floorFor(24.0, 0, 24) == 0,
                DepthMask.floorFor(24.0, 0, 24));
        expect("at y 10: floor at -16 (at least 24 blocks below)", DepthMask.floorFor(10.0, 0, 24) == -16,
                DepthMask.floorFor(10.0, 0, 24));
        expect("in the deepslate (y -30): floor at -64", DepthMask.floorFor(-30.0, 0, 24) == -64,
                DepthMask.floorFor(-30.0, 0, 24));
        boolean alwaysBelow = true;
        for (double y = -64; y <= 320; y += 0.5) {
            int floor = DepthMask.floorFor(y, 0, 24);
            if (floor > Math.min(0, y - 24)) {
                alwaysBelow = false;
            }
        }
        expect("never less than 24 blocks below the feet (or below height 0)", alwaysBelow, null);

        // --- a chunk with caves, ores and a chest below 0 ---
        BaseChunk[] s = XraySim.solidChunk();
        for (int x = 2; x < 14; x++) {
            for (int y = -40; y < -30; y++) {
                XraySim.set(s, x, y, 7, air);      // a cave in the deepslate
            }
        }
        XraySim.set(s, 5, -20, 5, deepDiamond);   // real buried ore
        XraySim.set(s, 6, -35, 7, deepDiamond);   // real ore on the cave wall
        XraySim.set(s, 4, -50, 4, chest);         // chest
        XraySim.set(s, 3, 20, 3, diamond);        // above 0: not touched
        XraySim.set(s, 9, 10, 9, air);            // an air bubble above 0
        TileEntity deepChest = new TileEntity((byte) ((4 << 4) | 4), (short) -50, 1, new NBTCompound());
        TileEntity highChest = new TileEntity((byte) ((1 << 4) | 1), (short) 40, 1, new NBTCompound());
        XraySim.set(s, 1, 40, 1, chest);

        ChunkObfuscator.Settings st = new ChunkObfuscator.Settings();
        st.fake = true;
        st.density = 0.06;
        st.salt = 99L;
        long t0 = System.nanoTime();
        DepthMask.Result r = DepthMask.apply(s, -64, 3, -2, 0, new TileEntity[]{deepChest, highChest}, table, st,
                palette);
        double ms = (System.nanoTime() - t0) / 1e6;

        expect("4 sections replaced (from -64 to -1)", r.maskedSections == 4 && r.maskedTop == 0,
                r.maskedSections + " sections, up to " + r.maskedTop);
        int airBelow = 0;
        int fakeBelow = 0;
        int other = 0;
        int total = 0;
        for (int y = -64; y < 0; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int id = XraySim.get(s, x, y, z);
                    total++;
                    if (id == air) {
                        airBelow++;
                    } else if (deepFakes.contains(id)) {
                        fakeBelow++;
                    } else if (id != deep) {
                        other++;
                    }
                }
            }
        }
        expect("below 0: no air (no void, the cave is gone)", airBelow == 0, airBelow + " air blocks");
        expect("below 0: only deepslate and fake ores \"deepslate_\"", other == 0, other + " other blocks");
        // the last layer (y -1) is smooth: 1/16 of the blocks without fakes
        double ratio = fakeBelow / (double) total;
        expect("fake ores ~6% (minus the smooth layer)", Math.abs(ratio - 0.06 * 15 / 16) < 0.01,
                String.format("%.1f%%", ratio * 100));
        int topLayerOther = 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (XraySim.get(s, x, -1, z) != deep) {
                    topLayerOther++;
                }
            }
        }
        expect("the top layer of the fake rock (y -1) is smooth deepslate", topLayerOther == 0,
                topLayerOther + " other blocks");
        expect("fake sections marked in the bits (0..3)", r.maskedBits == 0b1111L
                && DepthMask.isMasked(r.maskedBits, -64, -1) && DepthMask.isMasked(r.maskedBits, -64, -64)
                && !DepthMask.isMasked(r.maskedBits, -64, 0), Long.toBinaryString(r.maskedBits));
        expect("the real buried ore is gone (or is an equal fake)",
                XraySim.get(s, 5, -20, 5) != deepDiamond || fakes.contains(deepDiamond), null);
        expect("above 0 nothing changes (diamond at 20)", XraySim.get(s, 3, 20, 3) == diamond, null);
        expect("above 0 nothing changes (air bubble at 10)", XraySim.get(s, 9, 10, 9) == air, null);
        expect("above 0 nothing changes (stone at 5)", XraySim.get(s, 0, 5, 0) == stone, null);
        expect("data of the chest below 0 removed, the one above stays",
                r.removedTiles.contains(deepChest) && !r.removedTiles.contains(highChest), r.removedTiles.size());
        expect("fast (" + String.format("%.2f", ms) + " ms for the chunk)", ms < 50, null);

        // same position -> same result (cannot be told apart by comparing two sends)
        BaseChunk[] again = XraySim.solidChunk();
        DepthMask.apply(again, -64, 3, -2, 0, null, table, st, palette);
        boolean same = true;
        for (int y = -64; y < 0 && same; y++) {
            for (int z = 0; z < 16 && same; z++) {
                for (int x = 0; x < 16 && same; x++) {
                    same = XraySim.get(again, x, y, z) == XraySim.get(s, x, y, z);
                }
            }
        }
        expect("same chunk, same filling (deterministic)", same, null);

        // encoding and decoding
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
        expect("replaced sections: encoding and decoding identical", roundTrip, null);

        // no floor: nothing changes
        BaseChunk[] untouched = XraySim.solidChunk();
        XraySim.set(untouched, 2, -40, 2, air);
        DepthMask.Result none = DepthMask.apply(untouched, -64, 0, 0, DepthMask.NONE, null, table, st, palette);
        expect("without a floor nothing is touched", none.maskedSections == 0
                && XraySim.get(untouched, 2, -40, 2) == air, null);

        // someone in the deepslate at -30: floor -64 = bottom of the world, nothing to hide
        BaseChunk[] bottom = XraySim.solidChunk();
        DepthMask.Result deepPlayer = DepthMask.apply(bottom, -64, 0, 0, DepthMask.floorFor(-30, 0, 24), null, table,
                st, palette);
        expect("player at -30: nothing to hide above the bottom", deepPlayer.maskedSections == 0, null);
        // at -10: floor -48 -> only the lowest section
        DepthMask.Result mid = DepthMask.apply(XraySim.solidChunk(), -64, 0, 0, DepthMask.floorFor(-10, 0, 24), null,
                table, st, palette);
        expect("player at -10: only the section from -64 to -49 hidden", mid.maskedSections == 1 && mid.maskedTop == -48,
                mid.maskedSections + " sections");

        // void / skyblock world: empty sections stay empty (no fake floor)
        BaseChunk[] voidish = XraySim.solidChunk();
        voidish[1] = new Chunk_v1_18();
        voidish[1].set(0, 0, 0, 0);
        DepthMask.Result v = DepthMask.apply(voidish, -64, 0, 0, 0, null, table, st, palette);
        expect("empty section (all air) stays empty", voidish[1].isEmpty() && v.maskedSections == 3
                && (v.maskedBits & 0b10L) == 0, v.maskedSections + " sections, bits " + Long.toBinaryString(v.maskedBits));
        BaseChunk[] allAir = new BaseChunk[24];
        for (int i = 0; i < 24; i++) {
            allAir[i] = new Chunk_v1_18();
            allAir[i].set(0, 0, 0, 0);
        }
        DepthMask.Result va = DepthMask.apply(allAir, -64, 0, 0, 0, null, table, st, palette);
        expect("all-air chunk: nothing to replace", va.maskedSections == 0 && va.maskedTop == DepthMask.NONE, null);

        // floor below the bottom of the world: nothing
        expect("floor below the bottom: nothing", DepthMask.apply(XraySim.solidChunk(), -64, 0, 0, -80, null, table,
                st, palette).maskedSections == 0, null);

        // an ore right above the floor, touching a cave below:
        // for the client there is rock below, so it must stay hidden
        ChunkObfuscator.Settings plain = new ChunkObfuscator.Settings();
        plain.fake = false;
        plain.maxY = 64;
        plain.salt = 5L;
        BaseChunk[] edge1 = XraySim.solidChunk();
        XraySim.set(edge1, 6, -1, 6, air);          // cave just below 0
        XraySim.set(edge1, 6, 0, 6, diamond);       // diamond touching it from above
        BaseChunk[] edge2 = XraySim.solidChunk();
        XraySim.set(edge2, 6, -1, 6, air);
        XraySim.set(edge2, 6, 0, 6, diamond);
        ChunkObfuscator.Result without = ChunkObfuscator.process(edge1, -64, 0, 0, null, table,
                (x, y, z) -> ChunkObfuscator.COVERING, plain);
        ChunkObfuscator.Result with = ChunkObfuscator.process(edge2, -64, 0, 0, null, table,
                (x, y, z) -> ChunkObfuscator.COVERING, plain, 0);
        expect("without a floor the diamond on the cave is visible", without.hidden == 0
                && XraySim.get(edge1, 6, 0, 6) == diamond, without.hidden);
        expect("with the floor at 0 the diamond on the erased cave stays hidden", with.hidden == 1
                && XraySim.get(edge2, 6, 0, 6) != diamond, with.hidden);
        expect("the sections below the floor are not touched by process (DepthMask handles them)",
                XraySim.get(edge2, 6, -1, 6) == air, null);
        boolean sameEdges = java.util.Arrays.equals(without.edges, with.edges);
        expect("the shared edges stay the real ones", sameEdges, null);

        System.out.println(failures == 0 ? "DEPTH: ALL TESTS PASSED" : "DEPTH: " + failures + " ERRORS");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
