package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.packet.ResourcePackCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlaceInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.staff.test.StrafeMotion;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Targeted tests of the checks that are not movement checks. */
public final class Units {

    private static final List<String> flags = new ArrayList<>();
    private static int failures;
    /** The rows within their known limit (LIMIT), counted apart from the failures. */
    private static int limits;

    private static PlayerData fresh() {
        flags.clear();
        Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
        PlayerData data = new PlayerData(new UUID(7L, 7L), "unit");
        data.setEntityId(10);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrBlockRange = 4.5;
        c.elytraWorn = true;
        return data;
    }

    private static void expect(String name, String check, boolean shouldFlag) {
        boolean flagged = flags.stream().anyMatch(f -> f.startsWith(check + ":"));
        boolean ok = flagged == shouldFlag;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-62s %s%n", ok ? "OK" : "ERROR", name,
                flagged ? flags.toString() : "(no flag)");
    }

    /** Placement: feet at (px, py, pz), click on the face (fx,fy,fz) of the block (bx,by,bz). */
    private static PlaceInfo place(double px, double py, double pz, int bx, int by, int bz,
                                   int fx, int fy, int fz, double[] cursor, float yaw) {
        double angle = 30.0;
        return new PlaceInfo(angle, false, false, false, true, false).withGeometry(px, py, pz,
                new double[]{1.62, 1.27, 0.4}, new double[]{bx, by, bz, bx + 1, by + 1, bz + 1},
                fx, fy, fz, cursor, false, 4.5, 0.0, 0.0, yaw, false);
    }

    private static long derpClock;

    /** 0.12: a session of rotations: the first one only serves as a reference. */
    private static void derpStart(PlayerData d) {
        derpClock = 10_000_000L;
        Clock.set(derpClock);
        d.onTickEnd();
        d.handleRotation(new Vec2f(0f, 0f));
    }

    /** A rotation {@code afterMs} after the previous one. */
    private static void derpRot(PlayerData d, float yaw, float pitch, long afterMs) {
        derpClock += afterMs;
        Clock.set(derpClock);
        d.handleRotation(new Vec2f(yaw, pitch));
        d.onTickEnd();
    }

    private static void expect2(String name, boolean ok) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-62s%n", ok ? "OK" : "ERROR", name);
    }

    /**
     * A known limit: the rule wants 0 cases out of {@code of}. Up to {@code bound}, the count measured on the
     * factory settings, the row is a LIMIT: printed with its numbers, not a failure. Above it, an ERROR.
     */
    private static void knownLimit(String name, int count, int of, int bound) {
        if (count > bound) {
            failures++;
        } else if (count > 0) {
            limits++;
        }
        System.out.printf("%-6s %-62s %d of %d (known limit: up to %d)%n",
                count == 0 ? "OK" : count <= bound ? "LIMIT" : "ERROR", name, count, of, bound);
    }

    private static PlaceInfo lastPlace;

    /** Face normals in packet order: down, up, north, south, west, east. */
    private static final int[][] FACES = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    /**
     * 0.12: a click with the exact packet point against a full cube
     * (packet on Netty, then the event on the main thread).
     */
    private static PlaceInfo clickCube(PlayerData d, double px, double py, double pz, int bx, int by, int bz,
                                       int face, float cx, float cy, float cz) {
        int[] n = FACES[face];
        PlaceInfo info = place(px, py, pz, bx, by, bz, n[0], n[1], n[2], new double[]{cx, cy, cz}, 0f)
                .withFullCube(true);
        d.getScaffoldCheck().onPlacementPacket(face, cx, cy, cz, bx, by, bz, 0);
        d.getScaffoldCheck().stamp(info, bx, by, bz);
        lastPlace = info;
        return info;
    }

    /** The point where the vanilla ray (eye, yaw, pitch) pierces the UP face of the block. */
    private static float[] rayOnTop(double ox, double oy, double oz, float yaw, float pitch, int bx, int by, int bz) {
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        double dx = -Math.sin(yr) * Math.cos(pr);
        double dy = -Math.sin(pr);
        double dz = Math.cos(yr) * Math.cos(pr);
        double t = (by + 1.0 - oy) / dy;
        return new float[]{(float) (ox + t * dx - bx), 1.0f, (float) (oz + t * dz - bz)};
    }

    /** 0.12: scaffold M, N, Q, R (exact clicked point and the tick's rotation). */
    private static void scaffoldCursorAndStrictAim() {
        // M: Raven sends the block CENTER (0.5, 0.5, 0.5) when clicking the up face
        PlayerData d = fresh();
        for (int i = 0; i < 5; i++) {
            d.handleBlockPlace(clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, 0.5f, 0.5f, 0.5f));
        }
        expect("scaffold M: point at the block center, not on the face", "scaffold", true);

        d = fresh();
        for (int i = 0; i < 12; i++) {
            d.handleBlockPlace(clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, 0.31f + i * 0.03f, 1.0f, 0.77f - i * 0.02f));
        }
        expect("scaffold M/N: vanilla points on the face plane (legit)", "scaffold", false);

        // N: Wurst and Meteor always click the exact center of the face
        d = fresh();
        for (int i = 0; i < 8; i++) {
            d.handleBlockPlace(clickCube(d, 1.25, 64, 0.5, 0, 63, 0, 5, 1.0f, 0.5f, 0.5f));
        }
        expect("scaffold N: exact face center 8 times in a row", "scaffold", true);

        d = fresh();
        for (int i = 0; i < 8; i++) {
            // only one exact center by chance, the others not
            float y = i == 3 ? 0.5f : 0.5f + 0.013f * (i + 1);
            d.handleBlockPlace(clickCube(d, 1.25, 64, 0.5, 0, 63, 0, 5, 1.0f, y, 0.5f));
        }
        expect("scaffold N: one isolated exact center (legit)", "scaffold", false);

        // N legit: pillar from a block center (minigame spawn) looking straight
        // down: the vanilla ray pierces the up face at exactly (0.5, 0.5) every time
        d = fresh();
        for (int i = 0; i < 10; i++) {
            d.handleBlockPlace(clickCube(d, 0.5, 64.2 + i, 0.5, 0, 63 + i, 0, 1, 0.5f, 1.0f, 0.5f));
        }
        expect("scaffold N: pillar from a block center at pitch 90 (legit)", "scaffold", false);

        // A legit: flick toward the block and click in the same tick (telly bridge). The
        // server at the event still has the previous rotation (120 degrees from the face)
        d = fresh();
        d.onTickEnd();
        d.handleRotation(new Vec2f(0f, -30f));
        for (int i = 0; i < 8; i++) {
            d.handleRotation(new Vec2f(0f, -30f - i * 0.1f));             // was looking up
            float[] c = rayOnTop(0.5, 65.62, 0.5, 5f, 80f, 0, 63, 0);
            PlaceInfo flick = new PlaceInfo(120.0, false, false, false, true, false).withGeometry(
                    0.5, 64, 0.5, new double[]{1.62, 1.27, 0.4}, new double[]{0, 63, 0, 1, 64, 1},
                    0, 1, 0, new double[]{c[0], c[1], c[2]}, false, 4.5, 0.0, 0.0, 0f, false).withFullCube(true);
            d.getScaffoldCheck().onPlacementPacket(1, c[0], c[1], c[2], 0, 63, 0, 0);
            d.getScaffoldCheck().stamp(flick, 0, 63, 0);
            d.handleBlockPlace(flick);
            d.handleRotation(new Vec2f(5f, 80f));                        // the click round
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(flick);
        }
        expect("scaffold A: flick and click in the same tick (telly, legit)", "scaffold", false);

        d = fresh();
        d.setClientProtocol(210); // 1.10: point in sixteenths, 8/16 = 0.5 is normal
        for (int i = 0; i < 8; i++) {
            d.handleBlockPlace(clickCube(d, 1.25, 64, 0.5, 0, 63, 0, 5, 1.0f, 0.5f, 0.5f));
        }
        expect("scaffold N: client 1.10 (sixteenths) excluded", "scaffold", false);

        // Q: Wurst sends a fake rotation toward the block BEFORE the click
        // and in the tick's movement the real rotation (looking forward)
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 8; i++) {
            d.handleRotation(new Vec2f(10f, 80f + i * 0.1f));        // fake, toward the block
            float[] c = rayOnTop(0.5, 65.62, 0.5, 10f, 80f + i * 0.1f, 0, 63, 0);
            clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, c[0], c[1], c[2]);
            d.handleBlockPlace(lastPlace);
            d.handleRotation(new Vec2f(10f + i * 0.2f, 5f));         // real, forward
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold Q: the tick's real rotation does not look at the block (Wurst)", "scaffold", true);

        // Q/R legit: vanilla aims with the movement's rotation after the click
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 10; i++) {
            float yaw = 10f + i * 1.3f;
            float pitch = 78f + i * 0.4f;
            float[] c = rayOnTop(0.5, 65.62, 0.5, yaw, pitch, 0, 63, 0);
            clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, c[0], c[1], c[2]);
            d.handleBlockPlace(lastPlace);
            d.handleRotation(new Vec2f(yaw, pitch));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold Q/R: aim and point of the click tick (legit)", "scaffold", false);

        // Q legit: no rotation in the click tick (it did not change): the last one applies
        d = fresh();
        d.onTickEnd();
        d.handleRotation(new Vec2f(14f, 80f)); // the first one only serves as a reference
        d.handleRotation(new Vec2f(15f, 81f));
        d.onTickEnd();
        for (int i = 0; i < 10; i++) {
            float[] c = rayOnTop(0.5, 65.62, 0.5, 15f, 81f, 0, 63, 0);
            clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, c[0], c[1], c[2]);
            d.handleBlockPlace(lastPlace);
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold Q: rotation unchanged, the last one received applies (legit)", "scaffold", false);

        // R: looks at the block but declares the face center (point from a different aim)
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 14; i++) {
            float yaw = -35f + i * 0.5f;
            clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, 0.5f + 0.01f * i, 1.0f, 0.5f);
            d.handleBlockPlace(lastPlace);
            d.handleRotation(new Vec2f(yaw, 70f));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold R: declared point far from the tick's ray", "scaffold", true);

        // R legit at a grazing view (0.12 review): eyes 0.012 above the up face,
        // block at 3 meters, point computed with the CLIENT's ray (sine table,
        // float). Measured along the face the error reached ~0.07 and R flagged
        d = fresh();
        d.onTickEnd();
        d.handleRotation(new Vec2f(-90f, 0f)); // the first one only serves as a reference
        for (int i = 0; i < 14; i++) {
            float yaw = -90f + (i - 7) * 0.9f;
            float pitch = (float) Math.toDegrees(Math.atan2(0.012, 3.0)) + i * 0.002f;
            double ex = 0.5;
            double ey = 64.012;
            double ez = 0.5;
            double[] v = ScaffoldSim.view(yaw, pitch);
            double t = (64.0 - ey) / v[1];
            float cx = (float) (ex + t * v[0] - 3);
            float cz = (float) (ez + t * v[2] - 0);
            if (cx < 0f || cx > 1f || cz < 0f || cz > 1f) {
                continue;
            }
            clickCube(d, ex, ey - 1.27, ez, 3, 63, 0, 1, cx, 1.0f, cz);
            d.handleBlockPlace(lastPlace);
            d.handleRotation(new Vec2f(yaw, pitch));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold R: grazing view, ray with the sine table (legit)", "scaffold", false);

        // Q/R only with the real tick end: a 1.20 client (via ViaBackwards) does not
        d = fresh();
        d.setClientProtocol(763);
        for (int i = 0; i < 6; i++) {
            d.handleRotation(new Vec2f(10f, 80f + i * 0.1f));
            float[] c = rayOnTop(0.5, 65.62, 0.5, 10f, 80f + i * 0.1f, 0, 63, 0);
            clickCube(d, 0.5, 64, 0.5, 0, 63, 0, 1, c[0], c[1], c[2]);
            d.handleBlockPlace(lastPlace);
            d.handleRotation(new Vec2f(10f + i * 0.2f, 60f));
            d.getScaffoldCheck().checkRotation(lastPlace, true);
        }
        expect("scaffold Q: client 1.20 without tick end, only loose B (legit)", "scaffold", false);
    }

    /** One tick of packets for the scaffold order. */
    private interface Tick {
        dev.prisma.ac.data.TickTape.UseStamp run(dev.prisma.ac.data.TickTape tape, int i);
    }

    /** One tick of a 1.21.4+ silent swap: weapon, hit, the previous slot back (signal C of autoweapon). */
    private static void silentSwap(PlayerData d, int target) {
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 2));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, target));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 0));
        d.onTickEnd();
    }

    /** Loads a check configuration into the shared settings (as the plugin does), {@code ""} = back to the defaults. */
    private static void checkConfig(String yaml) {
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            dev.prisma.ac.Settings s = (dev.prisma.ac.Settings) f.get(null);
            org.bukkit.configuration.file.YamlConfiguration config = new org.bukkit.configuration.file.YamlConfiguration();
            config.loadFromString(yaml);
            s.load(new dev.prisma.ac.compat.BukkitConfigView(config));
        } catch (ReflectiveOperationException | org.bukkit.configuration.InvalidConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * autoweapon C: since 1.21.4 the keys 1-9 come before the clicks and the slot is sent before the attack,
     * so a slot change after a hit in the same tick does not exist on a native client.
     */
    private static void autoWeaponOrder() {
        PlayerData d = modernClient();
        silentSwap(d, 11);
        silentSwap(d, 11);
        expect("autoweapon C: weapon, hit and previous slot in the same tick (2 ticks)", "autoweapon", true);

        d = modernClient();
        silentSwap(d, 11);
        expect("autoweapon C: a single silent swap (flags from the second)", "autoweapon", false);

        d = modernClient();
        for (int t = 0; t < 40; t++) {
            // vanilla: the key 1-9 first, then the hit; back to the sword in the NEXT tick
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, t % 2 == 0 ? 2 : 0));
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 11));
            d.onTickEnd();
        }
        expect("autoweapon C: slot change before the hit, 40 ticks (legit)", "autoweapon", false);

        d = modernClient();
        for (int t = 0; t < 10; t++) {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 11));
            d.onTickEnd();
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, t % 2 == 0 ? 2 : 0));
            d.onTickEnd();
        }
        expect("autoweapon C: hit, tick end, slot change in the next tick (legit)", "autoweapon", false);

        d = modernClient();
        d.setClientProtocol(768); // 1.21.3: before 1.21.4 the order is not judged
        for (int t = 0; t < 4; t++) {
            silentSwap(d, 11);
        }
        expect("autoweapon C: silent swap on client 1.21.3 (not judged)", "autoweapon", false);

        checkConfig("checks:\n  autoweapon:\n    tickOrder: 0\n");
        d = modernClient();
        for (int t = 0; t < 4; t++) {
            silentSwap(d, 11);
        }
        expect("autoweapon C: tickOrder 0 (ViaVersion on the proxy, not judged)", "autoweapon", false);
        checkConfig("");

        d = modernClient();
        d.getAutoCrystalCheck().onCrystalSpawn(55, 0.5, 64, 2.5);
        for (int t = 0; t < 4; t++) {
            silentSwap(d, 55);
        }
        expect("autoweapon C: hit on a crystal (judged by autocrystal B)", "autoweapon", false);
    }

    /** 1.21.11 client with the tick end and slot 0 already known. */
    private static PlayerData modernClient() {
        PlayerData d = fresh();
        d.setClientProtocol(774);
        d.getTickTape().onSlotChange(0);
        d.onTickEnd();
        return d;
    }

    /**
     * n placements, one tick each: the event (with the reward for clean
     * placements) and then the judgment once the tick is closed, as the server does.
     */
    private static void placeTicks(PlayerData d, int n, Tick tick) {
        placeTicks(d, n, tick, true);
    }

    private static void placeTicks(PlayerData d, int n, Tick tick, boolean blockItem) {
        for (int i = 0; i < n; i++) {
            dev.prisma.ac.data.TickTape.UseStamp s = tick.run(d.getTickTape(), i);
            // feet above the clicked block (the bridge advances with the player)
            PlaceInfo info = place(i + 0.5, 64, 0.5, i, 63, 0, 0, 1, 0, null, 0f).withTape(s, false)
                    .withBlockItem(blockItem);
            d.handleBlockPlace(info);
            d.onTickEnd();
            d.getScaffoldCheck().judgeOrder(info, false);
        }
    }

    private static dev.prisma.ac.data.TickTape.UseStamp click(dev.prisma.ac.data.TickTape tape, int i) {
        return tape.onUseItemOn(i, 63, 0, 1, 0.37f, 1.0f, 0.61f, Boolean.FALSE,
                dev.prisma.ac.data.TickTape.MAIN_HAND, 100 + i);
    }

    /** 0.12: scaffold J, K, L, O, P (order of the packets in the tick, TickTape). */
    private static void scaffoldPacketOrder() {
        final int main = dev.prisma.ac.data.TickTape.MAIN_HAND;

        // vanilla: [slot] click, swing, movement, tick end
        PlayerData d = modernClient();
        placeTicks(d, 30, (tape, i) -> {
            if (i % 5 == 0) {
                tape.onSlotChange(i % 2 == 0 ? 1 : 0); // scroll wheel between two ticks
            }
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onSwing(main);
            tape.onMove();
            return s;
        });
        expect("scaffold J-P: vanilla bridge (click, swing, movement)", "scaffold", false);

        // vanilla: teleport (confirm + PosRot) before the click in the same tick
        d = modernClient();
        placeTicks(d, 12, (tape, i) -> {
            tape.onTeleportConfirm();
            tape.onMove();
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onSwing(main);
            tape.onMove();
            return s;
        });
        expect("scaffold J/P: teleport answer before the click (legit)", "scaffold", false);

        // Meteor (rotate + autoSwitch): fake movement, slot, click, swing, previous slot
        d = modernClient();
        placeTicks(d, 4, (tape, i) -> {
            tape.onMove();
            tape.onSlotChange(4);
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onSwing(main);
            tape.onSlotChange(0);
            return s;
        });
        expect("scaffold J+L: Meteor, places after the movement and restores the slot", "scaffold", true);

        // Wurst: fake Rot, click, use in air, swing, real movement
        d = modernClient();
        placeTicks(d, 4, (tape, i) -> {
            tape.onMove();
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onUseItem(main);
            tape.onSwing(main);
            tape.onMove();
            return s;
        });
        expect("scaffold J+K+P: Wurst, extra rotation and use after the click", "scaffold", true);

        // LiquidBounce "hide both": correct order but no swing (weight 1.5 minus
        // the reward of 1 for each placement: it takes a real bridge, not three blocks)
        d = modernClient();
        placeTicks(d, 25, (tape, i) -> {
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onMove();
            return s;
        });
        expect("scaffold O: 25 placements without swing", "scaffold", true);

        // custom blocks (Oraxen): paper in hand, the plugin fires the BlockPlaceEvent;
        // the client predicted a "pass": use in air and no swing are vanilla
        d = modernClient();
        placeTicks(d, 30, (tape, i) -> {
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onUseItem(main);
            tape.onMove();
            return s;
        }, false);
        expect("scaffold K/O: custom block with a non-block item (legit)", "scaffold", false);

        // 1.20 client via ViaBackwards: no real tick boundaries, no judgment
        d = fresh();
        d.setClientProtocol(763);
        d.onTickEnd();
        placeTicks(d, 8, (tape, i) -> {
            tape.onMove();
            dev.prisma.ac.data.TickTape.UseStamp s = click(tape, i);
            tape.onUseItem(main);
            return s;
        });
        expect("scaffold J-P: client 1.20 (made-up tick end) not judged", "scaffold", false);
    }

    /** Packet (Netty) and then event (main thread), as in the server. */
    private static void placeWithStamp(PlayerData d, PlaceInfo info, int bx, int by, int bz) {
        d.getScaffoldCheck().onPlacementPacket(1, 0.5f, 1f, 0.5f, bx, by, bz);
        d.getScaffoldCheck().stamp(info, bx, by, bz);
        lastPlace = info;
    }

    public static void main(String[] args) {
        PeStub.install();
        Clock.set(1_000_000L);

        // ---------------- SCAFFOLD ----------------
        PlayerData d = fresh();
        // standing on block (0,63,0), places on the EAST side of the block below: face visible? no,
        // the eyes are above the block (y 64+1.62 > 64): the UP face is visible, EAST too
        // (eyes at x=0.5 < 1: the EAST face (x=1) is seen only from x>1 -> hidden)
        for (int i = 0; i < 4; i++) {
            d.handleBlockPlace(place(0.5, 64, 0.5, 0, 63, 0, 1, 0, 0, new double[]{1.0, 0.5, 0.5}, 0f));
        }
        expect("scaffold C: EAST face clicked from the west (hidden)", "scaffold", true);

        d = fresh();
        for (int i = 0; i < 6; i++) {
            // classic bridge: feet on the edge (x=1.2), click on the EAST face of the block below-behind
            d.handleBlockPlace(place(1.25, 64, 0.5, 0, 63, 0, 1, 0, 0, new double[]{1.0, 0.7, 0.5}, 90f));
        }
        expect("scaffold: legit backward bridge (EAST face seen from the east)", "scaffold", false);

        d = fresh();
        for (int i = 0; i < 4; i++) {
            d.handleBlockPlace(place(0.5, 64, 0.5, 0, 63, 6, 0, 1, 0, new double[]{0.5, 1.0, 0.5}, 0f));
        }
        expect("scaffold D: block at 5.5 blocks (reach 4.5)", "scaffold", true);

        d = fresh();
        for (int i = 0; i < 4; i++) {
            d.handleBlockPlace(place(0.5, 64, 0.5, 0, 63, 1, 0, 1, 0, new double[]{0.5, 1.7, 0.5}, 0f));
        }
        expect("scaffold E: cursor y=1.7 outside the block", "scaffold", true);

        d = fresh();
        d.onTickEnd();
        // rotation: looks up (pitch -60) but places under the feet
        for (int i = 0; i < 6; i++) {
            d.handleRotation(new Vec2f(i * 0.15f, -60f));
            placeWithStamp(d, place(0.5, 64, 0.5, 0, 63, 0, 0, 1, 0, null, 0f), 0, 63, 0);
            d.handleRotation(new Vec2f(i * 0.15f + 0.15f, -60f));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold B: places under the feet looking up", "scaffold", true);

        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 6; i++) {
            d.handleRotation(new Vec2f(0f, 80f));
            placeWithStamp(d, place(0.5, 64, 0.5, 0, 63, 0, 0, 1, 0, null, 0f), 0, 63, 0);
            d.handleRotation(new Vec2f(0.15f, 82f));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold B: places under the feet looking down (legit)", "scaffold", false);

        d = fresh();
        d.onTickEnd();
        // was looking up long before, then turns down IN the click tick:
        // the click's rotation arrives AFTER the placement packet (legit)
        d.handleRotation(new Vec2f(0f, -60f));
        d.handleRotation(new Vec2f(0f, -40f));
        d.handleRotation(new Vec2f(0f, -20f));
        for (int i = 0; i < 6; i++) {
            placeWithStamp(d, place(0.5, 64, 0.5, 0, 63, 0, 0, 1, 0, null, 0f), 0, 63, 0);
            d.handleRotation(new Vec2f(0f, 80f + i * 0.15f));
            d.onTickEnd();
            d.getScaffoldCheck().checkRotation(lastPlace);
            d.handleRotation(new Vec2f(0f, -60f));
            d.handleRotation(new Vec2f(0f, -40f));
            d.handleRotation(new Vec2f(0f, -20f));
            d.onTickEnd();
        }
        expect("scaffold B: turns toward the block in the click tick (legit)", "scaffold", false);

        d = fresh();
        d.onTickEnd();
        // click tick not closed yet: not judged
        d.handleRotation(new Vec2f(0f, -60f));
        for (int i = 0; i < 8; i++) {
            placeWithStamp(d, place(0.5, 64, 0.5, 0, 63, 0, 0, 1, 0, null, 0f), 0, 63, 0);
            d.getScaffoldCheck().checkRotation(lastPlace);
        }
        expect("scaffold B: click rotation still in transit (not judged)", "scaffold", false);

        // ---------------- SCAFFOLD I ----------------
        d = fresh();
        for (int i = 0; i < 16; i++) {
            d.handleRotation(new Vec2f(0f, 80f));
            d.handleRotation(new Vec2f(180f, 80f));
            d.handleBlockPlace(place(1.25, 64, 0.5, 0, 63, 0, 1, 0, 0, new double[]{1.0, 0.7, 0.5}, 90f));
        }
        expect("scaffold I: same 180 degree snap at every block (script)", "scaffold", true);
        d = fresh();
        d.handleRotation(new Vec2f(0f, 80f));
        d.handleRotation(new Vec2f(20f, 80f));
        for (int i = 0; i < 12; i++) {
            // standing still, places several blocks without turning: no new rotation
            d.handleBlockPlace(place(1.25, 64, 0.5, 0, 63, 0, 1, 0, 0, new double[]{1.0, 0.7, 0.5}, 90f));
        }
        expect("scaffold I: places while standing without turning (legit)", "scaffold", false);

        d = fresh();
        d.onTickEnd();
        for (int t = 0; t < 8; t++) {
            d.getScaffoldCheck().onPlacementPacket(1, 0.5f, 1f, 0.5f, t * 2, 63, 0);
            d.getScaffoldCheck().onPlacementPacket(1, 0.5f, 1f, 0.5f, t * 2 + 1, 63, 0);
            d.onTickEnd();
        }
        expect("scaffold F: 2 different blocks per tick, for 8 ticks", "scaffold", true);

        d = fresh();
        for (int i = 0; i < 10; i++) {
            d.getScaffoldCheck().onPlacementPacket(1, 0.5f, 1f, 0.5f, i, 63, 0);
            // double click in the same tick: identical packet (legit)
            d.getScaffoldCheck().onPlacementPacket(1, 0.5f, 1f, 0.5f, i, 63, 0);
            d.onTickEnd();
        }
        expect("scaffold F: one block per tick + identical double click (legit)", "scaffold", false);

        scaffoldCursorAndStrictAim();
        scaffoldPacketOrder();
        autoWeaponOrder();

        // ---------------- BADPACKETS ----------------
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 10));
        expect("badpackets: attack on itself", "badpackets", true);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 11));
        expect("badpackets: attack on another player (legit)", "badpackets", false);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 9));
        expect("badpackets: nonexistent slot 9", "badpackets", true);
        d = fresh();
        d.getBadPacketsCheck().onInvalidFace(6);
        expect("badpackets: nonexistent face 6", "badpackets", true);
        d = fresh();
        Clock.set(1_500_000L);
        d.handleMovement(64, 0, 0, true);
        d.handleMovement(64, 100, 0, true);
        expect("badpackets: a single 100-block jump (plugin teleport)", "badpackets", false);
        d = fresh();
        d.handleMovement(64, 0, 0, true);
        d.handleMovement(64, 100, 0, true);
        Clock.set(1_503_000L);
        d.handleMovement(64, 200, 0, true);
        expect("badpackets: two 100-block jumps in 3 s", "badpackets", true);
        d = fresh();
        Clock.set(1_600_000L);
        d.setTransactionPing(800);
        d.handleMovement(64, 0, 0, true);
        d.setLastTeleport(Clock.millis());
        d.onTeleportSent(42);
        Clock.set(1_601_200L);
        d.onTeleportConfirm(42);
        d.handleMovement(64, 300, 0, true);
        Clock.set(1_602_000L);
        d.handleMovement(64, 500, 0, true);
        expect("badpackets: teleports with ping 800 (legit)", "badpackets", false);
        d = fresh();
        Clock.set(1_700_000L);
        // invented teleport confirmations: they must not turn off the checks
        d.handleMovement(64, 0, 0, true);
        for (int i = 0; i < 3; i++) {
            Clock.set(1_700_000L + i * 3000L);
            d.onTeleportConfirm(999 + i);
            d.handleMovement(64, 100 * (i + 1), 0, true);
        }
        expect("badpackets: 100-block jumps with fake confirmations", "badpackets", true);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        d.onRespawnPacket();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        expect("badpackets: sprint after the respawn (legit)", "badpackets", false);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        expect("badpackets: repeated sprint without respawn", "badpackets", true);

        // 0.12: slot changed by the server, jumpBoost per action, flight and
        // spectator with ping, item actions, out-of-order PONG
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        d.getBadPacketsCheck().onServerSlot();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        expect("badpackets: slot sent again after a server change (legit)", "badpackets", false);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        d.onRespawnPacket();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        expect("badpackets: slot after the respawn (legit)", "badpackets", false);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, 3));
        expect("badpackets: duplicate slot", "badpackets", true);

        d = fresh();
        d.getBadPacketsCheck().onEntityAction(false, 0);
        d.getBadPacketsCheck().onEntityAction(true, 0);
        d.getBadPacketsCheck().onEntityAction(true, 100);
        expect("badpackets: horse jump 0..100 and actions at 0 (legit)", "badpackets", false);
        d = fresh();
        d.getBadPacketsCheck().onEntityAction(false, 50);
        expect("badpackets: jumpBoost 50 in the sprint start", "badpackets", true);
        d = fresh();
        d.getBadPacketsCheck().onEntityAction(true, 101);
        expect("badpackets: horse jump 101", "badpackets", true);

        d = fresh();
        Clock.set(1_800_000L);
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ABILITIES_FLIGHT, 1));
        expect("badpackets: flight declared without ever having it", "badpackets", true);
        d = fresh();
        d.setTransactionPing(150);
        d.markCouldFly(Clock.millis() - 300L);
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ABILITIES_FLIGHT, 1));
        expect("badpackets: flight removed 300 ms ago, ping 150 (legit)", "badpackets", false);
        d = fresh();
        d.setTransactionPing(150);
        d.markCouldFly(Clock.millis() - 5000L);
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ABILITIES_FLIGHT, 1));
        expect("badpackets: flight removed 5 s ago", "badpackets", true);
        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ABILITIES_FLIGHT, 0));
        expect("badpackets: stops flying (legit)", "badpackets", false);

        d = fresh();
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPECTATE, 0));
        expect("badpackets: spectate without being a spectator", "badpackets", true);
        d = fresh();
        d.markSpectator(Clock.millis() - 300L);
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPECTATE, 0));
        expect("badpackets: spectate just after leaving spectator (legit)", "badpackets", false);

        d = fresh();
        d.getBadPacketsCheck().onItemAction("DROP_ITEM", 0, 0, 0, 0);
        d.getBadPacketsCheck().onItemAction("RELEASE_USE_ITEM", 0, 0, 0, 0);
        expect("badpackets: drop and release with block 0,0,0 (legit)", "badpackets", false);
        d = fresh();
        d.getBadPacketsCheck().onItemAction("SWAP_ITEM_WITH_OFFHAND", 12, 64, -3, 1);
        expect("badpackets: hand swap with a block inside", "badpackets", true);

        d = fresh();
        dev.prisma.ac.data.TransactionTracker pongTx = d.getTransactions();
        int pingA = pongTx.createForTest();
        pongTx.onPingSent(pingA);
        int pingB = pongTx.createForTest();
        pongTx.onPingSent(pingB);
        long seqA = pongTx.onPong(pingA);
        expect2("transactions: PONG in order", pongTx.outOfOrderAgainst() < 0);
        long seqB = pongTx.onPong(pingB);
        expect2("transactions: PONG in order (second)", pongTx.outOfOrderAgainst() < 0 && seqB > seqA);
        int pingC = pongTx.createForTest();
        pongTx.onPingSent(pingC);
        int pingD = pongTx.createForTest();
        pongTx.onPingSent(pingD);
        long seqD = pongTx.onPong(pingD);
        pongTx.onPong(pingC);
        expect2("transactions: out-of-order PONG recognized", pongTx.outOfOrderAgainst() == seqD);
        d = fresh();
        d.getBadPacketsCheck().onPongOutOfOrder(5, 6);
        expect("badpackets: a single out-of-order PONG (not enough)", "badpackets", false);
        d.getBadPacketsCheck().onPongOutOfOrder(7, 8);
        expect("badpackets: out-of-order PONG twice", "badpackets", true);

        // 0.12: sequence numbers and NoRotate
        d = fresh();
        d.getBadPacketsCheck().onSequence("uso", 1);
        d.getBadPacketsCheck().onSequence("piazzamento", 2);
        d.getBadPacketsCheck().onSequence("scavo", 3);
        d.getBadPacketsCheck().onSequence("scavo", 4);
        expect("badpackets: growing sequence (legit)", "badpackets", false);
        d = fresh();
        d.getBadPacketsCheck().onSequence("uso", 40);
        d.onRespawnPacket();
        d.getBadPacketsCheck().onSequence("uso", 41); // sent before the respawn
        d.getBadPacketsCheck().onSequence("uso", 1);  // new world: restarts from 1
        d.getBadPacketsCheck().onSequence("piazzamento", 2);
        expect("badpackets: sequence restarting after the respawn (legit)", "badpackets", false);
        d = fresh();
        d.getBadPacketsCheck().onSequence("piazzamento", 12);
        d.getBadPacketsCheck().onSequence("piazzamento", 0);
        expect("badpackets: one sequence at 0 (not enough)", "badpackets", false);
        d.getBadPacketsCheck().onSequence("piazzamento", 0);
        expect("badpackets: sequence at 0 twice (handmade packets)", "badpackets", true);

        d = fresh();
        d.getBadPacketsCheck().onTeleportSent(5, 90f, 10f, true);
        d.getBadPacketsCheck().onTeleportConfirm(5);
        d.getBadPacketsCheck().onFlying(true, 90f, 10f);
        d.getBadPacketsCheck().onTeleportSent(6, 450f, -30f, true);
        d.getBadPacketsCheck().onTeleportConfirm(6);
        d.getBadPacketsCheck().onFlying(true, 90f, -30f);
        d.getBadPacketsCheck().onFlying(true, 170f, 20f); // turns afterwards: does not count
        expect("badpackets: teleport rotation sent back (legit)", "badpackets", false);
        d = fresh();
        for (int id = 7; id < 9; id++) {
            d.getBadPacketsCheck().onTeleportSent(id, 0f, 0f, false); // relative rotation
            d.getBadPacketsCheck().onTeleportConfirm(id);
            d.getBadPacketsCheck().onFlying(true, 45f, 3f);
        }
        d.getBadPacketsCheck().onFlying(true, 12f, 4f); // no confirmation before
        expect("badpackets: relative rotation or no confirmation (not judged)", "badpackets", false);
        d = fresh();
        d.setInVehicle(true);
        for (int id = 9; id < 11; id++) {
            d.getBadPacketsCheck().onTeleportSent(id, 90f, 10f, true);
            d.getBadPacketsCheck().onTeleportConfirm(id);
            d.getBadPacketsCheck().onFlying(true, 12f, -4f);
        }
        expect("badpackets: passenger, the client keeps the rotation (legit)", "badpackets", false);
        d = fresh();
        d.getBadPacketsCheck().onTeleportSent(11, 90f, 10f, true);
        d.getBadPacketsCheck().onTeleportConfirm(11);
        d.getBadPacketsCheck().onFlying(true, 12.3f, -4f);
        expect("badpackets: NoRotate once (not enough)", "badpackets", false);
        d.getBadPacketsCheck().onTeleportSent(12, -90f, 0f, true);
        d.getBadPacketsCheck().onTeleportConfirm(12);
        d.getBadPacketsCheck().onFlying(true, 12.3f, -4f);
        expect("badpackets: NoRotate twice", "badpackets", true);

        // ---------------- TIMER B ----------------
        d = fresh();
        for (int t = 0; t < 10; t++) {
            d.countMovePacket();
            d.countMovePacket();
            d.onTickEnd();
        }
        expect("timer B: 2 positions per tick, continuously (blink)", "timer", true);
        d = fresh();
        for (int t = 0; t < 40; t++) {
            d.countMovePacket();
            if (t % 5 == 0) {
                d.countMovePacket();
                d.onUseItemPacket();
            }
            d.onTickEnd();
        }
        expect("timer B: duplicate before using an item (legit)", "timer", false);

        // ---------------- BREAKING ----------------
        d = fresh();
        long now = 2_000_000L;
        for (int b = 0; b < 12; b++) {
            Clock.set(now);
            d.getBreakCheck().onDig("START_DIGGING", b, 60, 0);
            d.getBreakCheck().sampleDamage(1.0 / 30.0); // 30 ticks = 1500 ms
            now += 700; // broken in 700 ms
            Clock.set(now);
            d.getBreakCheck().onDig("FINISHED_DIGGING", b, 60, 0);
            now += 300;
        }
        expect("breaking A: 1.5 s blocks broken in 0.7 s", "breaking", true);
        d = fresh();
        now = 3_000_000L;
        for (int b = 0; b < 12; b++) {
            Clock.set(now);
            d.getBreakCheck().onDig("START_DIGGING", b, 60, 0);
            d.getBreakCheck().sampleDamage(1.0 / 30.0);
            now += 1480 + (b % 3) * 40; // small network lead
            Clock.set(now);
            d.getBreakCheck().onDig("FINISHED_DIGGING", b, 60, 0);
            now += 300;
        }
        expect("breaking A: 1.5 s blocks broken in ~1.5 s (legit)", "breaking", false);
        d = fresh();
        d.onTickEnd();
        d.getBreakCheck().onSwing();
        d.getBreakCheck().onDig("START_DIGGING", 0, 60, 0);
        d.getBreakCheck().onDig("START_DIGGING", 1, 60, 0);
        d.getBreakCheck().onDig("START_DIGGING", 2, 60, 0);
        d.getBreakCheck().onDig("START_DIGGING", 3, 60, 0);
        expect("breaking C: 4 blocks in the same tick (nuker)", "breaking", true);
        d = fresh();
        for (int b = 0; b < 3; b++) {
            d.getBreakCheck().onDig("START_DIGGING", b, 60, 0);
            d.getBreakCheck().onBreak(b, 60, 0, 6.3, 4.5);
        }
        expect("breaking D: broken at 6.3 blocks", "breaking", true);
        d = fresh();
        d.getBreakCheck().onDig("START_DIGGING", 0, 60, 0);
        for (int b = 1; b < 10; b++) {
            // vein miner: the plugin breaks the nearby blocks, far from the eyes
            d.getBreakCheck().onBreak(b, 60, 0, 6.3, 4.5);
        }
        expect("breaking D: blocks broken by a plugin (vein miner, legit)", "breaking", false);

        // ---------------- INVENTORY ----------------
        d = fresh();
        MovementContext c = d.getContext();
        d.onTickEnd();
        c.inputKnown = true;
        c.inputForward = 1f;
        Clock.set(4_000_000L);
        d.getInventoryCheck().onInput(1f, 0f, false);
        // really moves
        d.handleMovement(64, 0, 0, true);
        d.handleMovement(64, 0.25, 0, true);
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            for (int t = 0; t < 4; t++) {
                d.onTickEnd();
            }
        }
        expect("inventory A: clicks for 20 ticks with the forward key pressed", "inventory", true);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        c.inputKnown = true;
        c.inputForward = 1f;
        d.getInventoryCheck().onInput(1f, 0f, false);
        d.handleMovement(64, 0, 0, true);
        d.handleMovement(64, 0.25, 0, true);
        for (int k = 0; k < 6; k++) {
            // opens the inventory while walking: one click before the keys are released,
            // then the keys are released and it clicks standing still
            c.inputForward = 1f;
            d.getInventoryCheck().onInput(1f, 0f, false);
            d.getInventoryCheck().onClick(0, "PICKUP", 10);
            c.inputForward = 0f;
            d.getInventoryCheck().onInput(0f, 0f, false);
            d.onTickEnd();
            for (int i = 0; i < 5; i++) {
                d.getInventoryCheck().onClick(0, "PICKUP", 11 + i);
                d.onTickEnd();
                d.onTickEnd();
            }
        }
        expect("inventory A: click right after opening while walking (legit)", "inventory", false);
        d = fresh();
        c = d.getContext();
        c.inputKnown = true;
        c.inputForward = 0f;
        d.onTickEnd();
        d.getInventoryCheck().onInput(0f, 0f, false);
        d.handleMovement(64, 0, 0, true);
        d.handleMovement(64, 0.25, 0, true);
        for (int i = 0; i < 5; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            d.onTickEnd();
            d.onTickEnd();
            d.onTickEnd();
        }
        expect("inventory A: click with momentum but no keys (legit)", "inventory", false);

        // C: stealer
        d = fresh();
        d.onTickEnd();
        for (int chest = 0; chest < 5; chest++) {
            d.getInventoryCheck().onServerOpen(5 + chest, 0);
            for (int i = 0; i < 27; i++) {
                d.getInventoryCheck().onClick(5 + chest, "QUICK_MOVE", i);
                d.onTickEnd();
            }
            d.getInventoryCheck().onServerClose();
            for (int t = 0; t < 20; t++) {
                d.onTickEnd();
            }
        }
        expect("inventory C: stealer, one shift-click per tick in 5 chests", "inventory", true);
        d = fresh();
        d.onTickEnd();
        java.util.Random rnd = new java.util.Random(3);
        for (int chest = 0; chest < 8; chest++) {
            d.getInventoryCheck().onServerOpen(5 + chest, 0);
            // shift + double click: all in the same tick
            for (int i = 0; i < 20; i++) {
                d.getInventoryCheck().onClick(5 + chest, "QUICK_MOVE", i);
            }
            d.onTickEnd();
            // then by hand: one every 2-4 ticks
            for (int i = 0; i < 27; i++) {
                d.getInventoryCheck().onClick(5 + chest, "QUICK_MOVE", i);
                int gap = 2 + rnd.nextInt(3);
                for (int t = 0; t < gap; t++) {
                    d.onTickEnd();
                }
            }
            d.getInventoryCheck().onServerClose();
        }
        expect("inventory C: shift-click by hand and shift+double click (legit)", "inventory", false);

        // ---------------- INVENTORY D: portal (PortalInventory) ----------------
        d = fresh();
        c = d.getContext();
        Clock.set(9_000_000L);
        d.onTickEnd();
        c.portalSince = Clock.millis() - 2_000L;
        for (int i = 0; i < 5; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            d.onTickEnd();
        }
        expect("inventory D: inventory clicks for 2 s inside a portal", "inventory", true);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        c.portalSince = Clock.millis() - 300L;
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            d.onTickEnd();
        }
        expect("inventory D: just entered the portal, 300 ms (legit)", "inventory", false);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        c.portalSince = 0L;
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            d.onTickEnd();
        }
        expect("inventory D: outside the portal (legit)", "inventory", false);
        d = fresh();
        d.setClientProtocol(47);
        c = d.getContext();
        d.onTickEnd();
        c.portalSince = Clock.millis() - 5_000L;
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(0, "PICKUP", 10 + i);
            d.onTickEnd();
        }
        expect("inventory D: client 1.8 inside a portal (screens stay open, legit)", "inventory", false);

        // ---------------- INVENTORY E: windows the server did not open (ExtraInventory) ----------------
        d = fresh();
        d.onTickEnd();
        d.getInventoryCheck().onServerOpen(5, 0);
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(7, "PICKUP", i);
            d.onTickEnd();
        }
        expect("inventory E: click in a window (7) never opened by the server", "inventory", true);
        d = fresh();
        d.onTickEnd();
        d.getInventoryCheck().onServerOpen(5, 0);
        for (int i = 0; i < 10; i++) {
            d.getInventoryCheck().onClick(5, "PICKUP", i);
            d.onTickEnd();
        }
        expect("inventory E: click in the window opened by the server (legit)", "inventory", false);
        d = fresh();
        d.onTickEnd();
        d.getInventoryCheck().onServerOpen(5, 0);
        d.getInventoryCheck().onServerClose(5);
        // the clicks already sent when the server closes still arrive, within two pings
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(5, "PICKUP", i);
        }
        expect("inventory E: clicks already in flight when the server closes (legit)", "inventory", false);
        d = fresh();
        d.onTickEnd();
        Clock.set(9_100_000L);
        d.getInventoryCheck().onServerOpen(5, 0);
        d.getInventoryCheck().onServerClose(5);
        Clock.set(9_105_000L);
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(5, "PICKUP", i);
            d.onTickEnd();
        }
        expect("inventory E: click 5 s after the server closed", "inventory", true);
        d = fresh();
        d.onTickEnd();
        Clock.set(9_200_000L);
        d.getInventoryCheck().onServerOpen(5, 0);
        d.getInventoryCheck().onClientClose(5);
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(5, "PICKUP", i);
            d.onTickEnd();
        }
        expect("inventory E: click after the client closed it", "inventory", true);
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 6; i++) {
            d.getInventoryCheck().onClick(9, "PICKUP", i);
            d.onTickEnd();
        }
        expect("inventory E: just joined, no opening seen (after a reload, legit)", "inventory", false);

        // ---------------- AUTORESPAWN ----------------
        d = fresh();
        Clock.set(9_300_000L);
        d.getAutoRespawnCheck().onDeath(false);
        Clock.set(9_300_150L);
        d.getAutoRespawnCheck().onRespawnRequest();
        expect("autorespawn: respawns 150 ms after death", "autorespawn", true);
        d = fresh();
        Clock.set(9_400_000L);
        d.getAutoRespawnCheck().onDeath(false);
        Clock.set(9_401_600L);
        d.getAutoRespawnCheck().onRespawnRequest();
        expect("autorespawn: clicks the button after 1.6 s (legit)", "autorespawn", false);
        d = fresh();
        Clock.set(9_500_000L);
        d.getAutoRespawnCheck().onDeath(true);
        Clock.set(9_500_080L);
        d.getAutoRespawnCheck().onRespawnRequest();
        expect("autorespawn: immediate respawn gamerule (legit)", "autorespawn", false);
        d = fresh();
        Clock.set(9_600_000L);
        d.getAutoRespawnCheck().onRespawnRequest();
        expect("autorespawn: request without a death seen (legit)", "autorespawn", false);

        // ---------------- DERP ----------------
        java.util.Random dr = new java.util.Random(5);
        d = fresh();
        derpStart(d);
        for (int i = 0; i < 40; i++) {
            derpRot(d, (float) (dr.nextDouble() * 360.0 - 180.0), (float) (dr.nextDouble() * 180.0 - 90.0), 50);
        }
        expect("derp A: random yaw and pitch every tick", "derp", true);
        d = fresh();
        derpStart(d);
        float spinYaw = 0f;
        for (int i = 0; i < 90; i++) {
            spinYaw += 30f;
            derpRot(d, spinYaw, 10f, 50);
        }
        expect("derp B: spin at 30 degrees per tick, constant, for 4.5 s", "derp", true);
        d = fresh();
        derpStart(d);
        spinYaw = 0f;
        for (int i = 0; i < 24; i++) {
            spinYaw += (float) (45.0 * Math.sin(Math.PI * i / 24.0));
            derpRot(d, spinYaw, 10f, 50);
        }
        expect("derp: 360 degree turn by hand (bell profile, legit)", "derp", false);
        d = fresh();
        derpStart(d);
        float fy = 0f;
        for (int shot = 0; shot < 12; shot++) {
            float dir = shot % 2 == 0 ? 1f : -1f;
            for (int i = 0; i < 3; i++) {
                fy += dir * 22f;
                derpRot(d, fy, 5f, 50);
            }
            derpRot(d, fy, 5f, 300); // still on the target
        }
        expect("derp: flick shots right and left, 12 hits (legit)", "derp", false);
        d = fresh();
        derpStart(d);
        fy = 0f;
        for (int i = 0; i < 40; i++) {
            // wrist trembling at 10 Hz: two ticks forward, two back, 12 degrees
            fy += ((i / 2) % 2 == 0 ? 1f : -1f) * 12f;
            derpRot(d, fy, 5f, 50);
        }
        expect("derp: wrist tremor at 10 Hz, 12 degrees (legit)", "derp", false);

        // 0.12.1: the scaffold resets (yaw onto a multiple of 45, pitch down) are not aim
        // snaps. Real session: killaura on mobs while telly was running, in creative (godbridge stays silent).
        // Each cycle: small step, jump of ~53 degrees, small step, gradual return (packets
        // with zero delta do not reach the aim checks).
        for (int variant = 0; variant < 2; variant++) {
            boolean reset = variant == 0;
            d = fresh();
            derpStart(d);
            d.handleAttack(5);
            float y = 37f;
            for (int k = 0; k < 8; k++) {
                y += 0.15f;
                derpRot(d, y, 20f, 50);
                d.handleAttack(5);
                float j = reset ? 90.0f : 87.3f;
                derpRot(d, j, 80f, 50);                       // the jump
                d.handleAttack(5);
                derpRot(d, j + 0.15f, 80f, 50);               // small step
                float step = (j + 0.15f - y) / 5f;
                for (int s = 1; s <= 5; s++) {
                    derpRot(d, j + 0.15f - step * s, 80f - 12f * s, 50);   // gradual return
                }
            }
            boolean factorFlag = flags.stream().anyMatch(f -> f.startsWith("factor:"));
            boolean snapFlag = flags.stream().anyMatch(f -> f.startsWith("snap:"));
            expect2("scaffold gate: jump to yaw " + (reset ? "90.0 (multiple of 45), pitch 80" : "87.3, pitch 80")
                    + " in combat -> factor " + (reset ? "no" : "yes"), factorFlag == !reset);
            expect2("scaffold gate: same jump -> snap " + (reset ? "no" : "yes"), snapFlag == !reset);
        }
        d = fresh();
        derpStart(d);
        fy = 0f;
        for (int i = 0; i < 30; i++) {
            fy += 47f;
            derpRot(d, fy, 5f, 50);
        }
        expect("derp: packets bunched by lag, 47 degrees all in the same direction (legit)", "derp", false);
        d = fresh();
        derpStart(d);
        derpRot(d, 0f, 120f, 50);
        expect("derp: pitch beyond 90 degrees (NoHead) is caught by invalid", "invalid", true);

        // ---------------- FASTUSE: FastPlace, FastXP, throws ----------------
        for (int gap : new int[]{1, 2, 3}) {
            d = fresh();
            d.onTickEnd();
            int uses = gap == 1 ? 220 : 70;
            for (int i = 0; i < uses; i++) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
                for (int t = 0; t < gap; t++) {
                    d.onTickEnd();
                }
            }
            expect("fastuse: one use every " + gap + " ticks, always (FastPlace with delay " + (gap - 1) + ")",
                    "fastuse", true);
        }
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 200; i++) {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            for (int t = 0; t < 4; t++) {
                d.onTickEnd();
            }
        }
        expect("fastuse: right button held down, one use every 4 ticks (legit)", "fastuse", false);
        d = fresh();
        d.onTickEnd();
        java.util.Random fr = new java.util.Random(9);
        for (int i = 0; i < 900; i++) {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            int gap = 1 + fr.nextInt(5);
            for (int t = 0; t < gap; t++) {
                d.onTickEnd();
            }
        }
        expect("fastuse: very fast clicks by hand, random intervals of 1 to 5 ticks (legit)", "fastuse", false);

        // ---------------- JESUS, FASTCLIMB, FOOD SPRINT, CRITICALS (coverage check) ----------------
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        double jx = 0;
        for (int i = 0; i < 40; i++) {
            Clock.set(11_000_000L + i * 50L);
            c.supportedByBlock = false;
            c.waterBelow = true;
            c.lastSupportedAt = 0L;
            c.sampledAt = Clock.millis();
            jx += 0.2;
            d.handleMovement(64, jx, 0, true);
            d.onTickEnd();
        }
        expect("jesus: declares ground on the water for 40 ticks (WaterWalk)", "jesus", true);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        jx = 0;
        for (int i = 0; i < 40; i++) {
            Clock.set(11_100_000L + i * 50L);
            c.supportedByBlock = false;
            c.waterBelow = true;
            c.sampledAt = Clock.millis();
            jx += 0.15;
            d.handleMovement(63.9, jx, 0, false);
            d.onTickEnd();
        }
        expect("jesus: swims at the surface (does not declare ground, legit)", "jesus", false);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        jx = 0;
        for (int i = 0; i < 40; i++) {
            Clock.set(11_200_000L + i * 50L);
            c.supportedByBlock = true;
            c.waterBelow = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            jx += 0.2;
            d.handleMovement(64, jx, 0, true);
            d.onTickEnd();
        }
        expect("jesus: walks on a lily pad (real support, legit)", "jesus", false);

        for (double rise : new double[]{0.30, 0.1176}) {
            d = fresh();
            c = d.getContext();
            d.onTickEnd();
            double cy = 64;
            for (int i = 0; i < 60; i++) {
                Clock.set(11_300_000L + i * 50L);
                c.onClimbable = true;
                c.lastClimbableAt = Clock.millis();
                c.supportedByBlock = false;
                c.sampledAt = Clock.millis();
                cy += rise;
                d.handleMovement(cy, 0, 0, false);
                d.onTickEnd();
            }
            expect(rise > 0.2 ? "fastclimb: climbs a ladder at 0.30 per tick (FastLadder)"
                            : "fastclimb: climbs a ladder at the vanilla speed 0.1176 (legit)",
                    "fastclimb", rise > 0.2);
        }

        d = fresh();
        c = d.getContext();
        c.packetSprinting = true;
        c.sprinting = true;
        c.foodLevel = 4;
        d.onTickEnd();
        double fx = 0;
        for (int i = 0; i < 60; i++) {
            Clock.set(11_400_000L + i * 50L);
            c.lowFoodSince = Clock.millis() - 10_000L;
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            fx += 0.28;
            d.handleMovement(64, fx, 0, true);
            d.onTickEnd();
        }
        expect("sprint A: sprints with 4 food (Food Sprint)", "sprint", true);
        d = fresh();
        c = d.getContext();
        c.packetSprinting = true;
        c.sprinting = true;
        c.foodLevel = 12;
        d.onTickEnd();
        fx = 0;
        for (int i = 0; i < 60; i++) {
            Clock.set(11_500_000L + i * 50L);
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            fx += 0.28;
            d.handleMovement(64, fx, 0, true);
            d.onTickEnd();
        }
        expect("sprint A: sprints with 12 food (legit)", "sprint", false);

        // CRITICALS: A (fake 6-centimeter jump) and C (position before the hit)
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        for (int i = 0; i < 6; i++) {
            Clock.set(11_600_000L + i * 2_000L);
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            for (int k = 0; k < 6; k++) {
                d.handleMovement(64, k * 0.2, 0, true);
                d.onTickEnd();
            }
            d.handleMovement(64.0625, 1.3, 0, false); // the fake hop
            dev.prisma.ac.data.AttackInfo hit = new dev.prisma.ac.data.AttackInfo(2.5, 2.5, true, 50);
            hit.setCritical(true);
            d.handleAttackContext(hit);
            d.onTickEnd();
        }
        expect("criticals A: six critical hits with a 6 cm hop", "criticals", true);
        d = fresh();
        c = d.getContext();
        d.onTickEnd();
        for (int i = 0; i < 6; i++) {
            Clock.set(11_700_000L + i * 2_000L);
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            double py = 64;
            double vy = 0.42;
            for (int k = 0; k < 4; k++) {
                d.handleMovement(py, k * 0.2, 0, true);
                d.onTickEnd();
            }
            for (int k = 0; k < 9; k++) { // a real jump, hit while descending
                py += vy;
                vy = (vy - 0.08) * 0.98;
                d.handleMovement(py, 0.8 + k * 0.2, 0, false);
                d.onTickEnd();
            }
            dev.prisma.ac.data.AttackInfo hit = new dev.prisma.ac.data.AttackInfo(2.5, 2.5, true, 50);
            hit.setCritical(true);
            d.handleAttackContext(hit);
            d.onTickEnd();
        }
        expect("criticals A: six real crits, falling after a jump (legit)", "criticals", false);
        d = fresh();
        d.onTickEnd();
        boolean cancelled = false;
        for (int i = 0; i < 5; i++) {
            d.handleMovement(64.0625, i * 0.1, 0, false); // position, THEN the hit, in the same tick
            cancelled |= d.getCriticalsCheck().onAttackPacket(42);
            d.onTickEnd();
        }
        expect("criticals C: position sent before the hit, 5 times (packet criticals)", "criticals", true);
        expect2("criticals C: the hit is cancelled", cancelled);
        d = fresh();
        d.onTickEnd();
        for (int i = 0; i < 20; i++) {
            d.getCriticalsCheck().onAttackPacket(42);  // the hit first
            d.handleMovement(64, i * 0.1, 0, true);     // then the position (vanilla)
            d.onTickEnd();
        }
        expect("criticals C: hit, then position (vanilla, legit)", "criticals", false);

        // ---------------- AIRPLACE: Liquids ----------------
        d = fresh();
        d.getAirPlaceCheck().onPlace(true, "liquido (water)");
        d.getAirPlaceCheck().onPlace(true, "liquido (lava)");
        expect("airplace: two blocks placed against water (Liquids)", "airplace", true);
        d = fresh();
        for (int i = 0; i < 20; i++) {
            d.getAirPlaceCheck().onPlace(false, "");
        }
        expect("airplace: blocks placed against real blocks (legit)", "airplace", false);

        // ---------------- SPRINT ----------------
        d = fresh();
        c = d.getContext();
        c.packetSprinting = true;
        c.sprinting = true;
        c.inputKnown = true;
        c.inputForward = -1f;
        d.onTickEnd();
        double x = 0;
        long t0 = 5_000_000L;
        for (int i = 0; i < 40; i++) {
            Clock.set(t0 + i * 50L);
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            x += 0.28;
            d.handleMovement(64, x, 0, true);
            d.onTickEnd();
        }
        expect("sprint C: backward sprint on the ground (omni-sprint)", "sprint", true);
        d = fresh();
        c = d.getContext();
        c.packetSprinting = true;
        c.sprinting = false;
        c.inputKnown = true;
        c.inputForward = -1f;
        d.onTickEnd();
        x = 0;
        for (int i = 0; i < 40; i++) {
            Clock.set(t0 + 10_000L + i * 50L);
            c.supportedByBlock = true;
            c.lastSupportedAt = Clock.millis();
            c.sampledAt = Clock.millis();
            x += 0.2;
            d.handleMovement(64, x, 0, true);
            d.onTickEnd();
        }
        expect("sprint C: packet sprint state left on (legit)", "sprint", false);
        d = fresh();
        c = d.getContext();
        c.blind = true;
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 0));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 0));
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
        expect("sprint B: starts sprinting with Blindness", "sprint", true);

        // ---------------- ELYTRA (packets) ----------------
        d = fresh();
        Clock.set(6_000_000L);
        d.handleMovement(64, 0, 0, true);
        for (int i = 0; i < 3; i++) {
            Clock.set(6_000_000L + i * 1000L);
            d.onStartGlide();
        }
        expect("elytra A: glide start from the ground", "elytra", true);
        d = fresh();
        d.getContext().elytraWorn = false;
        double yy = 80;
        for (int i = 0; i < 4; i++) {
            Clock.set(7_000_000L + i * 2000L);
            d.handleMovement(yy, 0, 0, false);
            yy -= 0.1;
            d.onStartGlide();
            Clock.set(7_000_000L + i * 2000L + 600L);
            d.handleMovement(yy, 0, 0, false);
            yy -= 0.1;
        }
        expect("elytra A: glide start without elytra", "elytra", true);
        d = fresh();
        d.getContext().elytraWorn = false;
        yy = 80;
        for (int i = 0; i < 4; i++) {
            Clock.set(7_500_000L + i * 2000L);
            d.handleMovement(yy, 0, 0, false);
            yy -= 0.1;
            // puts on the elytra and glides at the same instant: the server
            // sees them worn only on the next tick
            d.onStartGlide();
            Clock.set(7_500_000L + i * 2000L + 100L);
            d.getContext().elytraWorn = true;
            d.getContext().lastElytraWornAt = Clock.millis();
            Clock.set(7_500_000L + i * 2000L + 600L);
            d.handleMovement(yy, 0, 0, false);
            yy -= 0.1;
            d.getContext().elytraWorn = false;
        }
        expect("elytra A: puts on the elytra and glides at once (legit)", "elytra", false);
        d = fresh();
        d.handleMovement(80, 0, 0, false);
        d.handleMovement(79.9, 0, 0, false);
        Clock.set(8_000_000L);
        d.onStartGlide();
        expect("elytra A: glide start in the air with elytra (legit)", "elytra", false);

        // ---------------- NUKER ----------------
        expect2("nuker C: west face of a block east of the eyes is visible",
                !dev.prisma.ac.check.world.NukerCheck.faceHidden(4, 3, 64, 0, 0.5, 64, 0.5, 1.27, 1.62, 0.03));
        expect2("nuker C: east face of the same block is hidden",
                dev.prisma.ac.check.world.NukerCheck.faceHidden(5, 3, 64, 0, 0.5, 64, 0.5, 1.27, 1.62, 0.03));
        expect2("nuker C: top face of a block under the feet is visible",
                !dev.prisma.ac.check.world.NukerCheck.faceHidden(1, 0, 63, 0, 0.5, 64, 0.5, 1.27, 1.62, 0.03));
        expect2("nuker C: bottom face of a block under the feet is hidden",
                dev.prisma.ac.check.world.NukerCheck.faceHidden(0, 0, 63, 0, 0.5, 64, 0.5, 1.27, 1.62, 0.03));
        d = fresh();
        for (int i = 0; i < 4; i++) {
            d.getNukerCheck().onBreakJudged(false, false, null, false, i, 60, 0);
        }
        expect("nuker A: 4 blocks broken without looking at them", "nuker", true);
        d = fresh();
        for (int i = 0; i < 4; i++) {
            d.getNukerCheck().onBreakJudged(false, true, "STONE", false, i, 60, 0);
        }
        expect("nuker B: 4 blocks broken through stone", "nuker", true);
        d = fresh();
        for (int i = 0; i < 30; i++) {
            d.getNukerCheck().onBreakJudged(true, true, null, false, i, 60, 0);
            d.getNukerCheck().onBreakJudged(false, true, null, false, i, 61, 0); // uncertain ray: does not flag
        }
        expect("nuker: blocks looked at or uncertain (legit)", "nuker", false);

        // ---------------- HITBOX: plugin-side replica ----------------
        d = fresh();
        d.onTickEnd();
        Clock.set(9_000_000L);
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        long s0 = tx.simulateForTest(true);
        d.recordPongTick(s0);
        d.onTrackedSpawn(77, 3.0, 64.0, 0.0);
        for (int t = 0; t < 12; t++) {
            long seq = tx.simulateForTest(true);
            if (t % 2 == 0) {
                d.onTrackedMove(77, 0.0, 0.0, 0.25, true, true, true);
            }
            d.recordPongTick(seq);
            d.onTickEnd();
        }
        d.handleRotation(new Vec2f(0f, 0f));
        d.handleRotation(new Vec2f(1f, 0f));
        d.handleAttack(77);
        dev.prisma.ac.data.PlayerData.AttackStamp stamp = d.findAttackStamp(77);
        boolean okCenters = stamp != null && stamp.displayCenters != null && !stamp.displayCenters.isEmpty();
        boolean near = false;
        if (okCenters) {
            for (double[] cc : stamp.displayCenters) {
                // 6 updates of 0.25 in z: the drawn one is a little behind 1.5
                near |= Math.abs(cc[0] - 3.0) < 1e-6 && cc[2] > 1.0 && cc[2] <= 1.5 + 1e-9;
            }
        }
        expect2("hitbox: drawn positions rebuilt by the plugin", okCenters && near);

        // ---------------- FAKE HEALTH AND ARMOR ----------------
        java.util.List<com.github.retrooper.packetevents.protocol.entity.data.EntityData<?>> meta = new java.util.ArrayList<>();
        meta.add(new com.github.retrooper.packetevents.protocol.entity.data.EntityData<>(9,
                com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes.FLOAT, 7.5f));
        meta.add(new com.github.retrooper.packetevents.protocol.entity.data.EntityData<>(17,
                com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes.FLOAT, 4.0f));
        meta.add(new com.github.retrooper.packetevents.protocol.entity.data.EntityData<>(12,
                com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes.INT, 3));
        boolean changed = dev.prisma.ac.esp.FakeStatsFilterAccess.spoof(meta, true, 20.0f);
        expect2("fake health: 7.5 -> 20, absorption 4 -> 0, arrows untouched", changed
                && ((Float) meta.get(0).getValue()) == 20.0f && ((Float) meta.get(1).getValue()) == 0.0f
                && ((Integer) meta.get(2).getValue()) == 3);
        java.util.List<com.github.retrooper.packetevents.protocol.entity.data.EntityData<?>> dead = new java.util.ArrayList<>();
        dead.add(new com.github.retrooper.packetevents.protocol.entity.data.EntityData<>(9,
                com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes.FLOAT, 0.0f));
        dev.prisma.ac.esp.FakeStatsFilterAccess.spoof(dead, true, 20.0f);
        expect2("fake health: 0 stays 0 (death animation)", ((Float) dead.get(0).getValue()) == 0.0f);
        // (the fake armor uses PacketEvents' ItemStack, which without a server
        // cannot be built: the rule is two lines, see FakeStatsFilter)
        // ---------------- SUS LIST (v8.2) ----------------
        susList();

        // ---------------- v10: modcheck (trap sign) ----------------
        {
            java.util.List<dev.prisma.ac.modcheck.SignProbe.Key> ks = new java.util.ArrayList<>();
            ks.add(dev.prisma.ac.modcheck.SignProbe.Key.parse("Meteor Client=key.meteor-client.open-gui"));
            ks.add(dev.prisma.ac.modcheck.SignProbe.Key.parse("Wurst=key.wurst.zoom"));
            ks.add(dev.prisma.ac.modcheck.SignProbe.Key.parse("Test=key.test.x"));
            dev.prisma.ac.modcheck.SignProbe probe = new dev.prisma.ac.modcheck.SignProbe(ks, "prisma-abc");
            String fb = probe.getFallback();
            dev.prisma.ac.modcheck.SignProbe.Result vanilla = probe.evaluate(new String[]{fb, fb, fb, "Salta"});
            expect2("modcheck: vanilla client (fallbacks + 'Salta') -> clean",
                    vanilla.detected.isEmpty() && !vanilla.blocked && !vanilla.empty);
            dev.prisma.ac.modcheck.SignProbe.Result meteor = probe.evaluate(new String[]{"Open GUI", fb, fb, "Jump"});
            expect2("modcheck: Meteor key translated -> found " + meteor.detected,
                    meteor.detected.size() == 1 && meteor.detected.get(0).startsWith("Meteor Client"));
            dev.prisma.ac.modcheck.SignProbe.Result shield = probe.evaluate(
                    new String[]{"key.meteor-client.open-gui", fb, fb, "Jump"});
            expect2("modcheck: raw key with the fallback -> blocked, not found",
                    shield.detected.isEmpty() && shield.blocked);
            dev.prisma.ac.modcheck.SignProbe.Result all = probe.evaluate(new String[]{"%s", "%s", "%s", "key.jump"});
            expect2("modcheck: all raw (key.jump too) -> blocked", all.detected.isEmpty() && all.blocked);
            dev.prisma.ac.modcheck.SignProbe.Result none = probe.evaluate(new String[]{"", "", "", ""});
            expect2("modcheck: empty lines -> null result (retried)", none.empty);
            String[] json = probe.jsonLines();
            expect2("modcheck: JSON for server <1.21.5 " + json[0],
                    json[0].equals("{\"translate\":\"%s\",\"with\":[{\"translate\":\"key.meteor-client.open-gui\",\"fallback\":\"prisma-abc\"}]}")
                            && json[3].equals("{\"translate\":\"key.jump\",\"fallback\":\"prisma-abc\"}"));
            com.github.retrooper.packetevents.protocol.nbt.NBTCompound nbt = probe.nbt(true);
            com.github.retrooper.packetevents.protocol.nbt.NBTCompound front =
                    (com.github.retrooper.packetevents.protocol.nbt.NBTCompound) nbt.getTagOrNull("front_text");
            com.github.retrooper.packetevents.protocol.nbt.NBTList<?> msgs =
                    (com.github.retrooper.packetevents.protocol.nbt.NBTList<?>) front.getTagOrNull("messages");
            com.github.retrooper.packetevents.protocol.nbt.NBTCompound first =
                    (com.github.retrooper.packetevents.protocol.nbt.NBTCompound) msgs.getTag(0);
            expect2("modcheck: NBT 1.21.5+ (4 lines, text as a nested compound)", msgs.size() == 4
                    && "%s".equals(first.getStringTagValueOrNull("translate")) && first.getTagOrNull("with") != null
                    && nbt.getTagOrNull("back_text") != null);
            dev.prisma.ac.modcheck.SignProbe.Result stale = probe.evaluate(new String[]{"prisma-VECCHIO1", fb, fb, "Jump"});
            expect2("modcheck: fallback of a previous probe -> clean", stale.detected.isEmpty() && !stale.blocked);
            dev.prisma.ac.modcheck.SignProbe.Result mangled = probe.evaluate(new String[]{"Open GUI", fb, fb, "key.jump"});
            expect2("modcheck: control not translated -> no evidence, only blocked",
                    mangled.detected.isEmpty() && mangled.blocked);
            expect2("modcheck: config line without '=' and empty key",
                    dev.prisma.ac.modcheck.SignProbe.Key.parse("key.solo").client.equals("?")
                            && dev.prisma.ac.modcheck.SignProbe.Key.parse("Nome=  ") == null);

            // 0.12: registered keys (keybind) and unconverted format
            java.util.List<dev.prisma.ac.modcheck.SignProbe.Key> kb = new java.util.ArrayList<>();
            dev.prisma.ac.modcheck.SignProbe.Key meteorKey =
                    dev.prisma.ac.modcheck.SignProbe.Key.parse("Meteor Client=keybind:key.meteor-client.open-gui");
            kb.add(meteorKey);
            kb.add(dev.prisma.ac.modcheck.SignProbe.Key.parse("Wurst=key.wurst.zoom"));
            dev.prisma.ac.modcheck.SignProbe kprobe = new dev.prisma.ac.modcheck.SignProbe(kb, "prisma-kb1");
            expect2("modcheck: 'keybind:' read as a key", meteorKey != null && meteorKey.keybind
                    && meteorKey.key.equals("key.meteor-client.open-gui"));
            dev.prisma.ac.modcheck.SignProbe.Result kvan = kprobe.evaluate(
                    new String[]{"key.meteor-client.open-gui", "prisma-kb1", "", "Jump"});
            expect2("modcheck: unknown key (raw) -> clean, not blocked",
                    kvan.detected.isEmpty() && !kvan.blocked && !kvan.empty);
            dev.prisma.ac.modcheck.SignProbe.Result kmet = kprobe.evaluate(
                    new String[]{"Right Shift", "prisma-kb1", "", "Jump"});
            expect2("modcheck: registered key ('Right Shift') -> found " + kmet.detected,
                    kmet.detected.size() == 1 && kmet.detected.get(0).startsWith("Meteor Client (tasto"));
            String[] kjson = kprobe.jsonLines();
            expect2("modcheck: key JSON inside %s " + kjson[0],
                    kjson[0].equals("{\"translate\":\"%s\",\"with\":[{\"keybind\":\"key.meteor-client.open-gui\"}]}"));
            com.github.retrooper.packetevents.protocol.nbt.NBTCompound kfront = kprobe.nbt(true).getCompoundTagOrNull("front_text");
            com.github.retrooper.packetevents.protocol.nbt.NBTList<?> kmsgs = kfront == null ? null : kfront.getTagListOfTypeOrNull(
                    "messages", com.github.retrooper.packetevents.protocol.nbt.NBTCompound.class);
            boolean kbNbt = false;
            if (kmsgs != null && kmsgs.size() == 4) {
                com.github.retrooper.packetevents.protocol.nbt.NBTCompound line0 =
                        (com.github.retrooper.packetevents.protocol.nbt.NBTCompound) kmsgs.getTag(0);
                com.github.retrooper.packetevents.protocol.nbt.NBTList<?> with = line0.getTagListOfTypeOrNull(
                        "with", com.github.retrooper.packetevents.protocol.nbt.NBTCompound.class);
                kbNbt = with != null && with.size() == 1
                        && "key.meteor-client.open-gui".equals(((com.github.retrooper.packetevents.protocol.nbt.NBTCompound)
                        with.getTag(0)).getStringTagValueOrNull("keybind"));
            }
            expect2("modcheck: key NBT 1.21.5+ (nested keybind compound)", kbNbt);
            dev.prisma.ac.modcheck.SignProbe.Result raw = kprobe.evaluate(new String[]{kjson[0], kjson[1], kjson[2], kjson[3]});
            expect2("modcheck: JSON sent back as is -> format, not 'blocked'",
                    raw.formatError && !raw.blocked && raw.detected.isEmpty());

            // 0.12: marker at the end of every line (AutoSign sends back saved text)
            dev.prisma.ac.modcheck.SignProbe nprobe = new dev.prisma.ac.modcheck.SignProbe(kb, "prisma-kb2", "~n0Nce");
            String[] njson = nprobe.jsonLines();
            expect2("modcheck: marker as text at the end of the line " + njson[3],
                    njson[3].endsWith(",\"extra\":[{\"text\":\"~n0Nce\"}]}"));
            dev.prisma.ac.modcheck.SignProbe.Result nvan = nprobe.evaluate(new String[]{
                    "key.meteor-client.open-gui~n0Nce", "prisma-kb2~n0Nce", "~n0Nce", "Jump~n0Nce"});
            expect2("modcheck: vanilla with the marker -> clean", nvan.detected.isEmpty() && !nvan.blocked
                    && !nvan.incoherent);
            dev.prisma.ac.modcheck.SignProbe.Result nmet = nprobe.evaluate(new String[]{
                    "Right Shift~n0Nce", "prisma-kb2~n0Nce", "~n0Nce", "Jump~n0Nce"});
            expect2("modcheck: Meteor with the marker -> found", nmet.detected.size() == 1 && !nmet.incoherent);
            dev.prisma.ac.modcheck.SignProbe.Result nauto = nprobe.evaluate(new String[]{
                    "Right Shift~oLd123", "prisma-VECCHIO~oLd123", "~oLd123", "Jump~oLd123"});
            expect2("modcheck: AutoSign sends back another probe's answer -> incoherent",
                    nauto.incoherent && nauto.detected.isEmpty());
            dev.prisma.ac.modcheck.SignProbe.Result nuser = nprobe.evaluate(new String[]{"Ciao", "", "", ""});
            expect2("modcheck: AutoSign with the player's text -> incoherent, not 'Meteor'",
                    nuser.incoherent && nuser.detected.isEmpty());
            com.github.retrooper.packetevents.protocol.nbt.NBTCompound nfront = nprobe.nbt(true).getCompoundTagOrNull("front_text");
            com.github.retrooper.packetevents.protocol.nbt.NBTList<?> nmsgs = nfront == null ? null
                    : nfront.getTagListOfTypeOrNull("messages", com.github.retrooper.packetevents.protocol.nbt.NBTCompound.class);
            boolean extraOk = nmsgs != null && nmsgs.size() == 4;
            for (int li = 0; extraOk && li < 4; li++) {
                com.github.retrooper.packetevents.protocol.nbt.NBTList<?> ex = ((com.github.retrooper.packetevents.protocol.nbt.NBTCompound)
                        nmsgs.getTag(li)).getTagListOfTypeOrNull("extra", com.github.retrooper.packetevents.protocol.nbt.NBTCompound.class);
                extraOk = ex != null && ex.size() == 1 && "~n0Nce".equals(((com.github.retrooper.packetevents.protocol.nbt.NBTCompound)
                        ex.getTag(0)).getStringTagValueOrNull("text"));
            }
            expect2("modcheck: NBT 1.21.5+ with the marker on all 4 lines", extraOk);
        }

        // ---------------- 0.12.1: brand and channels, nine-key modcheck ----------------
        BrandBench.run(Units::expect2);
        // ---------------- 0.12.1: true/false votes, reports ----------------
        ReportsBench.run(Units::expect2);
        // ---------------- data files under their English names, reason ids of both ----------------
        DataFilesBench.run(Units::expect2);
        // ---------------- config.yml version 63, English ids and values ----------------
        ConfigUpgradeBench.run(Units::expect2);
        // ---------------- 0.12.1: corrections after a flag (setback, blocks, hits) ----------------
        MitigationBench.run(Units::expect2);

        // ---------------- v10: any sensitivity ----------------
        {
            // pitch rotations as the client makes them: per frame, float
            double slider = 50 / 142.0; // dragged: off the old grid
            double sd = slider * 0.6F + 0.2F;
            double mf = sd * sd * sd * 8.0;
            double trueQ = mf * 0.15F;
            java.util.Random rr = new java.util.Random(3);
            dev.prisma.ac.data.SensitivityResolver res = new dev.prisma.ac.data.SensitivityResolver();
            float pitch = 12.3f;
            boolean signal = false;
            int lockedAt = -1;
            for (int i = 0; i < 400; i++) {
                int counts = 1 + rr.nextInt(40);
                float before = pitch;
                for (int f = 0; f < counts; f += 3) {
                    int per = Math.min(3, counts - f);
                    pitch += (float) (per * mf) * 0.15F * (i % 2 == 0 ? 1 : -1);
                }
                signal |= res.feed(Math.abs((double) pitch - before), Math.max(Math.abs(pitch), Math.abs(before)));
                if (lockedAt < 0 && res.isLocked()) {
                    lockedAt = i;
                }
            }
            expect2(String.format("sensitivity 35%% (50/142): quantum locked in %d rotations, error %.1e",
                    lockedAt, Math.abs(res.getQuantum() - trueQ) / trueQ),
                    res.isLocked() && lockedAt < 20 && Math.abs(res.getQuantum() - trueQ) / trueQ < 1e-5 && !signal);
            // an aimbot writing computed rotations breaks the lock
            boolean broke = false;
            for (int i = 0; i < 5 && !broke; i++) {
                broke = res.feed(1.2345678 + i * 0.37, 20.0);
            }
            expect2("sensitivity: rotation not a multiple of the quantum -> signal", broke);

            // all the first rotations with even steps (by chance): locks on 2q.
            // The odd rotations that follow must NEVER give signals
            // (they count like the spyglass and are ignored; 2q filters more).
            dev.prisma.ac.data.SensitivityResolver even = new dev.prisma.ac.data.SensitivityResolver();
            boolean evenSignal = false;
            for (int i = 0; i < 30; i++) {
                evenSignal |= even.feed((2 + 2 * rr.nextInt(10)) * trueQ, 5.0);
            }
            double lockedEven = even.getQuantum();
            for (int i = 0; i < 200; i++) {
                evenSignal |= even.feed((1 + rr.nextInt(40)) * trueQ, 5.0);
            }
            expect2(String.format("sensitivity: all even steps -> %.4f, then 200 arbitrary -> %.4f, no signal",
                    lockedEven, even.getQuantum()), !evenSignal && Math.abs(lockedEven - 2 * trueQ) < 1e-6
                    && even.isLocked());

            // spyglass: rotations at q/8 while looking through the spyglass
            dev.prisma.ac.data.SensitivityResolver spy = new dev.prisma.ac.data.SensitivityResolver();
            for (int i = 0; i < 30; i++) {
                spy.feed((1 + rr.nextInt(30)) * trueQ, 5.0);
            }
            boolean spySignal = false;
            for (int i = 0; i < 40; i++) {
                spySignal |= spy.feed((1 + rr.nextInt(15)) * (trueQ / 8.0), 5.0);
            }
            expect2("sensitivity: spyglass (q/8) ignored, no signal, quantum untouched",
                    !spySignal && Math.abs(spy.getQuantum() - trueQ) < 1e-6);

            // 0.11: after locking, non-mouse rotations (aimbot or
            // controller): the resolver keeps flagging, one failed
            // attempt every 30 samples. It will be the check that calls giveUp()
            // if it also happens outside combat (see below).
            dev.prisma.ac.data.SensitivityResolver pad = new dev.prisma.ac.data.SensitivityResolver();
            for (int i = 0; i < 30; i++) {
                pad.feed((1 + rr.nextInt(30)) * trueQ, 5.0);
            }
            int padSignals = 0;
            for (int i = 0; i < 1000; i++) {
                if (pad.feed(0.05 + rr.nextDouble() * 4.0, 10.0)) {
                    padSignals++;
                }
            }
            expect2("sensitivity: non-mouse rotations for 1000 samples -> " + padSignals
                    + " signals (keeps signalling)", padSignals >= 30 && !pad.isUnquantized());
            pad.giveUp();
            int afterGiveUp = 0;
            for (int i = 0; i < 300; i++) {
                if (pad.feed(0.05 + rr.nextDouble() * 4.0, 10.0)) {
                    afterGiveUp++;
                }
            }
            expect2("sensitivity: giveUp() -> unquantized, no signal afterwards",
                    pad.isUnquantized() && afterGiveUp == 0);

            // continuous input (controller, trackpad): never locked, never a signal
            dev.prisma.ac.data.SensitivityResolver analog = new dev.prisma.ac.data.SensitivityResolver();
            boolean analogSignal = false;
            for (int i = 0; i < 300; i++) {
                analogSignal |= analog.feed(0.05 + rr.nextDouble() * 4.0, 10.0);
            }
            expect2("sensitivity: continuous input -> unquantized, no signal",
                    analog.isUnquantized() && !analog.isLocked() && !analogSignal);
        }

        // ---------------- 0.11: killaura, target switch ----------------
        {
            // two opponents: alternates hits every 2 ticks. 180 degrees apart
            // (one in front and one behind) = switch aura; ~40 degrees apart
            // (one next to the other) = human switching target, nothing.
            double[][][] pairs = {{{3.0, 0.0}, {-3.0, 0.0}}, {{1.0, 2.8}, {-1.0, 2.8}}};
            boolean[] expectFlag = {true, false};
            for (int sc = 0; sc < 2; sc++) {
                PlayerData k = fresh();
                long t = 9_000_000L + sc * 100_000L;
                Clock.set(t);
                dev.prisma.ac.data.ClientEntityView view = k.getEntityView();
                view.onSpawn(100, pairs[sc][0][0], 64.0, pairs[sc][0][1], 1);
                view.onSpawn(101, pairs[sc][1][0], 64.0, pairs[sc][1][1], 1);
                view.onAck(2);
                k.handleMovement(64.0, 0.0, 0.0, true);
                k.onTickEnd();
                for (int tick = 0; tick < 40; tick++) {
                    t += 50;
                    Clock.set(t);
                    view.onAck(2);
                    if (tick % 2 == 0) {
                        int id = (tick / 2) % 2 == 0 ? 100 : 101;
                        k.handlePacketSignal(new dev.prisma.ac.data.PacketSignal(dev.prisma.ac.data.PacketSignal.Type.ATTACK, id));
                        k.handleAttack(id);
                        k.handlePacketSignal(new dev.prisma.ac.data.PacketSignal(dev.prisma.ac.data.PacketSignal.Type.SWING, 0));
                    }
                    k.handlePacketSignal(new dev.prisma.ac.data.PacketSignal(dev.prisma.ac.data.PacketSignal.Type.MOVE, 0));
                    k.handleMovement(64.0, 0.0, 0.0, true);
                    k.onTickEnd();
                }
                boolean switched = flags.stream().anyMatch(f -> f.startsWith("switchaura:"));
                expect2(sc == 0 ? "switchaura: hits alternating between two players 180 degrees apart -> flagged"
                                : "switchaura: two players close together (40 degrees) -> nothing",
                        switched == expectFlag[sc]);
            }
        }

        // ---------------- 0.11: the quantization check keeps flagging ----------------
        {
            // A: human for 400 rotations (quantum locked), then aimbot at
            //    constant speed in combat: the flags must continue.
            // B: same start, then non-mouse rotations OUTSIDE
            //    combat (controller): the check turns itself off and,
            //    back in combat, does not flag.
            int[] quantFlags = new int[2];
            for (int scenario = 0; scenario < 2; scenario++) {
                final int sc = scenario;
                Check.testSink = (check, info) -> {
                    if (check.getName().equals("quantization")) {
                        quantFlags[sc]++;
                    }
                };
                PlayerData q = new PlayerData(new UUID(11L, 40L + scenario), "quant");
                q.setEntityId(42);
                long t = 5_000_000L;
                Clock.set(t);
                java.util.List<float[]> human = AimGen.generate(AimGen.Kind.HUMAN, 77L, 400, 1.0);
                float[] h0 = human.get(0);
                q.handleRotation(new Vec2f(h0[2] - h0[0], h0[3] - h0[1]));
                int hi = 0;
                for (float[] hd : human) {
                    t += 50;
                    Clock.set(t);
                    if (hi++ % 10 == 0) {
                        q.handleAttack(7);
                    }
                    q.handleRotation(new Vec2f(hd[2], hd[3]));
                }
                boolean lockedBefore = q.getSensitivity().isLocked();
                quantFlags[sc] = 0;
                java.util.Random cr = new java.util.Random(5);
                float yaw = human.get(human.size() - 1)[2];
                float pitch = human.get(human.size() - 1)[3];
                if (sc == 1) {
                    // 60 seconds wandering around without hitting anyone, with a controller
                    t += 4000;
                    for (int k = 0; k < 1200; k++) {
                        t += 50;
                        Clock.set(t);
                        yaw += (float) (cr.nextGaussian() * 3.0);
                        pitch = (float) Math.max(-60, Math.min(60, pitch + cr.nextGaussian() * 1.5));
                        q.handleRotation(new Vec2f(yaw, pitch));
                    }
                }
                for (int k = 0; k < 2000; k++) {
                    t += 50;
                    Clock.set(t);
                    if (k % 10 == 0) {
                        q.handleAttack(7);
                    }
                    yaw += (float) (cr.nextGaussian() * 3.0);
                    pitch = (float) Math.max(-60, Math.min(60, pitch + cr.nextGaussian() * 1.5));
                    q.handleRotation(new Vec2f(yaw, pitch));
                }
                if (sc == 0) {
                    expect2("quantization: aimbot on after the lock -> " + quantFlags[0]
                            + " flags in 100 s (continues)", lockedBefore && quantFlags[0] >= 20);
                } else {
                    expect2("quantization: controller outside combat -> off, "
                            + quantFlags[1] + " flags afterwards", lockedBefore && quantFlags[1] == 0
                            && q.getSensitivity().isUnquantized());
                }
            }
            Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
        }

        // ---------------- 0.12.1 B: the yaw on the pitch's step ----------------
        {
            // the same human mouse for 2400 rotations (fighting from the 400th): no flag. The same rotations with an
            // unrounded pull added only to the yaw (LiquidBounce Aimbot, Axis: Horizontal): the pitch stays on the
            // step (the quantum stays locked) and B flags.
            int[] yawFlags = new int[2];
            boolean[] locked = new boolean[2];
            for (int scenario = 0; scenario < 2; scenario++) {
                final int sc = scenario;
                Check.testSink = (check, info) -> {
                    if (check.getName().equals("quantization")) {
                        yawFlags[sc]++;
                    }
                };
                PlayerData q = new PlayerData(new UUID(11L, 50L + scenario), "quantyaw");
                q.setEntityId(43);
                long t = 6_000_000L;
                Clock.set(t);
                java.util.List<float[]> human = AimGen.generate(AimGen.Kind.HUMAN, 91L, 2400, 1.0);
                java.util.Random pull = new java.util.Random(13);
                float[] h0 = human.get(0);
                q.handleRotation(new Vec2f(h0[2] - h0[0], h0[3] - h0[1]));
                float extra = 0f;
                for (int k = 0; k < human.size(); k++) {
                    float[] hd = human.get(k);
                    t += 50;
                    Clock.set(t);
                    if (k >= 400 && k % 10 == 0) {
                        q.handleAttack(7);
                    }
                    if (sc == 1 && k >= 400) {
                        extra += (float) (pull.nextGaussian() * 0.35); // the assist's unrounded share of the turn
                    }
                    q.handleRotation(new Vec2f(hd[2] + extra, hd[3]));
                }
                locked[sc] = q.getSensitivity().isLocked();
            }
            expect2("quantization B: real mouse, 2000 rotations in combat -> " + yawFlags[0] + " flags",
                    yawFlags[0] == 0 && locked[0]);
            expect2("quantization B: unrounded pull only on the yaw -> " + yawFlags[1] + " flags (pitch still "
                    + "on the step: " + locked[1] + ")", yawFlags[1] >= 5 && locked[1]);
            Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
        }

        // ---------------- v10: MX's aim network ----------------
        // Expected values computed with MX 5.4's ORIGINAL code on the
        // same data: our inference must give the same number bit for bit.
        dev.prisma.ac.ml.rnn.RnnModel rnn = null;
        try {
            rnn = dev.prisma.ac.ml.rnn.RnnModel.loadBundled();
        } catch (java.io.IOException error) {
            System.out.println("model: " + error.getMessage());
        }
        expect2("MX network: weights loaded from the jar (81266, threshold 0.911)", rnn != null
                && rnn.getParameters() == 81266 && Math.abs(rnn.getThreshold() - 0.9114904430610917) < 1e-15);
        if (rnn != null) {
            double[] ry = new double[150];
            double[] rp = new double[150];
            for (int i = 0; i < 150; i++) {
                ry[i] = (float) (Math.sin(i * 0.37) * 3 + (i % 7) * 0.15);
                rp[i] = (float) (Math.cos(i * 0.21) * 1.2);
            }
            expect2("MX network: sequence A = 0.9550142682755395 as in MX", rnn.probability(ry, rp) == 0.9550142682755395);
            for (int i = 0; i < 150; i++) {
                ry[i] = ((i * 37) % 23 - 11) * 0.15f;
                rp[i] = ((i * 11) % 9 - 4) * 0.15f;
            }
            expect2("MX network: sequence B (quantized mouse) = 0.0514275951666 as in MX",
                    rnn.probability(ry, rp) == 0.05142759516660698);
            double[] sy = new double[30];
            double[] sp = new double[30];
            for (int i = 0; i < 30; i++) {
                sy[i] = i * 0.3;
                sp[i] = -i * 0.1;
            }
            expect2("MX network: short sequence (raw path) = 0.80525996 as in MX",
                    rnn.probability(sy, sp) == 0.8052599612532892);
            // normalization does not change the shape: doubling the speed
            // of a window must not change the normalized result
            double[] ay = new double[150];
            double[] ap = new double[150];
            double[] by = new double[150];
            double[] bp = new double[150];
            java.util.List<float[]> human = AimGen.generate(AimGen.Kind.HUMAN, 99L, 150);
            for (int i = 0; i < 150; i++) {
                ay[i] = human.get(i)[0];
                ap[i] = human.get(i)[1];
                by[i] = ay[i] * 2.5;
                bp[i] = ap[i] * 2.5;
            }
            double rawA = rnn.probability(ay.clone(), ap.clone());
            double rawB = rnn.probability(by.clone(), bp.clone());
            dev.prisma.ac.ml.rnn.RnnModel.normalize(ay, ap, 1.5);
            dev.prisma.ac.ml.rnn.RnnModel.normalize(by, bp, 1.5);
            double na = rnn.probability(ay, ap);
            double nb = rnn.probability(by, bp);
            expect2(String.format("MX network: speed x2.5 %.2f->%.2f raw, %.3f=%.3f normalized",
                    rawA, rawB, na, nb), Math.abs(na - nb) < 0.02);
            // nearly still window: the noise is not magnified
            double[] still = new double[150];
            expect2("MX network: still window not evaluated", !dev.prisma.ac.ml.rnn.RnnModel.normalize(still, still.clone(), 1.5));

            // the check: a constant-speed aimbot is flagged, with 400 human rotations before (same seeds as the
            // AimSim bench). With MX's defaults (speedNorm 0, threshold 0.6, 1 window out of 1, standalone 1) the
            // network also flags on its own, so two rows are known limits, alerts only (punishable 0): the lock
            // aimbot without warm-up flagged by rnn alone, and the simulated human aiming twice as fast. Their
            // bounds are the counts on the factory settings; with the stricter settings described in AimRnnCheck
            // (speedNorm 1.5, the model's threshold, 3 windows out of 5, standalone 0) both counts are 0.
            boolean botFlag = false;
            int alone = 0;
            for (int s = 1; s <= 6; s++) {
                java.util.Set<String> hit = AimSim.run(AimGen.Kind.LOCK, 1_000_003L * s + 97, 3000, 1.0, 400);
                botFlag |= hit.contains("rnn");
                java.util.Set<String> cold = AimSim.run(AimGen.Kind.LOCK, 1_000_003L * s + 97, 3000, 1.0);
                alone += cold.contains("rnn") && cold.size() == 1 ? 1 : 0;
            }
            expect2("check rnn: lock aimbot flagged", botFlag);
            knownLimit("check rnn: alone, no other aim check flags", alone, 6, 5);
            int humanFlag = 0;
            for (int s = 1; s <= 6; s++) {
                humanFlag += AimSim.run(AimGen.Kind.HUMAN, 1_000_003L * s + 97, 3000, 2.0).contains("rnn") ? 1 : 0;
            }
            knownLimit("check rnn: fast human (x2) flagged", humanFlag, 6, 6);
        }

        Clock.release();
        System.out.println();
        scaffoldGate();
        mobReplica();
        replicaAckedPing();
        nearCrosshair();
        oldAimRows();
        stillSnapEngage();
        stillSnapReplay();
        vehicleRows();
        recordFileName();
        hugeTurn();
        fixedRange();
        smartCrit();
        hitFlickStep();
        fakeLag();
        markerIdWrap();
        nukerEyesInside();
        dropSwings();
        tunnelSwings();
        clickerByTest();
        moreCarry();
        check("airplace: powder snow bucket, support from the click (same cell 0, next to it 1, far -1)",
                dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(0, 0, 0) == 0
                        && dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(0, 1, 0) == 1
                        && dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(-1, 0, 0) == 1
                        && dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(1, 1, 0) == -1
                        && dev.prisma.ac.check.world.AirPlaceCheck.bucketClick(0, 2, 0) == -1, "");
        nearbySpecials();
        guiExplanations();
        timerFreezes();
        timerJoin();
        timerJoinDeclared();
        timerDeficit();
        handNoClipTerrain();
        noClipJudgedBox();
        noClipCells();
        packetEventsInstaller();
        staffCommandLabels();
        edgeCacheAround();
        decodeSection();
        intMap();
        consoleCommands();
        multiAction();
        abortBreaking();
        vehicleOneHit();
        // 0.12.1: hitflick, the yaw turn per tick: [0] = hit tick, [1..j] = turn away, [j+1] = the tick before it
        check("hitflick: 60 degree snap and exact return on the hit -> case; chasing at 8 degrees/tick; way out in 3 ticks",
                dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-60f, 60f, 0f}, 1, 20, 3) != null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-52f, 68f, 8f}, 1, 20, 3) != null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-60f, 15.6f, 28.8f, 15.6f, 0f}, 3, 20, 3) != null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-60f, 15.6f, 28.8f, 15.6f, 0f}, 1, 20, 3) == null, "");
        check("hitflick: normal chase, small flick, slow return, shaking mouse, way out back and forth -> nothing",
                dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{7f, 9f, 8f}, 1, 20, 3) == null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-15f, 15f, 0f}, 1, 20, 3) == null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-30f, 60f, 0f}, 1, 20, 3) == null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-60f, 60f, -55f}, 1, 20, 3) == null
                        && dev.prisma.ac.check.combat.HitFlickCheck.flick(new float[]{-40f, 50f, -25f, 15f, 0f}, 3, 20, 3) == null, "");
        // stillsnap, one tick: (start outside the box, end, turn, turn of the tick before, turn to the closest point)
        check("stillsnap: still view and one 30 degree tick from outside into the hitbox -> case; to the left; slightly shaking hand",
                dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 0, 32, 0, 33, 4, 0.1, 0.7)
                        && dev.prisma.ac.check.combat.StillSnapCheck.snap(-30, 0, -32, 0, -33, 4, 0.1, 0.7)
                        && dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 0, 32, 2, 33, 4, 0.1, 0.7)
                        && dev.prisma.ac.check.combat.StillSnapCheck.snap(4, 0, 5, 0, 6, 4, 0.1, 0.7), "");
        check("stillsnap: mouse already moving, turn the opposite way, end outside the hitbox, start almost inside, short turn -> nothing",
                !dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 0, 32, 10, 33, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 0, 32, -10, 33, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 0, -32, 0, 33, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(30, 5, 25, 0, 33, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(3, 0, 5, 0, 6, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(10, 0, 12, 0, 30, 4, 0.1, 0.7)
                        && !dev.prisma.ac.check.combat.StillSnapCheck.snap(0, 0, 8, 0, 3, 4, 0.1, 0.7), "");
        // hugeturn, the yaw turn of one tick (not wrapped) and the smallest one that counts as big
        check("hugeturn: 130 degrees and back in two ticks -> A; 115 degrees from outside into the hitbox -> B; threshold 90 degrees, 600 steps with the known sensitivity",
                dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(130, -130, 90)
                        && dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(-95, 100, 90)
                        && dev.prisma.ac.check.aim.HugeTurnCheck.ontoTarget(-115, 0, -120, 90, 45)
                        && dev.prisma.ac.check.aim.HugeTurnCheck.ontoTarget(60, 0, 95, 90, 45)
                        && dev.prisma.ac.check.aim.HugeTurnCheck.threshold(90, 600, -1) == 90.0
                        && dev.prisma.ac.check.aim.HugeTurnCheck.threshold(90, 0, 0.3) == 90.0
                        && Math.abs(dev.prisma.ac.check.aim.HugeTurnCheck.threshold(90, 600, 0.15) - 90.0) < 1.0e-9
                        && Math.abs(dev.prisma.ac.check.aim.HugeTurnCheck.threshold(90, 600, 0.3) - 180.0) < 1.0e-9, "");
        check("hugeturn: two turns in the same direction, small return, over half a turn, end outside the hitbox, close start, short turn -> nothing",
                !dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(130, 130, 90)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(130, -80, 90)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(200, -130, 90)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.thereAndBack(130, -130, 180.5)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.ontoTarget(-115, 3, -120, 90, 45)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.ontoTarget(-30, 0, -95, 90, 45)
                        && !dev.prisma.ac.check.aim.HugeTurnCheck.ontoTarget(-115, 0, -80, 90, 45), "");
        clientEdits();
        resyncFilter();
        noWeb();
        crawlPose();
        noSlowLiquid();
        noSlowEntityTop();
        packetTicks();
        portalRespawn();
        vehicleTeleports();
        entityTopSpeed();
        edgeLanding();
        droppedAttack();
        clutch();
        configFallbacks();
        strafeTarget();
        afkMacro();
        autoFish();
        resourcePack();
        aimRecording();
        modelParity();
        bundledModel();
        entityContact();
        bubbleVisitParity();
        riptideWindow();
        locatorBar();
        locatorBarFabric();
        NoFallBench.run(Units::expect2);
        String known = limits == 0 ? ""
                : ", " + limits + " KNOWN " + (limits == 1 ? "LIMIT" : "LIMITS") + " within their bounds";
        System.out.println((failures == 0 ? "ALL TESTS PASSED" : failures + " TESTS FAILED") + known);
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * 0.12.1: noweb. With the faithful vanilla client (the cobweb traps for the next movement: x0.25 horizontally,
     * x0.05 vertically, velocity zeroed): honest players inside a cobweb corridor and in a column they fall
     * from, with 3 webs, with and without tick end, no flags; the same ones with NoWeb caught. Crawling
     * through the cobwebs of a tunnel one block high (honest only: a NoWeb while crawling moves at the crawling
     * speed, under these limits, and is the exact engine's).
     */
    private static void noWeb() {
        java.util.function.Supplier<World> corridor = () -> new World().floor(-40, 200, -40, 40, 63, "STONE")
                .web(4, 30, 64, 65, -3, 3);
        java.util.function.Supplier<World> column = () -> new World().floor(-10, 10, -10, 10, 63, "STONE")
                .web(0, 0, 64, 72, 0, 0);
        java.util.function.Supplier<World> lowCorridor = () -> {
            // a stone ceiling at 65 from x 1 (a tunnel one block high), cobwebs at the feet from x 4
            World w = new World().floor(-40, 200, -40, 40, 63, "STONE").web(4, 30, 64, 64, -1, 1);
            for (int xx = 1; xx <= 40; xx++) {
                for (int zz = -1; zz <= 1; zz++) {
                    w.block(xx, 65, zz, "STONE");
                }
            }
            return w;
        };
        Object[][] cases = {
                {"walking", corridor, 0.5, 64.0, (java.util.function.IntFunction<Client.Input>) i -> Client.Input.of(1, 0, false, false)},
                {"sprint and jumps", corridor, 0.5, 64.0, (java.util.function.IntFunction<Client.Input>) i -> Client.Input.of(1, 0, true, true)},
                {"diagonal with strafe", corridor, 0.5, 64.0, (java.util.function.IntFunction<Client.Input>) i -> Client.Input.of(1, (i / 20) % 2 == 0 ? 1 : -1, false, true)},
                {"16-block fall in a column of cobwebs", column, 0.5, 80.0, (java.util.function.IntFunction<Client.Input>) i -> Client.Input.of(0, 0, false, false)},
                {"crawling through the cobwebs of a low tunnel", lowCorridor, 0.5, 64.0, (java.util.function.IntFunction<Client.Input>) i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, false), Boolean.TRUE},
        };
        Bench.Net[] nets = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.TERRIBLE};
        for (boolean cheat : new boolean[]{false, true}) {
            for (Object[] c : cases) {
                boolean crawlCase = c.length > 5;
                if (cheat && crawlCase) {
                    continue;
                }
                int noweb = 0;
                int runs = 0;
                java.util.Map<String, Integer> others = new java.util.TreeMap<>();
                String first = null;
                for (boolean te : new boolean[]{true, false}) {
                    for (Bench.Net net : nets) {
                        @SuppressWarnings("unchecked")
                        java.util.function.Supplier<World> make = (java.util.function.Supplier<World>) c[1];
                        @SuppressWarnings("unchecked")
                        java.util.function.IntFunction<Client.Input> in = (java.util.function.IntFunction<Client.Input>) c[4];
                        // crawling, the server closes trapdoors at head height over the start after 1 s
                        Bench.SERVER_EDITS = crawlCase ? new java.util.ArrayList<>(java.util.List.of(
                                new Bench.ServerEdit(1000L, 0, 0, 65, 65, -1, 1, "TRAPDOOR_BOTTOM")))
                                : new java.util.ArrayList<>();
                        Bench.Result r;
                        try {
                            r = Bench.run(make.get(), (double) c[2], (double) c[3], 0.5, 240, in, i -> -90f,
                                    null, net, te, 7L, cl -> {
                                        cl.vanilla = true;
                                        cl.cheatNoWeb = cheat;
                                    }, null);
                        } finally {
                            Bench.SERVER_EDITS = new java.util.ArrayList<>();
                        }
                        runs++;
                        noweb += r.flags.getOrDefault("noweb", 0);
                        r.flags.forEach((k, v) -> {
                            if (!k.equals("noweb")) {
                                others.merge(k, v, Integer::sum);
                            }
                        });
                        if (first == null) {
                            for (String m : r.messages) {
                                if (m.startsWith("noweb")) {
                                    first = m;
                                    break;
                                }
                            }
                        }
                    }
                }
                String name = "noweb: " + (cheat ? "NOWEB " : "honest ") + c[0] + " (" + runs + " runs) -> " + noweb
                        + " flags" + (others.isEmpty() ? "" : ", others " + others) + (first == null ? "" : " | " + first);
                expect2(name, cheat ? noweb > 0 : noweb == 0);
            }
        }
    }

    /**
     * CrawlPose. The server's pose steady for ping + 300 ms, with the engine silent or agreeing: that pose.
     * A recent change of the server's pose, a movement the engine judged with both poses, or the two disagreeing:
     * either. The eyes: crawling 0.4 x scale alone, in doubt the upright ones and 0.4.
     */
    private static void crawlPose() {
        long now = 2_000_000L;
        Clock.set(now);
        try {
            PlayerData data = fresh();
            MovementContext c = data.getContext();
            dev.prisma.ac.physics.ExactEngine engine = data.getExactEngine();
            double[] upright = {1.62, 1.27};
            c.crawling = false;
            c.crawlChangedAt = 0L;
            engine.crawlPose = 0;
            expect2("crawlpose: upright, engine without a verdict -> upright, eyes 1.62 and 1.27",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.UPRIGHT
                            && java.util.Arrays.equals(dev.prisma.ac.check.CrawlPose.eyes(data, upright, 1.0), upright));
            c.crawling = true;
            c.crawlChangedAt = now - 100L;
            double[] doubt = dev.prisma.ac.check.CrawlPose.eyes(data, upright, 1.0);
            expect2("crawlpose: the server just set the crawling pose -> either, eyes 1.62 1.27 0.4",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.EITHER
                            && java.util.Arrays.equals(doubt, new double[]{1.62, 1.27, 0.4}));
            c.crawlChangedAt = now - 5_000L;
            expect2("crawlpose: crawling for 5 s, engine without a verdict -> crawling, eyes 0.4",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.CRAWLING
                            && java.util.Arrays.equals(dev.prisma.ac.check.CrawlPose.eyes(data, upright, 1.0), new double[]{0.4}));
            engine.crawlPose = 2;
            expect2("crawlpose: crawling, the engine agrees -> crawling",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.CRAWLING);
            engine.crawlPose = 1;
            expect2("crawlpose: crawling for the server, upright for the engine -> either",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.EITHER);
            engine.crawlPose = 3;
            expect2("crawlpose: the engine tried both poses -> either",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.EITHER);
            c.crawling = false;
            engine.crawlPose = 2;
            expect2("crawlpose: upright for the server, crawling for the engine -> either",
                    dev.prisma.ac.check.CrawlPose.of(data) == dev.prisma.ac.check.CrawlPose.EITHER);
            c.crawling = true;
            engine.crawlPose = 0;
            expect2("crawlpose: crawling with SCALE 0.5 -> eyes 0.2",
                    java.util.Arrays.equals(dev.prisma.ac.check.CrawlPose.eyes(data, new double[]{0.81}, 0.5),
                            new double[]{0.2}));
        } finally {
            Clock.release();
        }
    }

    /**
     * a channel 5 cells wide along +x with stone walls. Kind 0: a water current (a source, then levels 1 to
     * 7), 1: a lava current (a source, then levels 2, 4, 6), 2: still water, 3: still lava.
     * kind 4 is the water current of kind 0 with a bank one block high from x = -4 to x = -1 in place of the
     * wall (the player walks down into the current from (-2.5, 65, 0.5)); kind 5 is the lava current of kind 1 in a
     * world with fast lava (the Nether, 0.007 per push).
     */
    private static World noSlowPool(int kind) {
        boolean lava = kind == 1 || kind == 3 || kind >= 5;
        boolean flowing = kind <= 1 || kind >= 4;
        int last = kind == 0 || kind == 4 ? 7 : kind == 1 || kind >= 5 ? 3 : 15;
        World w = new World().floor(-10, 30, -10, 10, 63, "STONE");
        w.fastLava = kind >= 5;
        // kind 6, the server cannot tell the lava speed: the exact engine leaves the current out
        w.fastLavaUnknown = kind == 6;
        for (int y = 64; y <= 65; y++) {
            for (int x = -1; x <= last + 1; x++) {
                w.block(x, y, -3, "STONE");
                w.block(x, y, 3, "STONE");
            }
            for (int z = -2; z <= 2; z++) {
                if (kind != 4) {
                    w.block(-1, y, z, "STONE");
                } else if (y == 64) {
                    // the bank, one block high
                    for (int x = -4; x <= -1; x++) {
                        w.block(x, y, z, "STONE");
                    }
                }
            }
        }
        if (lava) {
            w.lava(0, last, 64, 64, -2, 2);
        } else {
            w.water(0, last, 64, 64, -2, 2);
        }
        if (flowing) {
            for (int x = 1; x <= last; x++) {
                w.level(x, x, 64, 64, -2, 2, lava ? 2 * x : x);
            }
        }
        return w;
    }

    /**
     * eating while standing still in flowing water flagged noslow (v=0.068 max=0.02 on 22/11): the exact
     * engine leaves currents out, and the fixed walking maximum (0.10 x 0.2) is below the 0.07 a current carries.
     * With the faithful vanilla client: honest players eating still, with, against and across the current and on the
     * diagonal, in water and in lava, no flags; NoSlow in the current, in still water and in still lava caught by the
     * liquid rule (the flag says "liquid").
     * walking down from a bank into the current (1.21.11 and 26.3) and walking in a lava current with a 26.3
     * client or in the Nether: the client pushes once more after the move (LivingEntity.checkFallDamage) when the tick
     * started out of the water, so in 26.x lava on every tick; that push is carried into the next tick. With yaw -45
     * the diagonal input points along +x, with the current.
     * the ticks the liquid rule judges (the exact engine leaves them out: clients without the input packet,
     * a lava whose speed the server cannot tell): the case says how many went over its limit and by how much. The rule
     * leaves out the push after the move, so an honest 26.x player eating in a lava current goes over by up to 0.005
     * per tick, under the 0.01 tolerance; the honest cases must still give 0 flags.
     */
    private static void noSlowLiquid() {
        // {name, pool kind (see noSlowPool), forward, strafe, yaw, ticks, NoSlow, 26.3 client on the tick end runs}
        Object[][] cases = {
                {"eats standing in the current", 0, 0f, 0f, -90f, 70, false, false},
                {"eats walking with the current", 0, 1f, 0f, -90f, 70, false, false},
                {"eats walking against the current", 0, 1f, 0f, 90f, 70, false, false},
                {"eats walking across the current", 0, 1f, 0f, 0f, 70, false, false},
                {"eats on the diagonal with the current", 0, 1f, 1f, -90f, 70, false, false},
                {"eats standing in flowing lava", 1, 0f, 0f, -90f, 70, false, false},
                {"eats walking in flowing lava", 1, 1f, 0f, -90f, 70, false, false},
                {"eats on the diagonal in still water", 2, 1f, 1f, -90f, 120, false, false},
                {"eats on the diagonal in still lava", 3, 1f, 1f, -90f, 120, false, false},
                {"eats entering the current from the bank", 4, 1f, 0f, -90f, 100, false, false},
                {"eats on the diagonal entering the current from the bank", 4, 1f, 1f, -45f, 100, false, false},
                {"eats entering the current from the bank (26.3)", 4, 1f, 0f, -90f, 100, false, true},
                {"eats on the diagonal entering the current from the bank (26.3)", 4, 1f, 1f, -45f, 100, false, true},
                {"eats walking in flowing lava (26.3)", 1, 1f, 0f, -90f, 70, false, true},
                {"eats on the diagonal in flowing lava (26.3)", 1, 1f, 1f, -45f, 70, false, true},
                {"eats walking in flowing Nether lava", 5, 1f, 0f, -90f, 70, false, false},
                {"eats walking in flowing Nether lava (26.3)", 5, 1f, 0f, -90f, 70, false, true},
                {"eats on the diagonal in flowing Nether lava (26.3)", 5, 1f, 1f, -45f, 70, false, true},
                {"eats walking in flowing Nether lava, speed unknown to the server (26.3)", 6, 1f, 0f,
                        -90f, 70, false, true},
                {"eats on the diagonal in flowing Nether lava, speed unknown to the server (26.3)", 6, 1f, 1f,
                        -45f, 70, false, true},
                {"NOSLOW with the current", 0, 1f, 0f, -90f, 70, true, false},
                {"NOSLOW in still water", 2, 1f, 0f, -90f, 120, true, false},
                {"NOSLOW in still lava", 3, 1f, 0f, -90f, 120, true, false},
                {"NOSLOW entering the current from the bank (26.3)", 4, 1f, 0f, -90f, 100, true, true},
                {"NOSLOW in flowing Nether lava (26.3)", 5, 1f, 0f, -90f, 70, true, true},
                {"NOSLOW in flowing Nether lava, speed unknown to the server (26.3)", 6, 1f, 0f, -90f, 70,
                        true, true},
        };
        Bench.Net[] nets = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.TERRIBLE};
        for (Object[] c : cases) {
            boolean cheat = (boolean) c[6];
            int kind = (int) c[1];
            double sx = kind == 4 ? -2.5 : 0.5;
            double sy = kind == 4 ? 65.0 : 64.0;
            int noslow = 0;
            int inLiquid = 0;
            int runs = 0;
            java.util.Map<String, Integer> others = new java.util.TreeMap<>();
            String first = null;
            // the ticks the liquid rule judged, those over its limit and the largest excess
            int[] liquidTicks = new int[1];
            int[] over = new int[1];
            double[] worst = new double[1];
            dev.prisma.ac.check.movement.NoSlowCheck.testEvents = e -> {
                liquidTicks[0]++;
                if (e[2] > 0.0) {
                    over[0]++;
                    worst[0] = Math.max(worst[0], e[2]);
                }
            };
            for (boolean te : new boolean[]{true, false}) {
                for (Bench.Net net : nets) {
                    float forward = (float) c[2];
                    float strafe = (float) c[3];
                    float yaw = (float) c[4];
                    boolean oldV26 = Bench.V26;
                    Bench.V26 = oldV26 || (boolean) c[7];
                    Bench.Result r;
                    try {
                        r = Bench.run(noSlowPool(kind), sx, sy, 0.5, (int) c[5], i -> {
                            Client.Input in = Client.Input.of(forward, strafe, false, false);
                            in.item = true;
                            return in;
                        }, i -> yaw, null, net, te, 7L, cl -> {
                            cl.vanilla = true;
                            cl.cheatNoSlow = cheat;
                        }, null);
                    } finally {
                        Bench.V26 = oldV26;
                    }
                    runs++;
                    noslow += r.flags.getOrDefault("noslow", 0);
                    r.flags.forEach((k, v) -> {
                        if (!k.equals("noslow")) {
                            others.merge(k, v, Integer::sum);
                        }
                    });
                    for (String m : r.messages) {
                        if (m.startsWith("noslow")) {
                            if (m.contains("liquid")) {
                                inLiquid++;
                            }
                            if (first == null) {
                                first = m;
                            }
                        }
                    }
                }
            }
            dev.prisma.ac.check.movement.NoSlowCheck.testEvents = null;
            String name = "noslow: " + c[0] + " (" + runs + " runs) -> " + noslow + " flags"
                    + (others.isEmpty() ? "" : ", others " + others) + (first == null ? "" : " | " + first)
                    + " | liquid rule: " + liquidTicks[0] + " tick, " + over[0] + " over the limit"
                    + (over[0] == 0 ? "" : String.format(java.util.Locale.ROOT, " (max +%.4f)", worst[0]));
            expect2(name, cheat ? inLiquid > 0 : noslow == 0);
        }
    }

    /**
     * on top of a boat every tick is out of the model ("on top of an entity") and noslow judges it with its
     * fixed walking maximum. Walking with an item in use, vanilla settles at 0.0196 / 0.454 = 0.043 straight and
     * 0.0277 / 0.454 = 0.061 on the diagonal: the old maximum (walkSpeed 0.10 x 0.2 = 0.02) flagged both. NoSlow on
     * the boat stays caught.
     */
    private static void noSlowEntityTop() {
        String[] names = {"eats walking straight (legit)", "eats walking on the diagonal (legit)",
                "NoSlow (0.216)"};
        double[] accel = {0.0196, 0.0277, 0.098};
        for (int i = 0; i < names.length; i++) {
            PlayerData d = fresh();
            MovementContext c = d.getContext();
            long t = 32_000_000L;
            Clock.set(t);
            d.onTickEnd();
            double x = 0.5;
            double v = 0.0;
            for (int k = 0; k < 160; k++) {
                t += 50L;
                Clock.set(t);
                c.usingItem = true;
                c.supportedByBlock = true;
                c.lastSupportedAt = t;
                c.lastEntitySupportAt = t;
                c.sampledAt = t;
                v = v * 0.546 + accel[i];
                x += v;
                d.handleMovement(64.0, x, 0.5, true);
                d.onTickEnd();
            }
            boolean flagged = flags.stream().anyMatch(f -> f.startsWith("noslow:"));
            // speed judges the same ticks with its own item maximum (0.22 x 0.2, no diagonal): shown, not asserted
            long speed = flags.stream().filter(f -> f.startsWith("speed:")).count();
            expect2("noslow: on top of the boat, " + names[i] + (flagged ? " -> " + flags : " (no noslow flag)")
                    + (!flagged && speed > 0 ? ", speed x" + speed : ""), flagged == (i == 2));
        }
    }

    /**
     * 0.12.1: the server's resends after a right click (clicked cell and adjacent cell, Paper handleUseItemOn) are
     * not block changes. Before, an airplace toward one direction exempted itself: the resend of the adjacent cell
     * from the previous placement covered the next one ("block just changed").
     */
    private static void resyncFilter() {
        Clock.set(90_000_000L);
        PlayerData d = fresh();
        // the chain: airplace at (0,64,0) north face -> Paper resends (0,64,0) and (0,64,-1)
        d.expectResync(0, 64, 0);
        d.expectResync(0, 64, -1);
        // the send thread like RotationListener (BLOCK_CHANGE)
        for (int[] c : new int[][]{{0, 64, 0}, {0, 64, -1}}) {
            if (!d.consumeResync(c[0], c[1], c[2])) {
                d.markBlockChange(c[0], c[1], c[2]);
            }
        }
        boolean chainClosed = !d.blockChangedRecently(0, 64, -1, 300L);
        // a real change afterwards (the tick end packet, or another player): counts
        if (!d.consumeResync(0, 64, -1)) {
            d.markBlockChange(0, 64, -1);
        }
        boolean realCounts = d.blockChangedRecently(0, 64, -1, 300L);
        // a resend expected for more than 1 s (server stalled): counts as before
        d.expectResync(5, 64, 5);
        Clock.set(90_000_000L + 1500L);
        if (!d.consumeResync(5, 64, 5)) {
            d.markBlockChange(5, 64, 5);
        }
        boolean lateCounts = d.blockChangedRecently(5, 64, 5, 300L);
        expect2("server resends: the resend of the adjacent cell does not exempt the next placement (chained airplace), "
                + "a real change does, a late resend does", chainClosed && realCounts && lateCounts);
        Clock.release();
    }

    /**
     * 0.12.1: the world as the client sees it (ClientEdits). The dug block is air for the engine until the
     * client has applied the server's confirmation (reply to the PING sent after the confirmation); if the server
     * kept the block and the player was inside it, the snap out is not judged.
     */
    private static void clientEdits() {
        long t0 = 70_000_000L;
        dev.prisma.ac.physics.BlockSource stone = (x, y, z) -> y <= 63 ? dev.prisma.ac.physics.CellInfo.FULL
                : dev.prisma.ac.physics.CellInfo.AIR;
        dev.prisma.ac.physics.CollisionSnapshot w = dev.prisma.ac.physics.CollisionSnapshot.build(stone, 0.5, 64, 0.5,
                t0, null);
        dev.prisma.ac.physics.ClientEdits e = new dev.prisma.ac.physics.ClientEdits();
        e.note(dev.prisma.ac.physics.ClientEdits.BREAK, 0, 63, 0, t0 + 10, 7);
        boolean airBefore = e.apply(w, t0 + 20, false).get(0, 63, 0) == dev.prisma.ac.physics.CellInfo.AIR;
        e.serverAck(7, 40L); // the server confirms; the PING sent afterwards is 40
        e.clientAnswered(39L, t0 + 60);
        boolean airAcked = e.apply(w, t0 + 60, false).get(0, 63, 0) == dev.prisma.ac.physics.CellInfo.AIR;
        e.clientAnswered(40L, t0 + 80);
        boolean solidSynced = e.apply(w, t0 + 80, false).get(0, 63, 0) == dev.prisma.ac.physics.CellInfo.FULL;
        expect2("ClientEdits: dug = air until the client answers the PING after the confirmation, then the server",
                airBefore && airAcked && solidSynced);
        double[] inside = {0.2, 63.4, 0.2, 0.8, 65.2, 0.8};
        double[] above = {0.2, 64.0, 0.2, 0.8, 65.8, 0.8};
        boolean snap = e.revertedInto(w, inside, t0 + 100);
        boolean notAbove = !e.revertedInto(w, above, t0 + 100);
        boolean expired = !e.revertedInto(w, inside, t0 + 80 + 200);
        expect2("ClientEdits: block put back by the server on the player -> the snap is not judged (150 ms; "
                + "nothing on top of the block)", snap && notAbove && expired);
        dev.prisma.ac.physics.CollisionSnapshot broken = dev.prisma.ac.physics.CollisionSnapshot.build(
                (x, y, z) -> x == 0 && y == 63 && z == 0 ? dev.prisma.ac.physics.CellInfo.AIR : stone.cell(x, y, z),
                0.5, 64, 0.5, t0 + 120, w);
        dev.prisma.ac.physics.ClientEdits e2 = new dev.prisma.ac.physics.ClientEdits();
        e2.note(dev.prisma.ac.physics.ClientEdits.BREAK, 0, 63, 0, t0 + 10, 3);
        e2.syncedForTest(3, t0 + 130);
        expect2("ClientEdits: really broken by the server -> no snap to skip",
                !e2.revertedInto(broken, inside, t0 + 140));
        dev.prisma.ac.physics.ClientEdits e3 = new dev.prisma.ac.physics.ClientEdits();
        e3.note(dev.prisma.ac.physics.ClientEdits.PLACE, 0, 64, 0, t0 + 10, 4);
        e3.note(dev.prisma.ac.physics.ClientEdits.MAYBE_BREAK, 1, 63, 0, t0 + 10, 5);
        dev.prisma.ac.physics.CollisionSnapshot certain = e3.apply(w, t0 + 20, false);
        dev.prisma.ac.physics.CollisionSnapshot maybe = e3.apply(w, t0 + 20, true);
        expect2("ClientEdits: placement and dig start only in the alternative world",
                certain == w && maybe.get(0, 64, 0) == dev.prisma.ac.physics.CellInfo.FULL
                        && maybe.get(1, 63, 0) == dev.prisma.ac.physics.CellInfo.AIR && e3.hasMaybe(t0 + 20)
                        && !e3.hasMaybe(t0 + 5000));
    }

    /**
     * 0.12.1: multiaction (LiquidBounce MultiActions). A and B: the server rule "item in use for more than
     * ping + 150 ms". C: the packet sequences of the vanilla client (no cases) against those of the module.
     */
    private static void multiAction() {
        long now = 50_000_000L;
        Clock.set(now);
        // ---- A: hit while using an item
        PlayerData d = fresh();
        dev.prisma.ac.check.combat.MultiActionCheck m = d.getMultiActionCheck();
        boolean first = m.onAttack(true, now - 2000, now - 2000, now, "shield");
        boolean second = m.onAttack(true, now - 2000, now - 2000, now, "shield");
        expect2("multiaction A: hit with the shield raised for 2 s -> cancelled at once", first && second);
        expect("multiaction A: the alert on the second hit", "multiaction", true);
        d = fresh();
        m = d.getMultiActionCheck();
        boolean young = m.onAttack(true, now - 100, now - 100, now, "cooked_beef");
        boolean notSeen = m.onAttack(true, 0L, now - 5000, now, "cooked_beef");
        boolean freshUse = m.onAttack(true, now - 5000, now - 120, now, "cooked_beef");
        boolean notUsing = m.onAttack(false, 0L, now - 5000, now, "");
        boolean spear = m.onAttack(true, now - 2000, now - 2000, now, "iron_spear");
        boolean spear2 = m.onAttack(true, now - 2000, now - 2000, now, "netherite_spear");
        expect2("multiaction A: use just started (ping+150 ms), use not seen yet, recent USE_ITEM, "
                + "nothing in use, spear charging -> nothing", !young && !notSeen && !freshUse && !notUsing && !spear
                && !spear2);
        expect("multiaction A: no alert on the honest ones", "multiaction", false);
        // ---- B: digging while using an item (alert only)
        d = fresh();
        m = d.getMultiActionCheck();
        m.onDigStart(true, now - 3000, now - 3000, now, "golden_apple");
        m.onDigStart(true, now - 3000, now - 3000, now, "golden_apple");
        expect("multiaction B: two digs while eating an apple for 3 s", "multiaction", true);
        d = fresh();
        d.getMultiActionCheck().onDigStart(true, now - 50, now - 50, now, "golden_apple");
        d.getMultiActionCheck().onDigStart(false, 0L, now - 50, now, "");
        expect("multiaction B: dig right after the use started, or with no use -> nothing", "multiaction", false);

        // ---- C: packets per tick (client 1.21.2+). Each string is a tick: S start, A abort, F stop,
        // w swing, P placement, U use in air, E hit on an entity, I right click on an entity
        String[][] vanilla = {
                {"Sw", "", "P"},                                     // block broken on the first hit, then places
                {"Sw", "Sw", "P"},                                   // breaks two blocks in a row on the first hit
                {"Sw", "w", "w", "w", "w", "Fw", "w", "P"},          // digs 5 ticks, finishes, places
                {"Sw", "w", "w", "A", "P"},                          // releases the key (ABORT), places
                {"Sw", "w", "w", "", "P"},                           // the block disappears (no swing), places
                {"Sw", "w", "Ew", "w", "P"},                         // hits an entity while digging
                {"Sw", "w", "ASw", "P"},                             // switches block: ABORT + START, places after 1
                {"Sw", "Fw", "w", "w", "U"},                         // finished, delay between blocks (swing), uses
        };
        int vanillaHits = 0;
        for (String[] seq : vanilla) {
            vanillaHits += multiActionTicks(fresh(), seq, false);
        }
        expect2("multiaction C: " + vanilla.length + " vanilla sequences -> no case (" + vanillaHits + ")",
                vanillaHits == 0);
        d = fresh();
        int lb = multiActionTicks(d, new String[]{"Sw", "w", "w", "Pw", "w", "Pw", "w"}, false);
        boolean placingBlocked = d.getMitigation().isPlacingBlocked(Clock.millis());
        expect2("multiaction C: places while digging (PLACING_WHILE_BREAKING) -> 2 cases, placements cancelled (" + lb
                + ")", lb == 2 && placingBlocked);
        expect("multiaction C: alert on the second placement while digging", "multiaction", true);
        d = fresh();
        int lb2 = multiActionTicks(d, new String[]{"Sw", "w", "IIw"}, false);
        expect2("multiaction C: right click on an entity while digging (INTERACT_AT + INTERACT) -> both "
                + "cancelled (" + lb2 + ")", lb2 == 2);
        expect("multiaction C: ...but it is a single case (no alert)", "multiaction", false);
        d = fresh();
        d.getContext().creative = true;
        int creative = multiActionTicks(d, new String[]{"Sw", "w", "w", "P"}, false);
        PlayerData legacy = fresh();
        int noTickEnd = multiActionTicks(legacy, new String[]{"Sw", "w", "w", "P"}, true);
        expect2("multiaction C: creative and clients without tick end -> nothing (" + creative + ", " + noTickEnd + ")",
                creative == 0 && noTickEnd == 0);
        Clock.release();
    }

    /** C: sends the ticks (see multiAction) and counts the placements/uses judged impossible. */
    private static int multiActionTicks(PlayerData d, String[] ticks, boolean noTickEnd) {
        dev.prisma.ac.check.combat.MultiActionCheck m = d.getMultiActionCheck();
        if (!noTickEnd) {
            d.onTickEnd(); // the client sends the tick end (1.21.2+)
        }
        int hits = 0;
        for (String tick : ticks) {
            for (char c : tick.toCharArray()) {
                switch (c) {
                    case 'S' -> m.onDigPacket(true);
                    case 'A', 'F' -> m.onDigPacket(false);
                    case 'w' -> m.onSwing();
                    case 'E' -> m.onEntityAttack();
                    case 'P' -> hits += m.onUse("piazzamento") ? 1 : 0;
                    case 'U' -> hits += m.onUse("uso di un oggetto") ? 1 : 0;
                    case 'I' -> hits += m.onUse("click destro su un'entita'") ? 1 : 0;
                    default -> throw new IllegalArgumentException(tick);
                }
            }
            if (!noTickEnd) {
                d.onTickEnd();
            }
        }
        return hits;
    }

    /**
     * 0.12.1: abortbreaking (LiquidBounce AbortBreaking). The packets of each client tick: S start, A abort, F stop
     * (of the same block), w swing, E hit on an entity, r rotation that moves, L slot change. The vanilla
     * sequences (from MultiPlayerGameMode and Minecraft.continueAttack) never flag, the module's do.
     */
    private static void abortBreaking() {
        long now = 51_000_000L;
        Clock.set(now);
        java.util.List<String[]> vanilla = new java.util.ArrayList<>();
        vanilla.add(ticks("Sww", "w", "w", "w", "w", "Fw"));                       // digs 5 ticks and breaks
        vanilla.add(ticks("Sww", "w", "w", "w", "A"));                             // releases the key: ABORT
        vanilla.add(ticks("Sww", "w", "w", "w", "EwA"));                           // hits an entity: ABORT in the same tick
        vanilla.add(ticks("Sww", "wr", "wr", "wr", "wr", "Fwr"));                  // turns while digging, never pauses
        vanilla.add(ticks("Sww", "w", "w", "w", "ASww", "w", "w", "w", "Fw"));     // aims at another block: ABORT + START
        vanilla.add(concat(ticks("Sww", "w", "w", "w"), repeat("", 30), ticks("ww", "w", "Fw"))); // chat open, still view
        vanilla.add(concat(ticks("Sww", "w", "w", "w"), repeat("r", 10), ticks("w", "w", "Fw"))); // click in the air: 10 ticks
        vanilla.add(concat(ticks("Sww", "w", "w", "w", "L"), repeat("r", 20), ticks("Lw", "w", "Fw"))); // spear in hand
        vanilla.add(ticks("Sw", "Ew", "", "", "Ew", "", "Ew"));                    // block broken on the first hit, then fights
        vanilla.add(ticks("Sw", "w", "", "Ew", "Ew"));                             // click in the air after the first hit
        int vanillaFlags = 0;
        for (String[] seq : vanilla) {
            abortTicks(fresh(), seq);
            vanillaFlags += flags.stream().anyMatch(f -> f.startsWith("abortbreaking:")) ? 1 : 0;
        }
        expect2("abortbreaking: " + vanilla.size() + " vanilla sequences -> no flag (" + vanillaFlags + ")",
                vanillaFlags == 0);
        // A: pause looking around, resumes and finishes without START (twice: alert on the second)
        PlayerData d = fresh();
        String[] resume = concat(ticks("Sww", "w", "w", "w", "w"), repeat("r", 20), ticks("w", "w", "w", "Fw"));
        abortTicks(d, resume);
        expect("abortbreaking A: first dig resumed after 20 ticks looking elsewhere -> one case", "abortbreaking", false);
        abortTicks(d, resume);
        expect("abortbreaking A: the alert on the second", "abortbreaking", true);
        boolean blocked = d.getMitigation().isBreakingBlocked(Clock.millis());
        expect2("abortbreaking A: breaks cancelled after the alert", blocked);
        // B: dig the bed, hit the enemy twice, no ABORT
        abortTicks(fresh(), ticks("Sww", "w", "w", "w", "w", "Ew", "", "", "Ew"));
        expect("abortbreaking B: two hits with the dig open, without ABORT", "abortbreaking", true);
        // B with the spear in hand: continueAttack does nothing, no ABORT in vanilla either
        d = fresh();
        d.getContext().heldSpear = true;
        abortTicks(d, ticks("Sww", "w", "w", "w", "w", "Ew", "", "", "Ew"));
        d.getContext().heldSpear = false;
        expect("abortbreaking B: with the spear in hand -> nothing", "abortbreaking", false);
        // creative and clients without tick end are not judged
        d = fresh();
        d.getContext().creative = true;
        abortTicks(d, concat(resume, resume, ticks("Sww", "w", "w", "w", "Ew", "Ew")));
        PlayerData legacy = fresh();
        abortTicks(legacy, concat(resume, resume), true);
        expect("abortbreaking: creative and clients without tick end -> nothing", "abortbreaking", false);
        abortBreakingModeChange(now, resume);
        Clock.release();
    }

    /**
     * in creative (and spectator: {@code creative} holds both) the vanilla client breaks on START and is
     * never "destroying", so it never sends ABORT or STOP. {@code creative} is sampled on the main thread every 2
     * ticks, so on the network thread it can be late or early on the client.
     */
    private static void abortBreakingModeChange(long now, String[] resume) {
        // the key held in creative: a START every 6 ticks, a swing each tick, never ABORT or STOP
        String[] creativeDig = concat(ticks("Sw", "w", "w", "w", "w", "w"), ticks("Sw", "w", "w", "w", "w", "w"),
                ticks("Sw", "w", "w", "w"));
        // back in survival: fights (two hits are enough for B) and comes back to the same block after a pause
        String[] fightAndStop = concat(ticks("Ew", "", "", "Ew", "", "Ew"), repeat("r", 20), ticks("w", "w", "Fw"));
        // digs in creative, then survival: nothing stays open
        Clock.set(now);
        PlayerData d = fresh();
        d.getContext().creative = true;
        abortTicks(d, creativeDig);
        d.getContext().creative = false;
        abortTicks(d, ticks("", ""));
        Clock.set(now + 1_000L);
        abortTicks(d, fightAndStop);
        expect("abortbreaking: digs in creative, back to survival, hits and STOP -> nothing", "abortbreaking",
                false);
        // the sample late: the client already in creative, its START followed as a survival dig; a hit before the
        // sample (it comes at most 2 ticks after the change, the START at least a ping after it) finds the dig
        // not yet confirmed (3 ticks) and closes it, so B does not judge
        Clock.set(now);
        d = fresh();
        abortTicks(d, ticks("Sw", "w", "Ew"));
        d.getContext().creative = true;
        abortTicks(d, concat(ticks("Ew", "w", "Ew"), creativeDig));
        d.getContext().creative = false;
        abortTicks(d, ticks("", ""));
        Clock.set(now + 1_000L);
        abortTicks(d, fightAndStop);
        expect("abortbreaking: START in creative seen as survival, hit before the sample -> nothing",
                "abortbreaking", false);
        // the sample early: the sampler already says survival, the client still digs in creative for a ping
        Clock.set(now);
        d = fresh();
        d.getContext().creative = true;
        abortTicks(d, creativeDig);
        d.getContext().creative = false;
        Clock.set(now + 100L);
        abortTicks(d, creativeDig);
        Clock.set(now + 1_000L);
        abortTicks(d, fightAndStop);
        expect("abortbreaking: survival sampled before the client, creative STARTs -> nothing", "abortbreaking",
                false);
        // after creative -> survival and the 300 ms, the module is still caught: A on the second resume, B
        Clock.set(now);
        d = fresh();
        d.getContext().creative = true;
        abortTicks(d, creativeDig);
        d.getContext().creative = false;
        abortTicks(d, ticks("", ""));
        Clock.set(now + 1_000L);
        abortTicks(d, resume);
        abortTicks(d, resume);
        expect("abortbreaking A: after creative -> survival, still caught", "abortbreaking", true);
        Clock.set(now);
        d = fresh();
        d.getContext().creative = true;
        abortTicks(d, creativeDig);
        d.getContext().creative = false;
        abortTicks(d, ticks("", ""));
        Clock.set(now + 1_000L);
        abortTicks(d, ticks("Sww", "w", "w", "w", "w", "Ew", "", "", "Ew"));
        expect("abortbreaking B: after creative -> survival, still caught", "abortbreaking", true);
    }

    /**
     * 0.12.1: vehicleonehit (LiquidBounce VehicleOneHit: 1 + 19 hits on a boat in one tick). Each tick is
     * {gap ms since the previous tick end, hits on the target}. The vanilla client turns into hits only the clicks
     * queued since the previous tick: normal, drag and 100 CPS clicking, client freezes with the clicks of the whole
     * freeze in one tick, a previous tick delivered late. None flags; the module's bursts do.
     */
    private static void vehicleOneHit() {
        final int boat = 500;
        final int zombie = 501;
        java.util.List<long[][]> vanilla = new java.util.ArrayList<>();
        vanilla.add(vehicleRun(100, 50, t -> t % 2 == 0 ? 1 : 0));                 // 10 CPS
        vanilla.add(vehicleRun(100, 50, t -> t % 3 == 0 ? 3 : 2));                 // drag click 40-50 CPS
        vanilla.add(vehicleRun(40, 50, t -> 5));                                    // 100 CPS, above any human
        vanilla.add(concat2(vehicleRun(5, 50, t -> 1), new long[][]{{1000, 15}},   // 1 s freeze at 15 CPS,
                vehicleRun(9, 0, t -> 0), vehicleRun(5, 50, t -> 1)));              // then the catch-up ticks
        vanilla.add(concat2(vehicleRun(5, 50, t -> 2), new long[][]{{300, 12}}, vehicleRun(5, 50, t -> 2))); // 300 ms + drag
        vanilla.add(concat2(vehicleRun(5, 50, t -> 1), new long[][]{{2, 4}}, vehicleRun(5, 50, t -> 1)));    // previous tick late
        int vanillaFlags = 0;
        int vanillaCancelled = 0;
        int vanillaHits = 0;
        for (long[][] run : vanilla) {
            PlayerData d = fresh();
            int[] r = vehicleTicks(d, boat, run, false);
            vanillaFlags += flags.stream().anyMatch(f -> f.startsWith("vehicleonehit:")) ? 1 : 0;
            vanillaHits += r[0];
            vanillaCancelled += r[1];
        }
        expect2("vehicleonehit: " + vanilla.size() + " vanilla sequences (10-100 CPS, freeze 1 s, late tick) -> no flag ("
                + vanillaFlags + "; hits past the first of the tick cancelled " + vanillaCancelled + "/" + vanillaHits + ")",
                vanillaFlags == 0);
        // The module: 20 hits per click, one click every 10 ticks
        java.util.function.LongFunction<long[][]> module = gap -> concat2(vehicleRun(9, 50, t -> 0),
                new long[][]{{gap, 20}}, vehicleRun(9, 50, t -> 0), new long[][]{{gap, 20}});
        PlayerData d = fresh();
        int[] r = vehicleTicks(d, boat, module.apply(50L), false);
        expect("vehicleonehit A: two clicks with VehicleOneHit (20 hits in the tick) -> alert", "vehicleonehit", true);
        expect2("vehicleonehit: of the module's 40 hits 1 per click goes through (" + (r[0] - r[1]) + ")", r[0] - r[1] == 2);
        expect2("vehicleonehit: hits blocked after the alert", d.areAttacksBlocked());
        // a single burst: one case, no alert yet (maxBuffer 1.0)
        d = fresh();
        vehicleTicks(d, boat, concat2(vehicleRun(5, 50, t -> 0), new long[][]{{50, 20}}), false);
        expect("vehicleonehit A: a single burst -> one case, no alert", "vehicleonehit", false);
        // tick before delayed by the network: 120 ms gap still leaves 20 above the 18 allowed
        vehicleTicks(fresh(), boat, module.apply(120L), false);
        expect("vehicleonehit A: burst after a 120 ms tick -> alert", "vehicleonehit", true);
        // not a vehicle, or no tick end: not judged and nothing cancelled
        d = fresh();
        r = vehicleTicks(d, zombie, module.apply(50L), false);
        boolean zombieClean = r[1] == 0;
        r = vehicleTicks(fresh(), boat, module.apply(50L), true);
        expect("vehicleonehit: burst on a zombie and client without tick end -> nothing", "vehicleonehit", false);
        expect2("vehicleonehit: no hit cancelled in those cases", zombieClean && r[1] == 0);
        // the boat is destroyed, or the client respawns: that id is no longer a vehicle
        d = fresh();
        d.getVehicleOneHitCheck().onEntitySpawn(boat, "oak_boat");
        d.getVehicleOneHitCheck().onEntityDestroy(new int[]{boat});
        boolean destroyed = !d.getVehicleOneHitCheck().isVehicle(boat);
        d.getVehicleOneHitCheck().onEntitySpawn(boat, "chest_minecart");
        d.getVehicleOneHitCheck().onRespawn();
        expect2("vehicleonehit: boat destroyed / respawn -> the id is no longer a vehicle",
                destroyed && !d.getVehicleOneHitCheck().isVehicle(boat));
        check("vehicleonehit: types (boats, rafts, minecarts yes, the rest no)",
                dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("oak_boat")
                        && dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("bamboo_chest_raft")
                        && dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("hopper_minecart")
                        && dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("MINECART")
                        && !dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("zombie")
                        && !dev.prisma.ac.check.combat.VehicleOneHitCheck.isVehicleType("end_crystal"), "");
        Clock.release();
    }

    /** {@code n} ticks of {@code gapMs} each, hits given by the tick index. */
    private static long[][] vehicleRun(int n, long gapMs, java.util.function.IntUnaryOperator hits) {
        long[][] out = new long[n][];
        for (int t = 0; t < n; t++) {
            out[t] = new long[]{gapMs, hits.applyAsInt(t)};
        }
        return out;
    }

    private static long[][] concat2(long[][]... parts) {
        java.util.List<long[]> out = new java.util.ArrayList<>();
        for (long[][] part : parts) {
            out.addAll(java.util.Arrays.asList(part));
        }
        return out.toArray(new long[0][]);
    }

    /**
     * Sends the ticks to vehicleonehit: {@code target} spawned as a boat (or a zombie for any other id). The hits
     * arrive {@code gap} ms after the previous tick end, the tick end 1 ms later.
     *
     * @return {hits sent, hits cancelled}
     */
    private static int[] vehicleTicks(PlayerData d, int target, long[][] ticks, boolean noTickEnd) {
        dev.prisma.ac.check.combat.VehicleOneHitCheck c = d.getVehicleOneHitCheck();
        c.onEntitySpawn(target, target == 500 ? "oak_boat" : "zombie");
        long now = 52_000_000L;
        Clock.set(now);
        if (!noTickEnd) {
            d.onTickEnd();
        }
        int sent = 0;
        int cancelled = 0;
        for (long[] tick : ticks) {
            now += tick[0];
            Clock.set(now);
            for (int i = 0; i < tick[1]; i++) {
                sent++;
                if (c.onAttackPacket(target)) {
                    cancelled++;
                }
            }
            now += 1;
            Clock.set(now);
            if (!noTickEnd) {
                d.onTickEnd();
            }
        }
        return new int[]{sent, cancelled};
    }

    private static String[] ticks(String... ticks) {
        return ticks;
    }

    private static String[] repeat(String tick, int n) {
        String[] out = new String[n];
        java.util.Arrays.fill(out, tick);
        return out;
    }

    private static String[] concat(String[]... parts) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String[] part : parts) {
            out.addAll(java.util.Arrays.asList(part));
        }
        return out.toArray(new String[0]);
    }

    /** Sends the ticks (see abortBreaking). */
    private static void abortTicks(PlayerData d, String[] ticks) {
        abortTicks(d, ticks, false);
    }

    private static void abortTicks(PlayerData d, String[] ticks, boolean noTickEnd) {
        dev.prisma.ac.check.world.AbortBreakingCheck c = d.getAbortBreakingCheck();
        if (!noTickEnd) {
            d.onTickEnd(); // the client sends the tick end (1.21.2+)
        }
        float yaw = 0f;
        for (String tick : ticks) {
            for (char ch : tick.toCharArray()) {
                switch (ch) {
                    case 'S' -> c.onDig("START_DIGGING", 4, 64, 4);
                    case 'A' -> c.onDig("CANCELLED_DIGGING", 4, 64, 4);
                    case 'F' -> c.onDig("FINISHED_DIGGING", 4, 64, 4);
                    case 'w' -> c.onSwing();
                    case 'E' -> c.onEntityAttack();
                    case 'L' -> c.onSlotChange();
                    case 'r' -> {
                        float from = yaw;
                        yaw += 7.5f;
                        c.onRotation(new dev.prisma.ac.data.RotationUpdate(d, new Vec2f(from, 10f), new Vec2f(yaw, 12f)));
                    }
                    default -> throw new IllegalArgumentException(tick);
                }
            }
            if (!noTickEnd) {
                d.onTickEnd();
            }
        }
    }

    private static boolean gate(PlayerData d, float fromYaw, float fromPitch, float toYaw, float toPitch, double quantum) {
        return dev.prisma.ac.check.aim.ScaffoldReset.matches(
                new dev.prisma.ac.data.RotationUpdate(d, new Vec2f(fromYaw, fromPitch), new Vec2f(toYaw, toPitch)),
                quantum, 3.0, 44.0);
    }

    /**
     * 0.12.1: the scaffold gate, directly: table of {@code ScaffoldReset.matches}: outbound, return, pitch and turn
     * below threshold, tolerance with known and unknown quantum.
     */
    private static void scaffoldGate() {
        PlayerData d = fresh();
        expect2("scaffold gate: lands on 90.0 with pitch 80 (outbound)", gate(d, 37f, 20f, 90.0f, 80f, 0.15));
        expect2("scaffold gate: leaves 90.0 with pitch 80 (return)", gate(d, 90.0f, 80f, 37f, 20f, 0.15));
        expect2("scaffold gate: 0.2 degrees off the grid is not a reset", !gate(d, 37f, 20f, 89.8f, 80f, 0.15));
        expect2("scaffold gate: unknown quantum, tolerance 0.1: 90.05 yes, 89.8 no",
                gate(d, 37f, 20f, 90.05f, 80f, 0.0) && !gate(d, 37f, 20f, 89.8f, 80f, 0.0));
        expect2("scaffold gate: pitch 43.9 (below 44) is not a reset, neither outbound nor return",
                !gate(d, 37f, 20f, 90.0f, 43.9f, 0.15) && !gate(d, 90.0f, 43.9f, 37f, 20f, 0.15));
        expect2("scaffold gate: 2.9 degree turn (below 3) is not a reset", !gate(d, 87.1f, 80f, 90.0f, 80f, 0.15));
        expect2("scaffold gate: a normal aim turn is not a reset", !gate(d, 37f, 20f, 38.2f, 21f, 0.15));
        expect2("scaffold gate: negative multiple of 45 (-135.0) with pitch 60", gate(d, -100f, 20f, -135.0f, 60f, 0.15));
    }

    /**
     * 0.12.1: the entity replica follows mobs at any distance (before: only those that appeared within 32
     * blocks, forgotten beyond 48), distant ones sleep, and a mob without a known size is not judged.
     */
    private static void mobReplica() {
        long clock = 50_000_000L;
        Clock.set(clock);
        dev.prisma.ac.data.ClientEntityView view = new dev.prisma.ac.data.ClientEntityView();
        view.setViewer(0.0, 0.0);
        long seq = 1;
        // a zombie appears at 70 blocks (server tracking range) and walks toward the player
        int zombie = 900;
        double x = 70.0;
        // the same replica without the player's position never puts anything to sleep: it is the exact reference
        dev.prisma.ac.data.ClientEntityView ref = new dev.prisma.ac.data.ClientEntityView();
        view.onSpawn(zombie, x, 64.0, 0.0, seq, false);
        ref.onSpawn(zombie, x, 64.0, 0.0, seq, false);
        view.onAck(++seq);
        ref.onAck(seq);
        view.onClientTick();
        ref.onClientTick();
        expect2("mob: a zombie that appeared at 70 blocks is followed (asleep)",
                view.isTracked(zombie) && view.isDormant(zombie) && view.displayCenter(zombie) == null);
        boolean seenWhileFar = false;
        int ticksNear = 0;
        boolean judgedNear = false;
        for (int i = 0; i < 400 && x > 3.0; i++) {
            clock += 50L;
            Clock.set(clock);
            x -= 0.25;
            view.onRelativeMove(zombie, -0.25, 0.0, 0.0, seq);
            ref.onRelativeMove(zombie, -0.25, 0.0, 0.0, seq);
            view.onAck(++seq);
            ref.onAck(seq);
            if (x > 44.0 && view.displayCenter(zombie) != null) {
                seenWhileFar = true;
            }
            if (x < 38.0) {
                ticksNear++;
                if (ticksNear > 12 && view.displayCenter(zombie) != null) {
                    judgedNear = true;
                }
            }
            view.onClientTick();
            ref.onClientTick();
        }
        expect2("mob: far away costs nothing (no position shown beyond 44 blocks)", !seenWhileFar);
        double[] shown = view.displayCenter(zombie);
        double[] exact = ref.displayCenter(zombie);
        expect2("mob: once at 3 blocks it is where the client draws it, equal to a replica never put to sleep (x "
                        + (shown == null ? "?" : String.format("%.3f", shown[0])) + " vs "
                        + (exact == null ? "?" : String.format("%.3f", exact[0])) + ")",
                judgedNear && shown != null && exact != null && Math.abs(shown[0] - exact[0]) < 1e-6
                        && Math.abs(shown[4] - exact[4]) < 1e-6);
        expect2("mob: without the server's size it does not enter the judged hitboxes (triggerbot, reach B, backtrack)",
                !view.candidates().containsKey(zombie) && view.boxDims(zombie) == null);
        dev.prisma.ac.data.ClientEntityView.noteMobDimensions(zombie, 0.6, 1.95, clock);
        java.util.List<double[]> boxes = view.candidates().get(zombie);
        expect2("mob: with the real size (0.6 x 1.95) it enters, 1.95 tall and not a player's 1.8",
                boxes != null && !boxes.isEmpty() && Math.abs(boxes.get(0)[4] - boxes.get(0)[1] - 1.95) < 1e-9);
        // spider: 1.4 wide, 0.9 tall; the old fallback 0.6 x 1.8 was narrower (honest hit at the edge = outside)
        int spider = 901;
        view.onSpawn(spider, 2.0, 64.0, 2.0, seq, false);
        view.onAck(++seq);
        view.onClientTick();
        dev.prisma.ac.data.ClientEntityView.noteMobDimensions(spider, 1.4, 0.9, clock);
        double[] sd = view.boxDims(spider);
        expect2("mob: the spider has its own box (1.4 x 0.9), not a player's",
                sd != null && sd[0] == 1.4 && sd[1] == 0.9);
        // a player without a known size stays at 0.6 x 1.8 as before
        view.onSpawn(902, 1.0, 64.0, 1.0, seq);
        double[] pd = view.boxDims(902);
        expect2("player without a size: 0.6 x 1.8 as before", pd != null && pd[0] == 0.6 && pd[1] == 1.8);
        // safety cap: beyond MAX_MOBS new DISTANT ones are ignored, nearby ones are not
        dev.prisma.ac.data.ClientEntityView farm = new dev.prisma.ac.data.ClientEntityView();
        farm.setViewer(0.0, 0.0);
        for (int i = 0; i < dev.prisma.ac.data.ClientEntityView.MAX_MOBS + 50; i++) {
            farm.onSpawn(10_000 + i, 60.0 + i * 0.01, 64.0, 0.0, 1, false);
        }
        farm.onSpawn(20_000, 3.0, 64.0, 0.0, 1, false);
        expect2("mob: huge farm, cap at " + dev.prisma.ac.data.ClientEntityView.MAX_MOBS
                        + " distant mobs, but the nearby mob is followed anyway",
                farm.mobCount() == dev.prisma.ac.data.ClientEntityView.MAX_MOBS + 1 && farm.isTracked(20_000));
        farm.onDestroy(new int[]{20_000, 10_000});
        expect2("mob: DESTROY lowers the count", farm.mobCount() == dev.prisma.ac.data.ClientEntityView.MAX_MOBS - 1);
        dev.prisma.ac.data.ClientEntityView.MOB_DIMENSIONS.remove(zombie);
        dev.prisma.ac.data.ClientEntityView.MOB_DIMENSIONS.remove(spider);
    }

    /**
     * the player closest to the crosshair within a distance (who the aim checks will look at when no hit
     * has been given yet) and the columns the recorder writes for it. Only real players the main thread marked as
     * engageable: not a vanished one, not an NPC (no sampled size), not a mob, not one beyond the distance.
     */
    private static void nearCrosshair() {
        Clock.set(52_000_000L);
        double[] eye = {0.0, 65.62, 0.0};
        double[] front = {0.0, 0.0, 1.0};
        double on = dev.prisma.ac.data.ClientEntityView.angleToBox(eye, front,
                new double[]{-0.3, 64.0, 3.7}, new double[]{0.3, 65.8, 4.3});
        double inside = dev.prisma.ac.data.ClientEntityView.angleToBox(eye, front,
                new double[]{-0.3, 64.0, -0.3}, new double[]{0.3, 65.8, 0.3});
        double side = dev.prisma.ac.data.ClientEntityView.angleToBox(eye, front,
                new double[]{3.7, 64.0, 3.7}, new double[]{4.3, 65.8, 4.3});
        double behind = dev.prisma.ac.data.ClientEntityView.angleToBox(eye, front,
                new double[]{-0.3, 64.0, -4.3}, new double[]{0.3, 65.8, -3.7});
        expect2("crosshair: on the box (or inside) the angle is 0, to the side it is the angle to the edge, behind it is over 90"
                        + String.format(" (%.1f, %.1f, %.1f, %.1f)", on, inside, side, behind),
                on == 0.0 && inside == 0.0 && side > 40.0 && side < 43.0 && behind > 90.0);

        dev.prisma.ac.data.ClientEntityView view = new dev.prisma.ac.data.ClientEntityView();
        long now = Clock.millis();
        int ahead = 960;    // in front, 4 blocks
        int aside = 961;    // 45 degrees to the side
        int vanished = 962; // in front, 2 blocks, but the others do not see it
        int npc = 963;      // in front, 3 blocks, a player entity the main thread never sampled
        int far = 964;      // in front, 12 blocks
        int behindId = 965; // in front, 6 blocks: behind the first one
        int mob = 966;      // in front, 1 block
        int sizeless = 967; // a mob in front, 2 blocks, whose size the main thread never sampled
        view.benchShow(ahead, true, 0.0, 64.0, 4.0, 0.0, 64.0, 4.0);
        view.benchShow(aside, true, 4.0, 64.0, 4.0, 4.0, 64.0, 4.0);
        view.benchShow(vanished, true, 0.0, 64.0, 2.0, 0.0, 64.0, 2.0);
        view.benchShow(npc, true, 0.0, 64.0, 3.0, 0.0, 64.0, 3.0);
        view.benchShow(far, true, 0.0, 64.0, 12.0, 0.0, 64.0, 12.0);
        view.benchShow(mob, false, 0.0, 64.0, 1.0, 0.0, 64.0, 1.0);
        dev.prisma.ac.data.ClientEntityView.noteDimensions(ahead, 0.6, 1.8, now, true, true);
        dev.prisma.ac.data.ClientEntityView.noteDimensions(aside, 0.6, 1.8, now, true, true);
        dev.prisma.ac.data.ClientEntityView.noteDimensions(vanished, 0.6, 1.8, now, true, false);
        dev.prisma.ac.data.ClientEntityView.noteDimensions(far, 0.6, 1.8, now, true, true);
        dev.prisma.ac.data.ClientEntityView.noteMobDimensions(mob, 0.6, 1.95, now);
        try {
            double[] n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            expect2("crosshair: among vanish, NPC, mob and a player beyond 8 blocks it picks the real player in front"
                            + (n == null ? " (none)" : String.format(" (id %d, %.1f degrees, %.2f blocks, %d near)",
                            (int) n[0], n[1], n[2], (int) n[3])),
                    n != null && (int) n[0] == ahead && n[1] == 0.0 && Math.abs(n[2] - 3.7) < 1.0e-9
                            && (int) n[3] == 2);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], -45.0f, 0.0f, 8.0);
            expect2("crosshair: turning the view it picks the one to the side",
                    n != null && (int) n[0] == aside && n[1] == 0.0 && (int) n[3] == 2);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], -20.0f, 0.0f, 8.0);
            expect2("crosshair: halfway it picks the one closest to the crosshair, with the angle left"
                            + (n == null ? "" : String.format(" (id %d, %.1f degrees)", (int) n[0], n[1])),
                    n != null && (int) n[0] == ahead && n[1] > 10.0 && n[1] < 20.0);
            view.benchShow(behindId, true, 0.0, 64.0, 6.0, 0.0, 64.0, 6.0);
            dev.prisma.ac.data.ClientEntityView.noteDimensions(behindId, 0.6, 1.8, now, true, true);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            expect2("crosshair: two under the crosshair, it picks the one closest to the eyes",
                    n != null && (int) n[0] == ahead && (int) n[3] == 3);
            dev.prisma.ac.data.ClientEntityView.noteDimensions(ahead, 0.6, 1.8, now, true, false);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            expect2("crosshair: the first one disappears (vanish, dead, spectator), it moves to the one behind",
                    n != null && (int) n[0] == behindId && Math.abs(n[2] - 5.7) < 1.0e-9 && (int) n[3] == 2);
            // the two candidates apart: the box holds both
            view.benchShow(aside, true, 1.0, 64.0, 4.0, 4.0, 64.0, 4.0);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], -30.0f, 0.0f, 8.0);
            expect2("crosshair: with the two candidates far apart the box holding both applies",
                    n != null && (int) n[0] == aside && n[1] == 0.0);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 3.0);
            expect2("crosshair: no player within the distance, no target", n == null);

            // the same among the mobs, for the #AIM rows and fixedrange with mobs: 1
            view.benchShow(sizeless, false, 0.0, 64.0, 2.0, 0.0, 64.0, 2.0);
            double[] m = view.nearestMobToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            expect2("crosshair: among the mobs it picks the one with a known size, never a player; among the players it stays the"
                            + " same" + (m == null ? " (none)" : String.format(" (id %d, %.1f degrees, %.2f blocks,"
                            + " %d near)", (int) m[0], m[1], m[2], (int) m[3])),
                    m != null && (int) m[0] == mob && m[1] == 0.0 && Math.abs(m[2] - 0.7) < 1.0e-9 && (int) m[3] == 1
                            && n != null && (int) n[0] == behindId && (int) n[3] == 2
                            && view.nearestMobToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 0.5) == null);
            StringBuilder mobRow = new StringBuilder("#AIM 1");
            dev.prisma.ac.record.AimRecorder.appendNearest(mobRow, true, m,
                    m == null ? null : view.displayCenter((int) m[0]), m == null ? null : view.boxDims((int) m[0]));
            StringBuilder noMob = new StringBuilder("#AIM 1");
            dev.prisma.ac.record.AimRecorder.appendNearest(noMob, false, null, null, null);
            expect2("recorder: columns of the nearby mob, 12 in every case (" + mobRow.substring(6) + ")",
                    mobRow.toString().equals("#AIM 1,1,966,0.0,0.7,0.0,64.0,1.0,0.0,64.0,1.0,0.6,1.95")
                            && noMob.toString().equals("#AIM 1,,,,,,,,,,,,"));

            // the recorder's columns: hitAgo, players, near, angle, distance, 6 positions, width, height
            StringBuilder none = new StringBuilder("#AIM 1");
            dev.prisma.ac.record.AimRecorder.appendNear(none, -1L, false, null, null, null);
            StringBuilder alone = new StringBuilder("#AIM 1");
            dev.prisma.ac.record.AimRecorder.appendNear(alone, 250L, true, null, null, null);
            n = view.nearestToCrosshair(eye[0], eye[1], eye[2], 0.0f, 0.0f, 8.0);
            StringBuilder with = new StringBuilder("#AIM 1");
            dev.prisma.ac.record.AimRecorder.appendNear(with, -1L, true, n,
                    n == null ? null : view.displayCenter((int) n[0]), n == null ? null : view.boxDims((int) n[0]));
            expect2("recorder: columns of the nearby player, 13 in every case (" + with.substring(6) + ")",
                    none.toString().equals("#AIM 1,,,,,,,,,,,,,")
                            && alone.toString().equals("#AIM 1,250,0,,,,,,,,,,,")
                            && with.toString().equals("#AIM 1,,2,965,0.0,5.7,0.0,64.0,6.0,0.0,64.0,6.0,0.6,1.8"));
        } finally {
            for (int id = ahead; id <= sizeless; id++) {
                dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(id);
            }
            dev.prisma.ac.data.ClientEntityView.MOB_DIMENSIONS.remove(mob);
            dev.prisma.ac.data.ClientEntityView.MOB_DIMENSIONS.remove(sizeless);
        }
    }

    /**
     * the #AIM rows got 13 more columns at the end. A recording made before (15 columns) must read as it
     * always did, and the same ticks with the new columns after them must read the same, with both readers of the
     * bench ({@link Traccia#readTicks} and {@link AssistLab#read}). Then 12 more for the mob closest to
     * the crosshair, after the click.
     */
    private static void oldAimRows() {
        String rotationHeader = "tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,sensLocked,sensPercent,"
                + "targetAngle,replica";
        String aimHeader = "#AIM tick,target,eyeX,eyeY,eyeZ,earlyX,earlyY,earlyZ,lateX,lateY,lateZ,width,height,"
                + "yaw,pitch";
        // a tick before the first hit (no target drawn), one in combat, one without a rotation row
        String[] rotation = {"1,10.5,-3.25,0.5,-0.25,true,false,false,,,", "2,12.0,-3.0,1.5,0.25,true,true,false,,4.2,",
                null};
        String[] aim = {"#AIM 1,0,0.5,65.62,0.5,,,,,,,,,10.5,-3.25",
                "#AIM 2,77,0.5,65.62,0.5,0.1,64.0,4.0,0.2,64.0,4.1,0.6,1.8,12.0,-3.0",
                "#AIM 2,77,0.6,65.62,0.5,0.3,64.0,4.2,0.4,64.0,4.3,0.6,1.8,12.0,-3.0"};
        // the new columns as the recorder writes them: nothing known, a player near, nobody near
        StringBuilder[] more = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        dev.prisma.ac.record.AimRecorder.appendNear(more[0], -1L, false, null, null, null);
        dev.prisma.ac.record.AimRecorder.appendNear(more[1], 250L, true, new double[]{965, 0.0, 5.7, 2},
                new double[]{0.0, 64.0, 6.0, 0.0, 0.0, 64.0, 6.0}, new double[]{0.6, 1.8});
        dev.prisma.ac.record.AimRecorder.appendNear(more[2], 300L, true, null, null, null);
        // after the click: nothing known, a mob near, no mob near
        StringBuilder[] mobs = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        dev.prisma.ac.record.AimRecorder.appendNearest(mobs[0], false, null, null, null);
        dev.prisma.ac.record.AimRecorder.appendNearest(mobs[1], true, new double[]{966, 0.0, 0.7, 1},
                new double[]{0.0, 64.0, 1.0, 0.0, 0.0, 64.0, 1.0}, new double[]{0.6, 1.95});
        dev.prisma.ac.record.AimRecorder.appendNearest(mobs[2], true, null, null, null);
        StringBuilder newest = new StringBuilder(rotationHeader).append('\n')
                .append(dev.prisma.ac.record.RecorderService.AIM_HEADER).append('\n');
        StringBuilder before = new StringBuilder(rotationHeader).append('\n').append(aimHeader).append('\n');
        StringBuilder after = new StringBuilder(rotationHeader).append('\n').append(aimHeader)
                .append(",hitAgo,players,near,nearAngle,nearDistance,nearEarlyX,nearEarlyY,nearEarlyZ,"
                        + "nearLateX,nearLateY,nearLateZ,nearWidth,nearHeight,click\n");
        for (int i = 0; i < aim.length; i++) {
            if (rotation[i] != null) {
                before.append(rotation[i]).append('\n');
                after.append(rotation[i]).append('\n');
                newest.append(rotation[i]).append('\n');
            }
            newest.append(aim[i]).append(more[i]).append(i == 1 ? ",1" : ",0").append(mobs[i]).append('\n');
            before.append(aim[i]).append('\n');
            // the click column: no click, a click, and a row written before the column existed
            after.append(aim[i]).append(more[i]).append(i == 0 ? ",0" : i == 1 ? ",1" : "").append('\n');
        }
        java.nio.file.Path oldCsv = null;
        java.nio.file.Path newCsv = null;
        java.nio.file.Path newestCsv = null;
        try {
            oldCsv = java.nio.file.Files.createTempFile("prisma-aim-old", ".csv");
            newCsv = java.nio.file.Files.createTempFile("prisma-aim-new", ".csv");
            newestCsv = java.nio.file.Files.createTempFile("prisma-aim-mob", ".csv");
            java.nio.file.Files.writeString(oldCsv, before);
            java.nio.file.Files.writeString(newCsv, after);
            java.nio.file.Files.writeString(newestCsv, newest);
            String oldTicks = readAimTicks(oldCsv);
            String newTicks = readAimTicks(newCsv);
            expect2("recorder: an old #AIM row (15 columns) reads as before, with both readers",
                    oldTicks.contains("traccia 0 10.5 -3.25 true false [0.5, 65.62, 0.5] null null 0.0 0.0\n")
                            && oldTicks.contains("traccia 77 12.0 -3.0 true true [0.5, 65.62, 0.5] [0.1, 64.0, 4.0]"
                            + " [0.2, 64.0, 4.1] 0.6 1.8\n")
                            && oldTicks.contains("traccia 77 12.0 -3.0 false true [0.6, 65.62, 0.5] [0.3, 64.0, 4.2]"
                            + " [0.4, 64.0, 4.3] 0.6 1.8\n")
                            && oldTicks.contains("assist 0 10.5 -3.25 0.5 -0.25 false false ")
                            && oldTicks.contains("assist 1 12.0 -3.0 1.5 0.25 true true 0.5 65.62 0.5 0.1 64.0 4.0 1.8\n")
                            && oldTicks.contains("assist 2 12.0 -3.0 0.0 0.0 true true 0.6 65.62 0.5 0.3 64.0 4.2 1.8\n")
                            && oldTicks.split("\n").length == 6);
            expect2("recorder: the same rows with the 13 new columns at the end read the same",
                    more[1].toString().split(",", -1).length == 14 && newTicks.equals(oldTicks));
            List<Traccia.Tick> was = Traccia.readTicks(oldCsv);
            List<Traccia.Tick> now = Traccia.readTicks(newCsv);
            expect2("traccia: from the new columns it reads how long ago the last hit was, the player near the crosshair and"
                            + " the click, from an old recording nothing",
                    was.get(1).hitAgo == -2L && was.get(1).near == 0 && was.get(1).nearLate == null
                            && !was.get(1).click && !now.get(0).click && now.get(1).click && !now.get(2).click
                            && now.get(0).hitAgo == -1L && now.get(0).near == 0
                            && now.get(1).hitAgo == 250L && now.get(1).near == 965
                            && java.util.Arrays.equals(now.get(1).nearEarly, new double[]{0.0, 64.0, 6.0})
                            && java.util.Arrays.equals(now.get(1).nearLate, new double[]{0.0, 64.0, 6.0})
                            && now.get(1).nearWidth == 0.6 && now.get(1).nearHeight == 1.8
                            && now.get(2).hitAgo == 300L && now.get(2).near == 0 && now.get(2).nearLate == null);
            List<Traccia.Tick> last = Traccia.readTicks(newestCsv);
            String row = aim[1].substring(5) + more[1] + ",1" + mobs[1];
            expect2("recorder: with the mob's 12 columns after the click (" + row.split(",", -1).length
                            + " columns like the header) both readers read the same, traccia also reads the mob",
                    dev.prisma.ac.record.RecorderService.AIM_HEADER.substring(5).split(",", -1).length == 41
                            && row.split(",", -1).length == 41 && readAimTicks(newestCsv).equals(oldTicks)
                            && last.get(1).near == 965 && last.get(1).hitAgo == 250L && last.get(1).click
                            && !last.get(2).click && last.get(1).mob == 966
                            && java.util.Arrays.equals(last.get(1).mobEarly, new double[]{0.0, 64.0, 1.0})
                            && java.util.Arrays.equals(last.get(1).mobLate, new double[]{0.0, 64.0, 1.0})
                            && last.get(1).mobWidth == 0.6 && last.get(1).mobHeight == 1.95
                            && last.get(0).mob == 0 && last.get(0).mobLate == null && last.get(2).mob == 0
                            && last.get(2).mobLate == null && now.get(1).mob == 0 && was.get(1).mob == 0);
        } catch (java.io.IOException e) {
            expect2("recorder: old and new #AIM rows (" + e + ")", false);
        } finally {
            for (java.nio.file.Path csv : new java.nio.file.Path[]{oldCsv, newCsv, newestCsv}) {
                if (csv != null) {
                    csv.toFile().delete();
                }
            }
        }
    }

    /**
     * stillsnap judges also before the first hit, against the player closest to the crosshair within
     * {@code engageDistance} blocks; after a hit the target stays the entity hit, as before.
     */
    private static void stillSnapEngage() {
        try {
            int[] near = stillSnapSession(4.0, false);
            int[] far = stillSnapSession(7.0, false);
            int[] fighting = stillSnapSession(4.0, true);
            Traccia.loadSettings("checks:\n  stillsnap:\n    engageDistance: 8.0\n");
            int[] far8 = stillSnapSession(7.0, false);
            Traccia.loadSettings("checks:\n  stillsnap:\n    engageDistance: 0.0\n");
            int[] off = stillSnapSession(4.0, false);
            expect2("stillsnap: never a hit, a player at 4 blocks and ten snaps from standing into its hitbox"
                    + " -> flagged (" + near[0] + " flags, " + near[1] + " ticks judged)", near[0] >= 1 && near[1] > 0);
            expect2("stillsnap: the same with the player at 7 blocks: beyond engageDistance (6) it judges nothing,"
                            + " with engageDistance 8 it flags it (" + far[0] + "/" + far[1] + ", " + far8[0] + "/" + far8[1]
                            + ")",
                    far[0] == 0 && far[1] == 0 && far8[0] >= 1);
            expect2("stillsnap: engageDistance 0 = off, without hits it does not judge (" + off[0] + "/"
                    + off[1] + ")", off[0] == 0 && off[1] == 0);
            expect2("stillsnap: after a hit the target stays the entity hit, even if the snaps end on"
                            + " another player (" + fighting[0] + " flags, " + fighting[1] + " ticks judged)",
                    fighting[0] == 0 && fighting[1] > 0);
        } finally {
            Traccia.loadSettings("checks: {}\n");
        }
    }

    /**
     * 20 seconds standing still with a player in front at {@code distance} blocks: every 2 seconds the view, still
     * at 30 degrees to the side, turns onto its hitbox in one tick with a click, then goes back in five ticks.
     * {@code hitsAnother}: a second player 3 blocks to the side, hit once a second.
     *
     * @return {flags of stillsnap, ticks it judged}
     */
    private static int[] stillSnapSession(double distance, boolean hitsAnother) {
        PlayerData d = fresh();
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        int[] judged = {0};
        dev.prisma.ac.check.combat.StillSnapCheck.testJudged = () -> judged[0]++;
        int front = 970;
        int side = 971;
        long clock = 60_000_000L;
        Clock.set(clock);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(30.0f, 0.0f));
            d.onTickEnd();
            float sent = 30.0f;
            for (int tick = 0; tick < 400; tick++) {
                clock += 50L;
                Clock.set(clock);
                dev.prisma.ac.data.ClientEntityView.noteDimensions(front, 0.6, 1.8, clock, true, true);
                view.benchShow(front, true, 0.0, 64.0, distance, 0.0, 64.0, distance);
                if (hitsAnother) {
                    dev.prisma.ac.data.ClientEntityView.noteDimensions(side, 0.6, 1.8, clock, true, true);
                    view.benchShow(side, true, -3.0, 64.0, 0.0, -3.0, 64.0, 0.0);
                }
                int phase = tick % 40;
                float yaw = phase < 5 ? 6.0f * (phase + 1) : phase < 30 ? 30.0f : 0.0f;
                if (hitsAnother && phase % 20 == 10) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, side));
                    d.handleAttack(side);
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                if (phase == 30) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(64.0, 0.0, 0.0, true);
                if (yaw != sent) {
                    sent = yaw;
                    d.handleRotation(new Vec2f(yaw, 0.0f));
                }
                d.onTickEnd();
            }
        } finally {
            dev.prisma.ac.check.combat.StillSnapCheck.testJudged = null;
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(front);
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(side);
        }
        int snaps = 0;
        for (String flag : flags) {
            snaps += flag.startsWith("stillsnap:") ? 1 : 0;
        }
        return new int[]{snaps, judged[0]};
    }

    /**
     * smartcrit, the hit held back until the first critical tick of a vanilla jump. The aura (always index
     * 0, the crosshair on the target since the jump) is flagged; the human whose hit moves around index 0, the
     * space bar held (index 0 whenever the hit repeats the tick of the previous one, the early hit an attempt with
     * the charge not yet full), the hit that arrives together with the crosshair, the spam clicker (never charged:
     * negative indices only) and the jumps in a cobweb or under a low ceiling (not judged) are not. A target the
     * client may show in two places counts when the crosshair is on one of them.
     */
    private static void smartCrit() {
        int[] robot = smartCritSession(new int[]{7}, false, false, 0);
        int[] human = smartCritSession(new int[]{7, 8, 6, 9, 7, 10, 8, 7, 6, 8}, false, false, 0);
        int[] bhop = smartCritSession(new int[]{8, 8, 7, 8}, false, false, 0, 12);
        int[] late = smartCritSession(new int[]{7}, true, false, 0);
        int[] spam = smartCritSession(new int[]{7}, false, true, 0);
        int[] web = smartCritSession(new int[]{7}, false, false, 1);
        int[] ceiling = smartCritSession(new int[]{7}, false, false, 2);
        int[] split = smartCritSession(new int[]{7}, false, false, 3);
        expect2("smartcrit: 80 jumps, hit always on the first critical tick with the crosshair on the target since the jump"
                        + " -> flagged (" + robot[0] + " flags, " + robot[1] + " attempts, " + robot[2] + " robotic)",
                robot[0] >= 1 && robot[1] == 80 && robot[2] == 80);
        expect2("smartcrit: human, hit between index -1 and +3 (30% at 0) -> never (" + human[0] + " flags, "
                + human[1] + " attempts, " + human[2] + " robotic)", human[0] == 0 && human[1] == 80 && human[2] == 24);
        expect2("smartcrit: space bar held (a jump every 12 ticks), hit 8, 8, 7, 8 ticks after the jump:"
                + " index 0 when it repeats the tick of the hit before, the hit at 7 with the charge not yet full counts"
                + " (index -1) -> never (" + bhop[0] + " flags, " + bhop[1] + " attempts, " + bhop[2] + " robotic)",
                bhop[0] == 0 && bhop[1] == 80 && bhop[2] == 39);
        expect2("smartcrit: index 0 but the crosshair reaches the target one tick before the hit -> not robotic ("
                + late[0] + "/" + late[1] + "/" + late[2] + ")", late[0] == 0 && late[1] == 80 && late[2] == 0);
        expect2("smartcrit: spam click (a swing every 2 ticks), the charge is never full -> attempts with the charge not"
                + " full, negative index, never robotic (" + spam[0] + "/" + spam[1] + "/" + spam[2] + ")",
                spam[0] == 0 && spam[1] == 80 && spam[2] == 0);
        expect2("smartcrit: jumps in a cobweb or under a low ceiling -> not judged (" + web[1] + ", "
                + ceiling[1] + " attempts)", web[0] + ceiling[0] == 0 && web[1] == 0 && ceiling[1] == 0);
        expect2("smartcrit: the target in two possible positions 1.2 blocks apart, the crosshair on only one -> attempts"
                + " counted, flagged (" + split[0] + "/" + split[1] + "/" + split[2] + ")",
                split[0] >= 1 && split[1] == 80 && split[2] == 80);
    }

    private static int[] smartCritSession(int[] offsets, boolean lateAim, boolean spam, int block) {
        return smartCritSession(offsets, lateAim, spam, block, 16);
    }

    /**
     * Eighty vanilla jumps on flat ground, one every {@code cycle} ticks (12 = the space bar held: a jump on the
     * tick after the landing), with a player 2 blocks in front and the attack speed of a sword (one hit at the start
     * opens the fight). The hit of jump j leaves {@code offsets[j % length]} ticks after the jump movement (7 = the
     * first critical tick, index 0); the crosshair follows the target the whole time or, with {@code lateAim}, only
     * from the tick before the hit. {@code spam}: a swing every 2 ticks as well.
     * {@code block}: 1 = in a cobweb, 2 = under a low ceiling, the whole time; 3 = the two positions the client may
     * show (early and late) 1.2 blocks apart, the crosshair on the late one.
     *
     * @return {flags of smartcrit, attempts, robotic attempts}
     */
    private static int[] smartCritSession(int[] offsets, boolean lateAim, boolean spam, int block, int cycle) {
        PlayerData d = fresh();
        MovementContext c = d.getContext();
        c.attrAttackSpeed = 1.6;
        c.inWeb = block == 1;
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        int target = 980;
        long clock = 70_000_000L;
        Clock.set(clock);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(40.0f, 0.0f));
            d.onTickEnd();
            double y = 64.0;
            double vy = 0.0;
            for (long tick = 0; tick < 12 + 80 * cycle + 4; tick++) {
                clock += 50L;
                Clock.set(clock);
                if (block == 2) {
                    c.ceilingAt = clock;
                }
                dev.prisma.ac.data.ClientEntityView.noteDimensions(target, 0.6, 1.8, clock, true, true);
                view.benchShow(target, true, block == 3 ? 1.2 : 0.0, 64.0, 2.0, 0.0, 64.0, 2.0);
                long jump = tick >= 12 ? (tick - 12) / cycle : -1;
                long k = tick >= 12 ? (tick - 12) % cycle : -1;
                boolean jumping = jump >= 0 && jump < 80;
                int offset = jumping ? offsets[(int) (jump % offsets.length)] : -100;
                boolean aim = !lateAim || k >= offset - 1 && k <= offset;
                if (tick == 0 || jumping && k == offset) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, target));
                    d.handleAttack(target);
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                } else if (spam && tick % 2 == 0) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                // the crosshair on the middle of the target, from the eyes before this tick's movement
                float pitch = (float) -Math.toDegrees(Math.atan2(64.9 - (y + 1.62), 2.0));
                if (jumping && k == 0) {
                    vy = 0.42;
                }
                boolean ground = true;
                if (vy != 0.0 || y > 64.0) {
                    double ny = y + vy;
                    if (ny <= 64.0) {
                        ny = 64.0;
                        vy = 0.0;
                    } else {
                        ground = false;
                        vy = (vy - 0.08) * (double) 0.98F;
                    }
                    y = ny;
                }
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(y, 0.0, 0.0, ground);
                d.handleRotation(new Vec2f(aim ? 0.0f : 40.0f, aim ? pitch : 0.0f));
                d.onTickEnd();
            }
        } finally {
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(target);
        }
        int verdicts = 0;
        for (String flag : flags) {
            verdicts += flag.startsWith("smartcrit:") ? 1 : 0;
        }
        int[] stats = d.getSmartCritCheck().getStats();
        return new int[]{verdicts, stats[0], stats[1]};
    }

    /**
     * the session of {@link #stillSnapSession} with the player at 4 blocks, written as a recording and
     * replayed by {@link Traccia#replayAim}. Before the first hit stillsnap counts a tick only with a click: the
     * click column is what lets the bench see those ticks.
     */
    private static void stillSnapReplay() {
        java.nio.file.Path csv = null;
        try {
            csv = java.nio.file.Files.createTempFile("prisma-aim-click", ".csv");
            int[] snaps = new int[2];
            for (int clicks = 0; clicks < 2; clicks++) {
                StringBuilder sb = new StringBuilder("tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,"
                        + "sensLocked,sensPercent,targetAngle,replica\n");
                float sent = 30.0f;
                for (int tick = 0; tick < 400; tick++) {
                    int phase = tick % 40;
                    float yaw = phase < 5 ? 6.0f * (phase + 1) : phase < 30 ? 30.0f : 0.0f;
                    if (yaw != sent) {
                        sb.append(tick + 1).append(',').append(yaw).append(",0.0,").append(yaw - sent)
                                .append(",0.0,true,false,false,,,\n");
                        sent = yaw;
                    }
                    StringBuilder row = new StringBuilder("#AIM ").append(tick + 1)
                            .append(",0,0.0,65.62,0.0,,,,,,,,,").append(yaw).append(",0.0");
                    dev.prisma.ac.record.AimRecorder.appendNear(row, -1L, true,
                            new double[]{970, 0.0, 4.0, 1}, new double[]{0.0, 64.0, 4.0, 0.0, 0.0, 64.0, 4.0},
                            new double[]{0.6, 1.8});
                    sb.append(row).append(',').append(clicks == 1 && phase == 30 ? 1 : 0).append('\n');
                }
                java.nio.file.Files.writeString(csv, sb);
                Integer n = Traccia.replayAim(Traccia.readTicks(csv), new int[1]).get("stillsnap");
                snaps[clicks] = n == null ? 0 : n;
            }
            // one swing per tick at most: a hit already brings its swing, the click of the same tick is that one.
            // Ticks: nothing, a hit with its click, a click that misses, nothing, a second hit, a click that misses
            String[] hitAgo = {"", "0", "50", "100", "20", "70"};
            int[] click = {0, 1, 1, 0, 1, 1};
            StringBuilder hits = new StringBuilder("tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,"
                    + "sensLocked,sensPercent,targetAngle,replica\n");
            for (int i = 0; i < click.length; i++) {
                hits.append("#AIM ").append(i + 1).append(",77,0.0,65.62,0.0,,,,,,,,,30.0,0.0,").append(hitAgo[i])
                        .append(",0,,,,,,,,,,,,").append(click[i]).append('\n');
            }
            java.nio.file.Files.writeString(csv, hits);
            List<Traccia.Tick> hitTicks = Traccia.readTicks(csv);
            Traccia.replayAim(hitTicks, new int[1]);
            expect2("traccia: the click of a tick with a hit is that hit's swing, not an extra one ("
                            + Traccia.replayHits + " hits, " + Traccia.replaySwings + " swings in " + hitTicks.size()
                            + " ticks)",
                    hitTicks.size() == 6 && hitTicks.get(1).click && Traccia.replayHits == 2
                            && Traccia.replaySwings == 4);
            expect2("traccia: a recording without hits with ten snaps from standing onto the nearby player: with the"
                            + " click in the column stillsnap flags them, without the click it does not (" + snaps[1] + ", " + snaps[0]
                            + ")",
                    snaps[1] >= 1 && snaps[0] == 0);
        } catch (java.io.IOException e) {
            expect2("traccia: recording without hits with the click (" + e + ")", false);
        } finally {
            Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
            if (csv != null) {
                csv.toFile().delete();
            }
        }
    }

    /**
     * the #VEHICLE rows of /prisma record. One header, then one row per VEHICLE_MOVE with as many
     * columns as the header; the paddles and the keys are empty when they are not known; and a reader of today's
     * recordings ({@link Traccia#readTicks}) gives the same ticks with those rows in the file.
     */
    private static void vehicleRows() {
        java.nio.file.Path folder = null;
        java.io.File file = null;
        try {
            folder = java.nio.file.Files.createTempDirectory("prisma-vehicle");
            dev.prisma.ac.record.RecorderService recorder = new dev.prisma.ac.record.RecorderService(folder.toFile());
            PlayerData d = fresh();
            MovementContext c = d.getContext();
            recorder.start(d, "unita");
            c.vehicleTypeName = "OAK_BOAT";
            c.vehicleControl = MovementContext.CONTROL_YES;
            c.vehicleGround = "BLUE_ICE";
            c.vehicleMountedAt = Clock.millis() - 5000L;
            c.inputKnown = true;
            c.inputForward = 1.0f;
            c.paddleLeft = true;
            c.paddleRight = false;
            c.paddleFresh = true;
            d.setTransactionPing(42);
            recorder.recordVehicle(d, 10.123456789012345, 64.0, -3.5, 90.5f, 0.0f, true);
            // no STEER_BOAT and no PLAYER_INPUT known: the paddles and the keys stay empty
            c.paddleFresh = false;
            c.inputKnown = false;
            recorder.recordVehicle(d, 10.5, 64.0, -3.5, 91.5f, 0.0f, false);
            file = recorder.stop(d.getUuid());
            List<String> lines = java.nio.file.Files.readAllLines(file.toPath());
            int columns = dev.prisma.ac.record.RecorderService.VEHICLE_HEADER.split(",", -1).length;
            int headers = 0;
            List<String[]> rows = new ArrayList<>();
            for (String line : lines) {
                if (line.equals(dev.prisma.ac.record.RecorderService.VEHICLE_HEADER)) {
                    headers++;
                } else if (line.startsWith("#VEHICLE ")) {
                    rows.add(line.substring(9).split(",", -1));
                }
            }
            boolean shape = headers == 1 && rows.size() == 2 && rows.get(0).length == columns
                    && rows.get(1).length == columns;
            expect2("recorder: one #VEHICLE header and one row per VEHICLE_MOVE, with the columns"
                    + " of the header (" + headers + ", " + rows.size() + " rows, " + columns + " columns)", shape);
            if (shape) {
                String[] a = rows.get(0);
                String[] b = rows.get(1);
                expect2("recorder: #VEHICLE carries the full position, yaw, the tick's paddles, keys, type, block and ping"
                                + " (" + String.join(" ", a) + ")",
                        Double.parseDouble(a[2]) == 10.123456789012345 && a[5].equals("90.5") && a[7].equals("true")
                                && a[8].equals("true") && a[9].equals("false") && a[10].equals("1.0")
                                && a[12].equals("OAK_BOAT") && a[13].equals("1") && a[14].equals("BLUE_ICE")
                                && a[15].isEmpty() && Long.parseLong(a[18]) >= 5000L && a[19].isEmpty()
                                && a[21].equals("42"));
                expect2("recorder: without STEER_BOAT and without known keys the paddle and key columns are empty",
                        b[8].isEmpty() && b[9].isEmpty() && b[10].isEmpty() && b[11].isEmpty()
                                && b[7].equals("false"));
            }
            // today's readers skip the rows they do not know: the same ticks with and without #VEHICLE
            StringBuilder plain = new StringBuilder("tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,"
                    + "sensLocked,sensPercent,targetAngle,replica\n");
            StringBuilder mixed = new StringBuilder(plain);
            mixed.append(dev.prisma.ac.record.RecorderService.VEHICLE_HEADER).append('\n');
            for (int i = 0; i < 6; i++) {
                String rotation = (i + 1) + "," + (30.0f + i) + ",0.0,1.0,0.0,true,false,false,,,\n";
                String aim = "#AIM " + (i + 1) + ",77,0.0,65.62,0.0,,,,,,,,," + (30.0f + i) + ",0.0,,0,,,,,,,,,,,,0\n";
                plain.append(rotation).append(aim);
                String vehicle = shape ? lines.get(lines.size() - 1 - (i & 1)) : "#VEHICLE " + (i + 1);
                mixed.append(rotation).append(vehicle).append('\n').append(aim);
            }
            java.nio.file.Files.writeString(file.toPath(), plain);
            List<Traccia.Tick> before = Traccia.readTicks(file.toPath());
            java.nio.file.Files.writeString(file.toPath(), mixed);
            List<Traccia.Tick> after = Traccia.readTicks(file.toPath());
            boolean same = before != null && after != null && before.size() == 6 && after.size() == 6;
            for (int i = 0; same && i < 6; i++) {
                same = before.get(i).yaw == after.get(i).yaw && before.get(i).rotated == after.get(i).rotated;
            }
            expect2("traccia: with the #VEHICLE rows in between it reads the same ticks as before", same);
        } catch (java.io.IOException e) {
            expect2("recorder: #VEHICLE rows (" + e + ")", false);
        } finally {
            if (file != null) {
                file.delete();
            }
            if (folder != null) {
                new java.io.File(folder.toFile(), "records").delete();
                new java.io.File(folder.toFile(), dev.prisma.ac.record.RecorderService.SALT_FILE).delete();
                folder.toFile().delete();
            }
        }
    }

    /**
     * a /prisma record file names nobody. The file is {@code <label>_<id>_<date>.csv} with an id of 8 hex
     * digits instead of the player name; the same player on the same server always gets the same id, also after a
     * restart (the salt is in a file of the plugin folder, not in records/), another player or another server gets
     * another one; the rows hold neither the name nor the UUID; the bench still reads the start time from the name.
     */
    private static void recordFileName() {
        java.nio.file.Path one = null;
        java.nio.file.Path two = null;
        try {
            one = java.nio.file.Files.createTempDirectory("prisma-record");
            two = java.nio.file.Files.createTempDirectory("prisma-record");
            dev.prisma.ac.record.RecorderService recorder = new dev.prisma.ac.record.RecorderService(one.toFile());
            UUID uuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
            String plainUuid = uuid.toString().replace("-", "");
            PlayerData d = new PlayerData(uuid, "Notch_196");
            java.io.File file = recorder.start(d, "legit");
            String name = file.getName();
            String id = recorder.anonymousId(uuid);
            expect2("recorder: the file is <label>_<8 hex digit id>_<date>.csv (" + name + ")",
                    name.matches("legit_[0-9a-f]{8}_\\d{8}-\\d{6}\\.csv") && name.startsWith("legit_" + id + "_"));
            String lowerName = name.toLowerCase(java.util.Locale.ROOT);
            expect2("recorder: neither the player's name nor UUID in the file name",
                    !lowerName.contains("notch") && !lowerName.contains(plainUuid.substring(0, 8)));
            recorder.record(d, new dev.prisma.ac.data.RotationUpdate(d, new Vec2f(0f, 0f), new Vec2f(12.5f, -3f)));
            recorder.recordInput(d, "input");
            recorder.recordPlace(d, 1, 0.5f, 1.0f, 0.5f, 3, 63, -2, 0);
            recorder.recordVehicle(d, 1.0, 64.0, 2.0, 0.0f, 0.0f, true);
            recorder.stop(uuid);
            String text = java.nio.file.Files.readString(file.toPath()).toLowerCase(java.util.Locale.ROOT);
            expect2("recorder: neither the player's name nor UUID in the rows",
                    text.lines().count() >= 8 && !text.contains("notch") && !text.contains(uuid.toString())
                            && !text.contains(plainUuid));
            dev.prisma.ac.record.RecorderService restarted = new dev.prisma.ac.record.RecorderService(one.toFile());
            dev.prisma.ac.record.RecorderService otherServer = new dev.prisma.ac.record.RecorderService(two.toFile());
            expect2("recorder: same player, same server: same id, also after a restart (" + id + ")",
                    id.equals(recorder.anonymousId(uuid)) && id.equals(restarted.anonymousId(uuid)));
            expect2("recorder: another player or another server gives another id",
                    !id.equals(recorder.anonymousId(new UUID(7L, 7L))) && !id.equals(otherServer.anonymousId(uuid)));
            String[] records = new java.io.File(one.toFile(), "records").list();
            expect2("recorder: the salt is in the plugin folder, only the recording in records/",
                    new java.io.File(one.toFile(), dev.prisma.ac.record.RecorderService.SALT_FILE).isFile()
                            && records != null && records.length == 1 && records[0].equals(name));
            java.io.File salt = new java.io.File(two.toFile(), dev.prisma.ac.record.RecorderService.SALT_FILE);
            java.nio.file.Files.writeString(salt.toPath(), "non e' esadecimale");
            new dev.prisma.ac.record.RecorderService(two.toFile());
            expect2("recorder: a damaged salt is replaced by a new one",
                    java.nio.file.Files.readString(salt.toPath()).trim().matches("[0-9a-f]{64}"));
            // the bench reads the start time from the name: the same with the id and with an old name
            expect2("bench: the start time is read from the new name and from the old one",
                    BaritoneSim.startSecond("legit_12345678_20261202-191500.csv") == 19 * 3600 + 15 * 60
                            && BaritoneSim.startSecond("legit_razzo1_20261202-191500.csv") == 19 * 3600 + 15 * 60);
        } catch (java.io.IOException e) {
            expect2("recorder: anonymous file name (" + e + ")", false);
        } finally {
            for (java.nio.file.Path folder : new java.nio.file.Path[]{one, two}) {
                if (folder == null) {
                    continue;
                }
                try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(folder)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                } catch (java.io.IOException ignored) {
                    // a temporary folder left behind
                }
            }
        }
    }

    /** hugeturn on whole sessions (see {@link #hugeTurnSession}). */
    private static void hugeTurn() {
        try {
            int[] back = hugeTurnSession(0);
            int[] onto = hugeTurnSession(1);
            int[] sweep = hugeTurnSession(2);
            int[] spin = hugeTurnSession(3);
            int[] bunched = hugeTurnSession(4);
            Traccia.loadSettings("checks:\n  hugeturn:\n    bigYaw: 140.0\n");
            int[] strict = hugeTurnSession(0);
            Traccia.loadSettings("checks:\n  hugeturn:\n    buffer: 6.0\n");
            int[] patient = hugeTurnSession(0);
            expect2("hugeturn: one minute of hits and every 10 s 130 degrees and back in two ticks -> flagged (" + back[0]
                    + " flags, " + back[1] + " ticks judged)", back[0] >= 1 && back[1] > 0);
            expect2("hugeturn: every 10 s one 120 degree tick from outside into the hitbox, and it stays -> flagged ("
                    + onto[0] + " flags, " + onto[1] + " ticks judged)", onto[0] >= 1 && onto[1] > 0);
            expect2("hugeturn: the same return by hand, 30 degrees a tick -> nothing (" + sweep[0] + " flags, " + sweep[1]
                    + " ticks judged)", sweep[0] == 0 && sweep[1] > 0);
            expect2("hugeturn: a spin crossing the target, 120 degrees in and 120 more out -> nothing ("
                    + spin[0] + " flags, " + spin[1] + " ticks judged)", spin[0] == 0 && spin[1] > 0);
            expect2("hugeturn: turn and return with the two ticks arriving together (client stalled for a frame) -> nothing ("
                    + bunched[0] + " flags, " + bunched[1] + " ticks judged)", bunched[0] == 0 && bunched[1] > 0);
            expect2("hugeturn: bigYaw 140 does not count 130 degree turns, buffer 6 is not reached in a minute (" + strict[0] + ", "
                    + patient[0] + " flags)", strict[0] == 0 && patient[0] == 0);
        } finally {
            Traccia.loadSettings("checks: {}\n");
        }
    }

    /**
     * 60 seconds standing still with a player 4 blocks in front, hit once a second while the view is on
     * it. Every 10 seconds (tick 100 of 200):
     * <ul>
     *   <li>0: the view turns 130 degrees in one tick and comes back in the next one (event A);</li>
     *   <li>1: the view, swept away to 120 degrees and held there, turns onto the hitbox in one tick and stays
     *       (event B);</li>
     *   <li>2: as 1, but it comes back by hand, 30 degrees a tick;</li>
     *   <li>3: a spin that crosses the target: 120 degrees into the hitbox and 120 more out of it;</li>
     *   <li>4: as 0, but the tick of the return arrives together with the one before (a client that stalled).</li>
     * </ul>
     *
     * @return {flags of hugeturn, ticks it judged}
     */
    private static int[] hugeTurnSession(int mode) {
        PlayerData d = fresh();
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        int[] judged = {0};
        dev.prisma.ac.check.aim.HugeTurnCheck.testJudged = () -> judged[0]++;
        int front = 972;
        long clock = 70_000_000L;
        Clock.set(clock);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(0.0f, 0.0f));
            d.onTickEnd();
            float sent = 0.0f;
            for (int tick = 0; tick < 1200; tick++) {
                int phase = tick % 200;
                clock += mode != 4 || phase < 101 || phase > 102 ? 50L : phase == 101 ? 0L : 100L;
                Clock.set(clock);
                dev.prisma.ac.data.ClientEntityView.noteDimensions(front, 0.6, 1.8, clock, true, true);
                view.benchShow(front, true, 0.0, 64.0, 4.0, 0.0, 64.0, 4.0);
                float away = phase >= 54 && phase < 100 ? Math.min(120.0f, 20.0f * (phase - 53)) : 0.0f;
                float yaw;
                switch (mode) {
                    case 1:
                        yaw = away;
                        break;
                    case 2:
                        yaw = phase >= 100 && phase < 103 ? 120.0f - 30.0f * (phase - 99) : away;
                        break;
                    case 3:
                        yaw = phase == 101 ? 120.0f : phase > 101 && phase < 107 ? 120.0f - 20.0f * (phase - 101) : -away;
                        break;
                    default:
                        yaw = phase == 100 ? 130.0f : 0.0f;
                        break;
                }
                if (phase % 20 == 10 && yaw == 0.0f) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, front));
                    d.handleAttack(front);
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(64.0, 0.0, 0.0, true);
                if (yaw != sent) {
                    sent = yaw;
                    d.handleRotation(new Vec2f(yaw, 0.0f));
                }
                d.onTickEnd();
            }
        } finally {
            dev.prisma.ac.check.aim.HugeTurnCheck.testJudged = null;
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(front);
        }
        int huge = 0;
        for (String flag : flags) {
            huge += flag.startsWith("hugeturn:") ? 1 : 0;
        }
        return new int[]{huge, judged[0]};
    }

    /**
     * hitflick's second rule measures the view from where the player stood when the tick began, the eye the
     * hand aimed from (see {@link #hitFlickStepSession}).
     */
    private static void hitFlickStep() {
        int[] step = hitFlickStepSession(0);
        int[] flick = hitFlickStepSession(1);
        expect2("hitflick rule 2: at 1 block, side step of 0.28 blocks in the tick before the hit with the crosshair on the"
                + " box (13 degrees from the center) -> nothing (" + step[0] + " flags, " + step[1] + " cases)",
                step[0] == 0 && step[1] == 0);
        expect2("hitflick rule 2: the same step with a real 45 degree snap in the tick before and the full return on the"
                + " hit -> cases and flags (" + flick[0] + " flags, " + flick[1] + " cases)",
                flick[0] >= 1 && flick[1] >= 15);
    }

    /**
     * 20 cycles of 20 ticks with a player standing still 1 block in front (z 1): the player hits it in tick 10 of each
     * cycle, steps 0.28 blocks to the side (x) in tick 9 and back in tick 15. The yaw follows the direction of the
     * target from where the tick began (one tick late, as a hand sees its own step), plus:
     * <ul>
     *   <li>0: 13 degrees in ticks 9-14, still on the box (its half width at 1 block is 16.7 degrees);</li>
     *   <li>1: 45 degrees in tick 9 only, back on the centre with the hit.</li>
     * </ul>
     * Measured from the position after the step, mode 0 looked 28.6 degrees off the target in the tick before the hit,
     * beyond the half width + 10, and back in one tick.
     *
     * @return {flags of hitflick, cases of its second rule}
     */
    private static int[] hitFlickStepSession(int mode) {
        PlayerData d = fresh();
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        int[] cases = {0};
        dev.prisma.ac.check.combat.HitFlickCheck.testTrace = line -> cases[0] += line.startsWith("offset") ? 1 : 0;
        int front = 973;
        long clock = 80_000_000L;
        Clock.set(clock);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(0.0f, 0.0f));
            d.onTickEnd();
            double x = 0.0;
            float sent = 0.0f;
            for (int tick = 0; tick < 400; tick++) {
                clock += 50L;
                Clock.set(clock);
                dev.prisma.ac.data.ClientEntityView.noteDimensions(front, 0.6, 1.8, clock, true, true);
                view.benchShow(front, true, 0.0, 64.0, 1.0, 0.0, 64.0, 1.0);
                int phase = tick % 20;
                // the direction of the target from where this tick begins, as the check computes it: atan2(-dx, dz)
                double bearing = Math.toDegrees(Math.atan2(x, 1.0));
                double aside = mode == 0 ? (phase >= 9 && phase < 15 ? 13.0 : 0.0) : (phase == 9 ? 45.0 : 0.0);
                float yaw = (float) (bearing + aside);
                if (phase == 10) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, front));
                    d.handleAttack(front);
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                x += phase == 9 ? -0.28 : phase == 15 ? 0.28 : 0.0;
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(64.0, x, 0.0, true);
                if (yaw != sent) {
                    sent = yaw;
                    d.handleRotation(new Vec2f(yaw, 0.0f));
                }
                d.onTickEnd();
            }
        } finally {
            dev.prisma.ac.check.combat.HitFlickCheck.testTrace = null;
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(front);
        }
        int flagged = 0;
        for (String flag : flags) {
            flagged += flag.startsWith("hitflick:") ? 1 : 0;
        }
        return new int[]{flagged, cases[0]};
    }

    /** fixedrange, its parts (lock, series, distance) and whole sessions (see {@link #fixedRangeSession}). */
    private static void fixedRange() {
        String end = lockEvents("1111111111" + "00000", 3.0, 0.1);
        String endCloser = lockEvents("1111111111" + "00000", 3.0, -0.1);
        String endShort = lockEvents("1111111" + "00000", 3.0, 0.1);
        String endSlip = lockEvents("1111111111" + "0000", 3.0, 0.1);
        String start = lockEvents("000000" + "11111111", 6.0, -0.1);
        String startAway = lockEvents("000000" + "11111111", 6.0, 0.1);
        String startShort = lockEvents("0000" + "11111111", 6.0, -0.1);
        String slip = lockEvents("1111111111" + "00" + "1111111111" + "00000", 3.0, 0.1);
        check("fixedrange: 10 ticks on and 5 off with the target moving away -> end at the last tick on; 6 off and 8 on with the target coming closer -> start at the first; a 2 tick exit makes no events",
                end.equals("14E3.90") && start.equals("13S5.40") && slip.equals("26E5.10"),
                end + " " + start + " " + slip);
        check("fixedrange: target coming closer while the aim lets go, 7 tick lock, 4 ticks off, target moving away while the aim arrives, 4 ticks off before -> nothing",
                endCloser.isEmpty() && endShort.isEmpty() && endSlip.isEmpty() && startAway.isEmpty()
                        && startShort.isEmpty(),
                endCloser + "|" + endShort + "|" + endSlip + "|" + startAway + "|" + startShort);
        dev.prisma.ac.check.aim.FixedRangeCheck.Lock lock = new dev.prisma.ac.check.aim.FixedRangeCheck.Lock();
        int afterReset = 0;
        for (int i = 0; i < 15; i++) {
            if (i == 10) {
                lock.reset();
            }
            afterReset += lock.tick(i < 10, 3.0 + 0.1 * i, 8, 5, 3, 0.05);
        }
        dev.prisma.ac.check.aim.FixedRangeCheck.Series series = new dev.prisma.ac.check.aim.FixedRangeCheck.Series();
        double[] values = {4.0, 4.1, 4.2, 4.3, 4.4, 6.0, 7.0};
        for (int i = 0; i < values.length; i++) {
            series.add(values[i], 1000L * i, 12, 0L);
        }
        int five = series.largest(0.5);
        boolean fiveEnds = series.low() == 4.0 && series.high() == 4.4;
        int four = series.largest(0.3);
        boolean fourEnds = series.low() == 4.0 && series.high() == 4.3;
        series.clear();
        int cleared = series.size() + series.largest(0.5);
        for (int i = 0; i < 16; i++) {
            series.add(i < 4 ? 4.2 : 10.0 + i, 1000L * i, 12, 0L);
        }
        int windowed = series.size();
        int spread = series.largest(0.5);
        dev.prisma.ac.check.aim.FixedRangeCheck.Series old = new dev.prisma.ac.check.aim.FixedRangeCheck.Series();
        dev.prisma.ac.check.aim.FixedRangeCheck.Series kept = new dev.prisma.ac.check.aim.FixedRangeCheck.Series();
        long[] times = {0L, 1000L, 2500L};
        for (long t : times) {
            old.add(4.2, t, 12, 2000L);
            kept.add(4.2, t, 12, 0L);
        }
        check("fixedrange: reset halfway through a lock forgets the run; half-block band 5 of 7 (4.0-4.4), 0.3 band 4; clear empties; window 12 keeps the last 12; memoryMs 2000 drops the first, 0 never",
                afterReset == 0 && five == 5 && fiveEnds && four == 4 && fourEnds && cleared == 0 && windowed == 12
                        && spread == 1 && old.size() == 2 && kept.size() == 3,
                afterReset + " " + five + " " + four + " " + cleared + " " + windowed + "/" + spread + " " + old.size()
                        + "/" + kept.size());
        double[] eye = {0.0, 65.62, 0.0};
        double[] ahead = {0.0, 0.0, 1.0};
        double[] near = {0.0, 64.0, 4.0, 0.0, 0.0, 64.0, 4.0};
        double[] onFront = dev.prisma.ac.check.aim.FixedRangeCheck.judge(eye, ahead, near, 0.6, 1.8, 0.1);
        double[] aside = dev.prisma.ac.check.aim.FixedRangeCheck.judge(eye, new double[]{1.0, 0.0, 0.0}, near, 0.6, 1.8, 0.1);
        double[] twoCandidates = dev.prisma.ac.check.aim.FixedRangeCheck.judge(eye, ahead, new double[]{0.0, 64.0, 10.0, 0.0, 0.0, 64.0, 4.0},
                0.6, 1.8, 0.1);
        double[] edge = {0.35, 65.62, 0.0};
        double[] grown = dev.prisma.ac.check.aim.FixedRangeCheck.judge(edge, ahead, near, 0.6, 1.8, 0.1);
        double[] bare = dev.prisma.ac.check.aim.FixedRangeCheck.judge(edge, ahead, near, 0.6, 1.8, 0.0);
        check("fixedrange: view on the box at 3.7 blocks -> on; to the side -> off; the distance is from the closest candidate; 5 cm outside the edge counts only with grow",
                onFront[0] == 1.0 && Math.abs(onFront[1] - 3.7) < 1.0e-9 && aside[0] == 0.0
                        && Math.abs(aside[1] - 3.7) < 1.0e-9 && twoCandidates[0] == 1.0
                        && Math.abs(twoCandidates[1] - 3.7) < 1.0e-9 && grown[0] == 1.0 && bare[0] == 0.0
                        && Math.abs(bare[1] - Math.sqrt(0.05 * 0.05 + 3.7 * 3.7)) < 1.0e-9,
                java.util.Arrays.toString(onFront) + " " + java.util.Arrays.toString(bare));
        double[] crossPlayer = {1, 5.0, 4.0, 1};
        double[] crossMob = {2, 0.0, 6.0, 1};
        double[] onPlayer = {3, 0.0, 4.0, 1};
        double[] under = {4, 0.0, 3.0, 1};
        double[] tie = {5, 0.0, 4.0, 1};
        check("fixedrange: with mobs 1 the one closest to the crosshair between player and mob applies; both under the crosshair, the one closest to the eyes, at equal distance the player",
                dev.prisma.ac.check.aim.FixedRangeCheck.closer(null, null) == null
                        && dev.prisma.ac.check.aim.FixedRangeCheck.closer(crossPlayer, null) == crossPlayer
                        && dev.prisma.ac.check.aim.FixedRangeCheck.closer(null, crossMob) == crossMob
                        && dev.prisma.ac.check.aim.FixedRangeCheck.closer(crossPlayer, crossMob) == crossMob
                        && dev.prisma.ac.check.aim.FixedRangeCheck.closer(onPlayer, under) == under
                        && dev.prisma.ac.check.aim.FixedRangeCheck.closer(onPlayer, tie) == onPlayer,
                "");
        dev.prisma.ac.check.aim.FixedRangeCheck.Occupancy occupancy = new dev.prisma.ac.check.aim.FixedRangeCheck.Occupancy();
        for (int i = 0; i < 100; i++) {
            occupancy.add(i < 80 ? 3.2 : 6.0 + 0.01 * i, 1000L * i, 0L);
        }
        double crowded = occupancy.share(2.95, 3.45, 3.0, 8.0);
        double elsewhere = occupancy.share(4.0, 4.5, 3.0, 8.0);
        double empty = new dev.prisma.ac.check.aim.FixedRangeCheck.Occupancy().share(2.95, 3.45, 3.0, 8.0);
        dev.prisma.ac.check.aim.FixedRangeCheck.Occupancy halves = new dev.prisma.ac.check.aim.FixedRangeCheck.Occupancy();
        halves.add(3.2, 0L, 2000L);
        halves.add(5.0, 1000L, 2000L);
        double bothHalves = halves.share(2.95, 3.45, 3.0, 8.0);
        halves.add(5.0, 2000L, 2000L);
        double firstDropped = halves.share(2.95, 3.45, 3.0, 8.0);
        halves.add(3.2, 5000L, 2000L);
        double afterPause = halves.share(4.75, 5.25, 3.0, 8.0);
        check("fixedrange: target share in the band: 80 ticks of 100 at 3.2 -> 0.8, none in 4.0-4.5, 0 without ticks; with memoryMs 2000 one half at a time leaves, after a pause longer than the memory everything",
                Math.abs(crowded - 0.8) < 1.0e-9 && elsewhere == 0.0 && empty == 0.0
                        && Math.abs(bothHalves - 0.5) < 1.0e-9 && firstDropped == 0.0 && afterPause == 0.0,
                crowded + " " + elsewhere + " " + empty + " " + bothHalves + " " + firstDropped + " " + afterPause);
        try {
            int[] bot = fixedRangeSession(0);
            int[] hand = fixedRangeSession(1);
            int[] close = fixedRangeSession(2);
            int[] zombie = fixedRangeSession(3);
            int[] strafe = fixedRangeSession(4);
            Traccia.loadSettings("checks:\n  fixedrange:\n    maxShare: 1.0\n");
            int[] strafeAll = fixedRangeSession(4);
            Traccia.loadSettings("checks:\n  fixedrange:\n    cluster: 13.0\n");
            int[] wide = fixedRangeSession(0);
            Traccia.loadSettings("checks:\n  fixedrange:\n    mobs: 0.0\n");
            int[] zombieOff = fixedRangeSession(3);
            expect2("fixedrange: one minute, the target comes and goes, the aim takes it and lets it go always at 4.2 blocks -> flagged ("
                    + bot[0] + " flags, " + bot[1] + " ticks judged)", bot[0] >= 1 && bot[1] > 0);
            expect2("fixedrange: the same by hand, each time at a different distance between 3.3 and 6.9 -> nothing (" + hand[0]
                    + " flags, " + hand[1] + " ticks judged)", hand[0] == 0 && hand[1] > 0);
            expect2("fixedrange: a fixed range of 2.9 blocks, below minRange -> nothing (" + close[0] + " flags, "
                    + close[1] + " ticks judged)", close[0] == 0 && close[1] > 0);
            expect2("fixedrange: cluster 13 with window 12 never flags (" + wide[0] + " flags)", wide[0] == 0);
            expect2("fixedrange: the same aimbot against a zombie -> flagged with the factory values (" + zombie[0] + " flags, "
                    + zombie[1] + " ticks judged); with mobs 0 the mobs are not judged (" + zombieOff[1]
                    + " ticks judged)", zombie[0] >= 1 && zombie[1] > 0 && zombieOff[0] == 0 && zombieOff[1] == 0);
            expect2("fixedrange: close fight, the target always between 2.5 and 3.4 blocks and the aim letting go at 3.2 -> nothing, the target is in the band in almost every tick from 3 blocks up ("
                    + strafe[0] + " flags, " + strafe[1] + " ticks judged); with maxShare 1 flagged (" + strafeAll[0]
                    + " flags)", strafe[0] == 0 && strafe[1] > 0 && strafeAll[0] >= 1);
        } finally {
            Traccia.loadSettings("checks: {}\n");
        }
    }

    /**
     * feeds a fresh lock (lockTicks 8, offTicks 5, trendTicks 3, trendMin 0.05) one tick per character of
     * {@code pattern} ('1' = on the target), the distance going from {@code from} by {@code step} a tick.
     *
     * @return the events as "tick" + S (start) or E (end) + distance, comma separated
     */
    private static String lockEvents(String pattern, double from, double step) {
        dev.prisma.ac.check.aim.FixedRangeCheck.Lock lock = new dev.prisma.ac.check.aim.FixedRangeCheck.Lock();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            int event = lock.tick(pattern.charAt(i) == '1', from + step * i, 8, 5, 3, 0.05);
            if (event != dev.prisma.ac.check.aim.FixedRangeCheck.Lock.NONE) {
                sb.append(sb.length() == 0 ? "" : ",").append(i)
                        .append(event == dev.prisma.ac.check.aim.FixedRangeCheck.Lock.START ? "S" : "E")
                        .append(String.format(java.util.Locale.ROOT, "%.2f", lock.value()));
            }
        }
        return sb.toString();
    }

    /**
     * 60 seconds standing still with a player straight ahead that, every 5 seconds, comes from 8.5 blocks
     * to 2.5 and goes back, 0.15 blocks a tick, and is hit once when it is closest. The view is on it (yaw 0) while it
     * is within the range of the lock, otherwise 60 degrees to the side:
     * <ul>
     *   <li>0: an aimbot, the same range of 4.2 blocks every time, coming and going;</li>
     *   <li>1: a hand, a different range every time, between 3.3 and 6.9 blocks;</li>
     *   <li>2: an aimbot with a range of 2.9 blocks, under minRange;</li>
     *   <li>3: the aimbot of 0 against a zombie (a mob, 0.6 x 1.95) instead of a player;</li>
     *   <li>4: a close fight: the player comes from 3.4 blocks to 2.5 and goes back, 0.045 blocks a tick, and stays
     *       at 3.4 in between; an aimbot with a range of 3.2 blocks. Every tick of 3 blocks or more is in the band
     *       of its releases (maxShare).</li>
     * </ul>
     *
     * @return {flags of fixedrange, ticks it judged}
     */
    private static int[] fixedRangeSession(int mode) {
        double[] hand = {3.3, 5.1, 4.0, 6.4, 3.7, 5.8, 4.6, 6.9, 3.5, 5.4, 4.3, 6.1};
        PlayerData d = fresh();
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        int[] judged = {0};
        dev.prisma.ac.check.aim.FixedRangeCheck.testJudged = () -> judged[0]++;
        int front = 973;
        boolean mob = mode == 3;
        long clock = 80_000_000L;
        Clock.set(clock);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(0.0f, 0.0f));
            d.onTickEnd();
            float sent = 0.0f;
            for (int tick = 0; tick < 1200; tick++) {
                int cycle = tick / 100;
                int phase = tick % 100;
                clock += 50L;
                Clock.set(clock);
                // eyes to the box: from 8.5 down to 2.5, 10 ticks there, back up to 8.5, 10 ticks there
                double distance = mode == 4 ? (phase < 20 ? 3.4 - 0.045 * phase : phase < 50 ? 2.5
                        : phase < 70 ? 2.5 + 0.045 * (phase - 49) : 3.4)
                        : phase < 40 ? 8.5 - 0.15 * phase : phase < 50 ? 2.5
                        : phase < 90 ? 2.5 + 0.15 * (phase - 49) : 8.5;
                double z = distance + 0.3;
                if (mob) {
                    dev.prisma.ac.data.ClientEntityView.noteMobDimensions(front, 0.6, 1.95, clock);
                } else {
                    dev.prisma.ac.data.ClientEntityView.noteDimensions(front, 0.6, 1.8, clock, true, true);
                }
                view.benchShow(front, !mob, 0.0, 64.0, z, 0.0, 64.0, z);
                double range = mode == 2 ? 2.9 : mode == 4 ? 3.2
                        : mode == 1 ? hand[(phase < 50 ? cycle + 5 : cycle) % hand.length] : 4.2;
                float yaw = distance <= range + 1.0e-9 ? 0.0f : 60.0f;
                if (phase == 45) {
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, front));
                    d.handleAttack(front);
                    d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                }
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleMovement(64.0, 0.0, 0.0, true);
                if (yaw != sent) {
                    sent = yaw;
                    d.handleRotation(new Vec2f(yaw, 0.0f));
                }
                d.onTickEnd();
            }
        } finally {
            dev.prisma.ac.check.aim.FixedRangeCheck.testJudged = null;
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(front);
            dev.prisma.ac.data.ClientEntityView.MOB_DIMENSIONS.remove(front);
        }
        int fixed = 0;
        for (String flag : flags) {
            fixed += flag.startsWith("fixedrange:") ? 1 : 0;
        }
        return new int[]{fixed, judged[0]};
    }

    /** Everything the two readers of the bench take from a recording, one line per tick and reader. */
    private static String readAimTicks(java.nio.file.Path csv) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        List<Traccia.Tick> ticks = Traccia.readTicks(csv);
        if (ticks != null) {
            for (Traccia.Tick t : ticks) {
                sb.append("traccia ").append(t.target).append(' ').append(t.yaw).append(' ').append(t.pitch)
                        .append(' ').append(t.rotated).append(' ').append(t.inCombat)
                        .append(' ').append(java.util.Arrays.toString(t.eye))
                        .append(' ').append(java.util.Arrays.toString(t.early))
                        .append(' ').append(java.util.Arrays.toString(t.late))
                        .append(' ').append(t.width).append(' ').append(t.height).append('\n');
            }
        }
        for (AssistLab.Tick t : AssistLab.read(csv)) {
            sb.append("assist ").append(t.tick).append(' ').append(t.yaw).append(' ').append(t.pitch)
                    .append(' ').append(t.dYaw).append(' ').append(t.dPitch)
                    .append(' ').append(t.combat).append(' ').append(t.hasTarget)
                    .append(' ').append(t.eyeX).append(' ').append(t.eyeY).append(' ').append(t.eyeZ)
                    .append(' ').append(t.tx).append(' ').append(t.ty).append(' ').append(t.tz)
                    .append(' ').append(t.height).append('\n');
        }
        return sb.toString();
    }

    /**
     * a position that leaves when the client has already answered the PING before it (a main thread that
     * stalls between the PING and the entity tracker: an overloaded server) reaches the "early" candidate at once,
     * the "late" one at the next PONG. On a healthy server (the PONG comes back after the position has left) nothing
     * changes: early at that PONG, late at the next.
     */
    private static void replicaAckedPing() {
        Clock.set(51_000_000L);
        dev.prisma.ac.data.ClientEntityView view = new dev.prisma.ac.data.ClientEntityView();
        int id = 950;
        view.onSpawn(id, 0.0, 64.0, 3.0, 1);
        view.onAck(2);
        for (int i = 0; i < 12; i++) {
            view.onClientTick();
        }
        // healthy server: PING 3, the position right behind it, then the PONG
        view.onRelativeMove(id, 0.5, 0.0, 0.0, 3);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        double[] c = view.displayCenter(id);
        boolean waits = c != null && Math.abs(c[0]) < 1e-9 && Math.abs(c[4]) < 1e-9;
        view.onAck(3);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        c = view.displayCenter(id);
        expect2("replica: healthy server, the position behind the PING waits for the PONG (early), then the next one (late)",
                waits && c != null && Math.abs(c[0] - 0.5) < 1e-9 && Math.abs(c[4]) < 1e-9);
        view.onAck(4);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        // overloaded server: PING 5, its PONG comes back, and only then the position leaves
        view.onAck(5);
        view.onRelativeMove(id, 0.5, 0.0, 0.0, 5);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        c = view.displayCenter(id);
        expect2("replica: position sent after the PONG of its PING, the early candidate takes it at once"
                        + " (x early " + (c == null ? "?" : String.format("%.2f", c[0])) + ", late "
                        + (c == null ? "?" : String.format("%.2f", c[4])) + ")",
                c != null && Math.abs(c[0] - 1.0) < 1e-9 && Math.abs(c[4] - 0.5) < 1e-9);
        view.onAck(6);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        c = view.displayCenter(id);
        expect2("replica: at the next PONG the late candidate gets it too",
                c != null && Math.abs(c[0] - 1.0) < 1e-9 && Math.abs(c[4] - 1.0) < 1e-9);
        // with a known ping (40 ms round trip, 10 of slack) the early candidate waits for the update to get there
        view.setMinRtt(40L);
        view.onAck(7);
        view.onRelativeMove(id, 0.5, 0.0, 0.0, 7);
        Clock.set(51_000_000L + 29L);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        c = view.displayCenter(id);
        boolean held = c != null && Math.abs(c[0] - 1.0) < 1e-9 && Math.abs(c[4] - 1.0) < 1e-9;
        Clock.set(51_000_000L + 30L);
        for (int i = 0; i < 4; i++) {
            view.onClientTick();
        }
        c = view.displayCenter(id);
        expect2("replica: with the known ping (40 ms) the early candidate takes it one network round trip later, not before",
                held && c != null && Math.abs(c[0] - 1.5) < 1e-9 && Math.abs(c[4] - 1.0) < 1e-9);
    }

    /**
     * A session for {@code fakelag}: one sample per second for {@code seconds} seconds.
     * The game ping is the MINIMUM of the second: ~20 PINGs, each waits for the next frame (0..1000/fps ms).
     *
     * @return the seconds at the first flag, -1 if none
     */
    private static int fakeLagSession(long seed, int seconds, double netMs, double fps, double addedMs,
                                      double spikeEvery, boolean tcpKnown) {
        PlayerData d = fresh();
        java.util.Random r = new java.util.Random(seed);
        long clock = 70_000_000L;
        for (int s = 1; s <= seconds; s++) {
            clock += 1000L;
            Clock.set(clock);
            d.getTransactions().simulateForTest(true);
            double net = netMs + r.nextGaussian() * netMs * 0.05;
            double frame = 1000.0 / fps;
            double best = Double.MAX_VALUE;
            for (int i = 0; i < 20; i++) {
                best = Math.min(best, r.nextDouble() * frame);
            }
            double app = net + best + addedMs + Math.abs(r.nextGaussian()) * 3.0;
            if (spikeEvery > 0 && r.nextDouble() < 1.0 / spikeEvery) {
                app += 300.0 + r.nextDouble() * 1500.0; // the client froze (loading, window dragged)
            }
            double tcp = tcpKnown ? netMs + r.nextGaussian() * netMs * 0.03 : -1.0;
            d.getFakeLagCheck().onSample(tcp, app);
            if (flags.stream().anyMatch(f -> f.startsWith("fakelag:"))) {
                return s;
            }
        }
        return -1;
    }

    /** 0.12.1: fakelag, the constant delay added by the client (game ping versus TCP network ping). */
    /**
     * 0.12.1: timer A with the client freezing (reported: "a false timer flag as soon as you join the server").
     * On join the client stalls several times (chunks, resources): once the stall ends it first processes the
     * PINGs that arrived (the PONGs leave immediately, fresh) and then catches up to 10 ticks at once. With the
     * clock anchored to the PING just confirmed, those 10 ticks looked like a 300 ms lead.
     */
    private static void timerFreezes() {
        // {start ms, duration ms, extra ticks beyond the vanilla catch-up}
        boolean join = timerSession(30, 1.0, new long[][]{{2000, 1500, 0}, {4000, 800, 0}, {5500, 1200, 0},
                {7200, 600, 0}, {8500, 900, 0}}, 86);
        expect2("timer: join with 5 client stalls (0.6-1.5 s) and a 10 tick catch-up -> clean", !join);
        long[][] laggy = new long[20][];
        for (int i = 0; i < laggy.length; i++) {
            laggy[i] = new long[]{2000 + i * 3000L, 400 + (i % 4) * 250L, 0};
        }
        boolean pc = timerSession(70, 1.0, laggy, 150);
        expect2("timer: slow PC, a stall every 3 s for a minute (ping 150) -> clean", !pc);
        boolean fast = timerSession(30, 1.15, new long[0][], 86);
        expect2("timer: client at 1.15x -> caught", fast);
        long[][] cheat = new long[12][];
        for (int i = 0; i < cheat.length; i++) {
            cheat[i] = new long[]{2000 + i * 2000L, 500, 8};
        }
        boolean burst = timerSession(30, 1.0, cheat, 86);
        expect2("timer: stops 0.5 s and then sends 18 ticks instead of 10 -> caught", burst);

        // 0.12.1: LiquidBounce's tick tricks, with the default values.
        // TimerRange: 0.9x far from the enemy (builds up "credit"), 2x for 40 ticks once within 3.5 blocks,
        // then 0.95x. The credit from the slowdown does not count: the clock follows the last confirmed PING.
        List<Long> honest = new ArrayList<>();
        expect2("timer: honest client at 1.0x for 40 s (control) -> clean",
                !timerScheduleSession(honest, (long) timerTicks(honest, 0.0, 800, 1.0), 86));
        List<Long> range = new ArrayList<>();
        double at = 0.0;
        for (int cycle = 0; cycle < 1; cycle++) {
            at = timerTicks(range, at, 200, 0.9);
            at = timerTicks(range, at, 40, 2.0);
            at = timerTicks(range, at, 100, 0.95);
        }
        expect2("timer: LiquidBounce TimerRange (0.9x, then 2x for 40 ticks) -> caught",
                timerScheduleSession(range, (long) at, 86));
        // TickBase, Call Game: up to 4 whole ticks at once before each attack (every 12 ticks); afterwards it skips
        // only the player's ticks, so the tick end keeps being sent and the 4 ticks are not given back
        List<Long> tickBase = new ArrayList<>();
        for (int t = 0; t < 60; t++) {
            tickBase.add(t * 50L);
            if (t % 12 == 11) {
                for (int i = 0; i < 4; i++) {
                    tickBase.add(t * 50L);
                }
            }
        }
        expect2("timer: LiquidBounce TickBase (Call Game, 4 ticks at once on every attack) -> caught",
                timerScheduleSession(tickBase, 60 * 50L, 86));
        // TickBase, Call Player: 4 extra movements in the same tick, then 4 ticks without movements
        PlayerData d = fresh();
        for (int t = 0; t < 120; t++) {
            int phase = t % 12;
            int moves = phase == 11 ? 5 : phase < 4 && t >= 12 ? 0 : 1;
            for (int i = 0; i < moves; i++) {
                d.countMovePacket();
            }
            d.onTickEnd();
        }
        expect("timer B: LiquidBounce TickBase (Call Player, 4 extra movements in one tick)", "timer", true);
    }

    /** client version for {@link #timerSession} and {@link #timerScheduleSession} (-1 = unknown). */
    private static int timerProtocol = -1;
    /** whether the last of those sessions got a timerdeficit flag. */
    private static boolean timerDeficitFlag;

    /** Adds {@code count} tick ends at rate {@code rate} from {@code from} ms; returns the instant after the last. */
    private static double timerTicks(List<Long> into, double from, int count, double rate) {
        for (int i = 0; i < count; i++) {
            into.add((long) from);
            from += 50.0 / rate;
        }
        return from;
    }

    /** Like {@link #timerSession}, without stalls: the tick ends leave the client at the given instants. */
    private static boolean timerScheduleSession(List<Long> tickTimes, long end, long rttMs) {
        PlayerData d = fresh();
        if (timerProtocol > 0) {
            d.setClientProtocol(timerProtocol);
        }
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        long base = 5_000_000L;
        long half = rttMs / 2;
        List<long[]> events = new ArrayList<>();
        for (long s = 0, k = 0; s < end; s += 50, k++) {
            events.add(new long[]{s, 0, k});
            events.add(new long[]{s + rttMs, 1, k});
        }
        for (long t : tickTimes) {
            events.add(new long[]{t + half, 2, 0});
        }
        events.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        java.util.Map<Long, Integer> ids = new java.util.HashMap<>();
        for (long[] e : events) {
            Clock.set(base + e[0]);
            if (e[1] == 0) {
                int id = tx.createForTest();
                tx.onPingSent(id);
                ids.put(e[2], id);
            } else if (e[1] == 1) {
                Integer id = ids.get(e[2]);
                if (id != null) {
                    tx.onPong(id);
                }
            } else {
                d.onTickEnd();
            }
        }
        Clock.release();
        timerDeficitFlag = flags.stream().anyMatch(f -> f.startsWith("timerdeficit:"));
        return flags.stream().anyMatch(f -> f.startsWith("timer:"));
    }

    /**
     * A session: the server sends a PING on each of its ticks, the 1.21.2+ client closes a tick every 50/rate ms
     * and answers the PINGs as soon as it receives them; during stalls it does nothing, at the end it answers the
     * pending PINGs and then catches up the lost ticks (at most 10, like Minecraft) plus the extra ones of the trick.
     */
    private static boolean timerSession(long seconds, double rate, long[][] freezes, long rttMs) {
        PlayerData d = fresh();
        if (timerProtocol > 0) {
            d.setClientProtocol(timerProtocol);
        }
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        long base = 5_000_000L;
        long half = rttMs / 2;
        long end = seconds * 1000L;
        // {arrival instant at the server, type (0 PING sent, 1 PONG, 2 tick end), PING index}
        List<long[]> events = new ArrayList<>();
        for (long s = 0, k = 0; s < end; s += 50, k++) {
            events.add(new long[]{s, 0, k});
            long receive = s + half;
            long answer = receive;
            for (long[] f : freezes) {
                if (receive >= f[0] && receive < f[0] + f[1]) {
                    answer = f[0] + f[1];
                }
            }
            events.add(new long[]{answer + half, 1, k});
        }
        double step = 50.0 / rate;
        double next = 0.0;
        while (next < end) {
            long at = (long) next;
            long[] frozen = null;
            for (long[] f : freezes) {
                if (at >= f[0] && at < f[0] + f[1]) {
                    frozen = f;
                }
            }
            if (frozen == null) {
                events.add(new long[]{at + half, 2, 0});
                next += step;
                continue;
            }
            long unfreeze = frozen[0] + frozen[1];
            long lost = (long) Math.ceil((unfreeze - at) / step);
            long catchUp = Math.min(10, lost) + frozen[2];
            for (int i = 0; i < catchUp; i++) {
                // after the PONGs of the same instant (sorted by type)
                events.add(new long[]{unfreeze + half, 2, 0});
            }
            next = unfreeze + step;
        }
        events.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        java.util.Map<Long, Integer> ids = new java.util.HashMap<>();
        for (long[] e : events) {
            Clock.set(base + e[0]);
            if (e[1] == 0) {
                int id = tx.createForTest();
                tx.onPingSent(id);
                ids.put(e[2], id);
            } else if (e[1] == 1) {
                Integer id = ids.get(e[2]);
                if (id != null) {
                    tx.onPong(id);
                }
            } else {
                d.onTickEnd();
            }
        }
        Clock.release();
        timerDeficitFlag = flags.stream().anyMatch(f -> f.startsWith("timerdeficit:"));
        return flags.stream().anyMatch(f -> f.startsWith("timer:"));
    }

    /**
     * timer A on join (reported: "failed Movement timer (lead=0.6ms)", ping 0, 26.3 client). After the
     * load the client's ticks are slow (chunk meshes, lighting, the JIT) and now and then one holds a GC pause.
     * The catch-up measured the silence from the LAST tick of the previous frame: a frame of 300 ms showed 80 ms,
     * because the rest went into running the previous frame's ticks. No catch-up, the floor jumped to the fresh
     * PONG and the frame's last ticks came out a few ms ahead; a dozen in the first seconds were a flag. Then the
     * same join with a real Timer, a Timer right after a teleport, with a teleport every 1-2 s or after a blink:
     * the fix must not become a place to keep credit. ("ping 0" in the alert is the keepalive ping, still 0 in the first seconds after the join.)
     */
    private static void timerJoin() {
        int seeds = 10;
        // the reported case: 26.3, ping 0, first render 1.5 s, then heavy ticks with GC pauses
        for (int protocol : new int[]{PlayerData.PROTOCOL_26_3, 767}) {
            String v = protocol == PlayerData.PROTOCOL_26_3 ? "26.3" : "1.21.1";
            joinLegit("join " + v + ", ping 0, GC pauses in the ticks for 10 s after loading", seeds, j -> {
                j.protocol = protocol;
                j.heavyUntilMs = 10_000;
                j.gcChance = 0.10;
                j.heavyFrameMs = new double[]{60, 140};
            });
            joinLegit("join " + v + ", ping 0, frequent GC pauses for 20 s", seeds, j -> {
                j.protocol = protocol;
                j.heavyUntilMs = 20_000;
                j.gcChance = 0.20;
                j.heavyFrameMs = new double[]{60, 140};
            });
        }
        joinLegit("join 26.3, ping 80, GC pauses in the ticks for 10 s", seeds, j -> {
            j.rttMs = 80;
            j.heavyUntilMs = 10_000;
            j.gcChance = 0.10;
            j.heavyFrameMs = new double[]{60, 140};
        });
        joinLegit("join 26.3, ping 0, heavy 20-40 ms ticks for 15 s without pauses", seeds, j -> {
            j.heavyUntilMs = 15_000;
            j.heavyWorkMs = new double[]{20, 40};
            j.heavyFrameMs = new double[]{40, 100};
        });
        joinLegit("join 26.3, ping 0, first render 1.5 s and slow frames", seeds, j -> {
            j.nextFrames = new long[]{300, 250, 200};
            j.freezes = new long[][]{{5000, 400}, {6500, 300}, {9000, 600}};
        });
        joinLegit("join 26.3, ping 0, first render in many short stalls", seeds, j -> {
            j.firstRenderMs = 400;
            j.nextFrames = new long[]{350, 300, 450, 250, 300};
        });
        joinLegit("join 26.3, ping 86, first render 2 s", seeds, j -> {
            j.rttMs = 86;
            j.firstRenderMs = 2000;
            j.nextFrames = new long[]{300, 200};
        });
        joinLegit("join 1.21.1, ping 0, fast loading and short render", seeds, j -> {
            j.protocol = 767;
            j.loadedMs = 400 + 37L * j.seed;
            j.firstRenderMs = 450;
            j.nextFrames = new long[]{300};
        });
        for (int protocol : new int[]{777, 767}) {
            String v = protocol == 777 ? "26.3" : "1.21.1";
            joinLegit("far teleports and a 1.2 s stall (" + v + ")", seeds, j -> {
                j.protocol = protocol;
                j.teleports = new long[]{8000, 16000, 24000};
                j.teleportFreezeMs = 1200;
            });
            joinLegit("far teleports and a 0.6 s stall (" + v + ")", seeds, j -> {
                j.protocol = protocol;
                j.teleports = new long[]{8000, 16000, 24000};
                j.teleportFreezeMs = 600;
            });
        }
        // a real Timer, with the same join (first render 1.5 s, or the GC pauses) and the same stalls after a
        // teleport. 1.1x gives 2 ticks a second more: a flag needs 11 beyond the 120 ms of drift, about 7 s of it
        for (int protocol : new int[]{PlayerData.PROTOCOL_26_3, 767}) {
            String v = protocol == PlayerData.PROTOCOL_26_3 ? "26.3" : "1.21.1";
            joinCheat("Timer 1.1x from the join to 15 s (" + v + ")", seeds, 15_000, j -> {
                j.protocol = protocol;
                j.rates = new double[][]{{0, 15000, 1.1}};
            });
            joinCheat("Timer 1.1x from the join to 15 s, with the GC pauses (" + v + ")", seeds, 15_000, j -> {
                j.protocol = protocol;
                j.heavyUntilMs = 10_000;
                j.gcChance = 0.10;
                j.heavyFrameMs = new double[]{60, 140};
                j.rates = new double[][]{{0, 15000, 1.1}};
            });
            joinCheat("Timer 2x from the join to 6 s (" + v + ")", seeds, 15_000, j -> {
                j.protocol = protocol;
                j.rates = new double[][]{{0, 6000, 2.0}};
            });
            // known limit: a pause every 10 ticks, and a 2x client runs twice the ticks, so twice the pauses.
            // Its frames pass 10 ticks and vanilla drops the rest: 1.3-1.7x for 3 s, a seed may stay under 10
            joinCheat("Timer 2x from the join to 6 s, with the GC pauses (" + v + ")", seeds, seeds - 2, 15_000, j -> {
                j.protocol = protocol;
                j.heavyUntilMs = 10_000;
                j.gcChance = 0.10;
                j.heavyFrameMs = new double[]{60, 140};
                j.rates = new double[][]{{0, 6000, 2.0}};
            });
            joinCheat("Timer 1.1x from a teleport at 8 s onward (" + v + ")", seeds, 20_000, j -> {
                j.protocol = protocol;
                j.teleports = new long[]{8000};
                j.teleportFreezeMs = 1200;
                j.rates = new double[][]{{8000, 30000, 1.1}};
            });
            joinCheat("Timer 2x from a teleport at 8 s for 3 s (" + v + ")", seeds, 15_000, j -> {
                j.protocol = protocol;
                j.teleports = new long[]{8000};
                j.teleportFreezeMs = 1200;
                j.rates = new double[][]{{8000, 11000, 2.0}};
            });
            // checks paused often: a pause lets the catch-up run down instead of zeroing it, that must not
            // become a place to keep credit. Setbacks (1 block back) and far teleports (with their stall)
            for (double rate : new double[]{1.5, 2.0}) {
                joinCheat("Timer " + rate + "x with a setback every 1-2 s (" + v + ")", seeds, 20_000, j -> {
                    j.protocol = protocol;
                    j.teleports = joinTeleportsEvery(j.seed, 3000, 30_000);
                    j.setbacks = true;
                    j.rates = new double[][]{{3000, 30_000, rate}};
                });
                joinCheat("Timer " + rate + "x with a far teleport every 1-2 s (" + v + ")", seeds, 20_000,
                        j -> {
                            j.protocol = protocol;
                            j.teleports = joinTeleportsEvery(j.seed, 3000, 30_000);
                            j.teleportFreezeMs = 600;
                            j.rates = new double[][]{{3000, 30_000, rate}};
                        });
            }
            // a blink measures a silence (catch-up), the setback right after pauses the checks with that
            // catch-up still there
            joinCheat("Timer 1.3x after a 0.3-0.5 s blink and a setback at 8 s (" + v + ")", seeds, 15_000, j -> {
                j.protocol = protocol;
                j.blinkMs = 300 + 20L * j.seed;
                j.blinkAtMs = 8000 - j.blinkMs;
                j.teleports = new long[]{8050};
                j.setbacks = true;
                j.rates = new double[][]{{8050, 30_000, 1.3}};
            });
        }
    }

    /**
     * the join of a client that declares 774 (a 26.3 behind ViaFabricPlus, a real 1.21.11): before, the
     * loading pause was only for the clients that declare 26.3. Legit joins with loads of 1, 3, 5 and 10 s, the first
     * render right away or after 3 s, ping 0, 100 and 300, and with the window in the background (irregular frames
     * of 100-400 ms from the join or from 6 s on, two clients and the server on one PC): no timer flag. A Timer from
     * the join is caught as with a declared 26.3.
     */
    private static void timerJoinDeclared() {
        int seeds = 5;
        long[] loads = {1000, 3000, 5000, 10_000};
        for (int behaviour : new int[]{PlayerData.PROTOCOL_26_3, 774}) {
            String v = behaviour == PlayerData.PROTOCOL_26_3 ? "26.3 as 774" : "1.21.11";
            for (long render : new long[]{16, 3000}) {
                for (long rtt : new long[]{0, 100, 300}) {
                    joinLegitLoads("join " + v + ", first render " + (render < 1000 ? "right away" : render / 1000
                            + " s") + ", ping " + rtt, seeds, loads, j -> {
                        j.protocol = behaviour;
                        j.declared = 774;
                        j.rttMs = rtt;
                        j.firstRenderMs = render;
                    });
                }
            }
            for (long from : new long[]{0, 6000}) {
                for (long rtt : new long[]{0, 100, 300}) {
                    joinLegitLoads("join " + v + ", window in the background " + (from == 0 ? "from the join"
                            : "from " + from / 1000 + " s") + ", ping " + rtt, seeds, loads, j -> {
                        j.protocol = behaviour;
                        j.declared = 774;
                        j.rttMs = rtt;
                        j.backgroundFromMs = from;
                        j.backgroundFrameMs = new double[]{100, 400};
                    });
                }
            }
            joinCheat("Timer 1.1x from the join to 15 s (" + v + ")", 10, 15_000, j -> {
                j.protocol = behaviour;
                j.declared = 774;
                j.rates = new double[][]{{0, 15000, 1.1}};
            });
            joinCheat("Timer 1.1x from the join to 15 s, with the GC pauses (" + v + ")", 10, 15_000, j -> {
                j.protocol = behaviour;
                j.declared = 774;
                j.heavyUntilMs = 10_000;
                j.gcChance = 0.10;
                j.heavyFrameMs = new double[]{60, 140};
                j.rates = new double[][]{{0, 15000, 1.1}};
            });
            joinCheat("Timer 2x from the join to 6 s (" + v + ")", 10, 15_000, j -> {
                j.protocol = behaviour;
                j.declared = 774;
                j.rates = new double[][]{{0, 6000, 2.0}};
            });
        }
    }

    /** {@link #joinLegit} over several loads (ms), {@code seeds} sessions each. */
    private static void joinLegitLoads(String name, int seeds, long[] loads,
                                       java.util.function.Consumer<Join> setup) {
        long timer = 0;
        long deficit = 0;
        long top = 0;
        for (long load : loads) {
            long[] r = joinRuns(seeds, j -> {
                setup.accept(j);
                j.loadedMs = load + 37L * j.seed;
            });
            timer += r[0];
            deficit += r[1];
            top = Math.max(top, r[3]);
        }
        StringBuilder l = new StringBuilder();
        for (long load : loads) {
            l.append(l.length() == 0 ? "" : "/").append(load / 1000);
        }
        expect2("timer: " + name + ", load " + l + " s -> clean (timer " + timer + "/" + seeds * loads.length
                + ", deficit " + deficit + ", buffer max " + top / 10.0 + "/10)", timer == 0 && deficit == 0);
    }

    /** teleports from {@code fromMs} to {@code toMs}, 1-2 s apart. */
    private static long[] joinTeleportsEvery(long seed, long fromMs, long toMs) {
        java.util.Random rnd = new java.util.Random(seed * 31L + 7L);
        List<Long> at = new ArrayList<>();
        for (long t = fromMs; t < toMs; t += 1000 + rnd.nextInt(1001)) {
            at.add(t);
        }
        return at.stream().mapToLong(Long::longValue).toArray();
    }

    /** the server instant at which a packet the client sends at {@code clientMs} arrives (a blink holds it). */
    private static long joinArrival(Join j, double clientMs, long half) {
        if (clientMs >= j.blinkAtMs && clientMs < j.blinkAtMs + j.blinkMs) {
            clientMs = j.blinkAtMs + j.blinkMs;
        }
        return (long) clientMs + half;
    }

    /** a legit join must give no timer and no timerdeficit flag with any seed. */
    private static void joinLegit(String name, int seeds, java.util.function.Consumer<Join> setup) {
        long[] r = joinRuns(seeds, setup);
        expect2("timer: " + name + " -> clean (timer " + r[0] + "/" + seeds + ", deficit " + r[1]
                + ", buffer max " + r[3] / 10.0 + "/10)", r[0] == 0 && r[1] == 0);
    }

    /** a Timer must be flagged with every seed, by {@code deadlineMs} from the join. */
    private static void joinCheat(String name, int seeds, long deadlineMs,
                                  java.util.function.Consumer<Join> setup) {
        joinCheat(name, seeds, seeds, deadlineMs, setup);
    }

    /** a Timer must be flagged with at least {@code need} seeds, by {@code deadlineMs} from the join. */
    private static void joinCheat(String name, int seeds, int need, long deadlineMs,
                                  java.util.function.Consumer<Join> setup) {
        long[] r = joinRuns(seeds, setup);
        StringBuilder missed = new StringBuilder();
        for (int s = 1; s <= seeds; s++) {
            if ((r[5] & 1L << s) != 0) {
                missed.append(missed.length() == 0 ? ", missed seeds " : " ").append(s);
            }
        }
        expect2("timer: " + name + " -> caught (" + r[0] + "/" + seeds + ", within "
                + (r[2] < 0 ? "-" : String.format(java.util.Locale.ROOT, "%.1f s", r[2] / 1000.0))
                + (r[4] < 0 ? "" : ", the missed ones reach buffer " + r[4] / 10.0 + "/10") + missed + ")",
                r[0] >= need && r[2] <= deadlineMs);
    }

    /**
     * {sessions with a timer flag, sessions with a timerdeficit flag, latest first timer flag in ms, highest
     * timer A buffer x10 of all, highest timer A buffer x10 of the sessions with no flag (-1 = none), bit s set
     * for each seed s with no timer flag}.
     */
    private static long[] joinRuns(int seeds, java.util.function.Consumer<Join> setup) {
        long[] r = {0, 0, -1, 0, -1, 0};
        for (int s = 1; s <= seeds; s++) {
            Join j = new Join();
            j.seed = s;
            j.loadedMs = 1000 + 97L * s;
            setup.accept(j);
            boolean flagged = joinSession(j);
            long top = Math.round(j.maxBuffer * 10.0);
            r[3] = Math.max(r[3], top);
            if (!flagged) {
                r[4] = Math.max(r[4], top);
                r[5] |= 1L << s;
            }
            if (flagged) {
                r[0]++;
                r[2] = Math.max(r[2], j.firstFlag);
            }
            if (timerDeficitFlag) {
                r[1]++;
            }
        }
        return r;
    }

    /** one {@link #joinSession}. Server times in ms for what the server sends, client times for the rest. */
    private static final class Join {
        /** The client's behaviour: tick ends from 1.21.2, no PosRot reply and a quiet loaded tick from 26.3. */
        int protocol = PlayerData.PROTOCOL_26_3;
        /**
         * the protocol the client declares, 0 = {@link #protocol}. A 26.3 client behind ViaFabricPlus on a
         * 1.21.11 server behaves as a 26.3 and declares 774.
         */
        int declared;
        long seconds = 30;
        long rttMs;
        double fps = 60.0;
        /** The first client tick at or after this instant is the one in which the level counts as loaded. */
        long loadedMs = 1500;
        /** The frame of that tick: the first render of the world. */
        long firstRenderMs = 1500;
        /** The frames right after it, still slow (chunks being built). */
        long[] nextFrames = new long[0];
        /** Other stalls of the client: {start, duration}. */
        long[][] freezes = new long[0][];
        /** Teleports sent by the server (ms), 300 blocks away each. */
        long[] teleports = new long[0];
        /** The stall of the frame in which the client applies one of those teleports (the new chunks). */
        long teleportFreezeMs;
        /** Those teleports are setbacks instead: 1 block back from where the client is. */
        boolean setbacks;
        /** A blink: the client holds what it sends from this client instant for {@code blinkMs}, then sends it all. */
        long blinkAtMs;
        long blinkMs;
        /** Until this client instant after the load, heavy ticks (chunk meshes, lighting, the JIT); 0 = none. */
        long heavyUntilMs;
        /** The time of one of those ticks, {min, max} ms (the others take 0.5-2 ms). */
        double[] heavyWorkMs = {3.0, 8.0};
        /** The chance that one of those ticks holds a pause of 80-250 ms (GC) inside the tick loop. */
        double gcChance;
        /** The render of the frames in that period, {min, max} ms; null = the fps. */
        double[] heavyFrameMs;
        /**
         * the window in the background from this client instant on (two clients and the server on one PC):
         * frames of {@link #backgroundFrameMs}, irregular. null = never.
         */
        double[] backgroundFrameMs;
        long backgroundFromMs;
        /** Timer: {from, to, rate} in client ms. */
        double[][] rates = new double[0][];
        long seed = 1;
        /** Result: the server instant of the first timer flag, -1 if none. */
        long firstFlag = -1;
        /** Result: the highest buffer of timer A in the session. */
        double maxBuffer;
    }

    /**
     * a session from the join. At 0 the server sends JOIN_GAME and the teleport to the spawn, then a PING on
     * every tick. The client runs frame by frame like Minecraft.runTick: first the packets that arrived (PONG,
     * teleport confirmation and, below 26.3, the PosRot reply), then the ticks the DeltaTracker counted (at most
     * 10, the rest is lost), each one sent when it ends (heavy ones after the load, with GC pauses inside the
     * loop), then the render. Before the level is loaded no movement (26.3: tick ends only), and
     * on 26.3 the tick in which it becomes loaded sends none either; its frame is the first render of the world.
     *
     * @return true if timer A flagged
     */
    private static boolean joinSession(Join j) {
        PlayerData d = fresh();
        d.setClientProtocol(j.declared > 0 ? j.declared : j.protocol);
        Check timer = byName(d, "timer");
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        java.util.Random rnd = new java.util.Random(j.seed);
        long base = 5_000_000L;
        long half = j.rttMs / 2;
        long end = j.seconds * 1000L;
        boolean tickEnd = j.protocol >= PlayerData.PROTOCOL_1_21_2;
        boolean quietLoad = j.protocol >= PlayerData.PROTOCOL_26_3;
        // teleport ids from 1 (the spawn, with JOIN_GAME)
        long[] tpSent = new long[j.teleports.length + 2];
        double[] tpX = new double[tpSent.length];
        tpX[1] = 100.5;
        for (int i = 0; i < j.teleports.length; i++) {
            tpSent[i + 2] = j.teleports[i];
            tpX[i + 2] = 100.5 + 300.0 * (i + 1);
        }
        // {instant at the server, type, argument}: 0 PING sent, 1 PONG, 2 teleport sent, 3 confirmation,
        // 4 movement (x bits), 5 tick end. The server's sends go first, the stable sort keeps them first.
        List<long[]> events = new ArrayList<>();
        for (int id = 1; id < tpSent.length; id++) {
            events.add(new long[]{tpSent[id], 2, id});
        }
        long pingCount = end / 50;
        for (long k = 0; k < pingCount; k++) {
            events.add(new long[]{k * 50, 0, k});
        }
        double t = half;
        double lastFrame = t;
        double residual = 0.0;
        long pings = 0;
        int tps = 1;
        boolean loaded = false;
        int slowFrames = -1;
        double x = 100.5;
        while (t < end) {
            long out = joinArrival(j, t, half);
            double stall = 0.0;
            // 1. the packets that arrived, in order
            while (true) {
                double pingAt = pings < pingCount ? pings * 50.0 + half : Double.MAX_VALUE;
                double tpAt = tps < tpSent.length ? tpSent[tps] + half : Double.MAX_VALUE;
                if (Math.min(pingAt, tpAt) > t) {
                    break;
                }
                if (tpAt <= pingAt) {
                    int id = tps++;
                    events.add(new long[]{out, 3, id});
                    if (j.setbacks && id >= 2) {
                        tpX[id] = x - 1.0; // read by the replay below, at the server's send
                    }
                    x = tpX[id];
                    if (!quietLoad) {
                        events.add(new long[]{out, 4, Double.doubleToRawLongBits(x)});
                    }
                    if (id >= 2) {
                        stall = Math.max(stall, j.teleportFreezeMs);
                    }
                } else {
                    events.add(new long[]{out, 1, pings++});
                }
            }
            // 2. the ticks
            double rate = 1.0;
            for (double[] r : j.rates) {
                if (t >= r[0] && t < r[1]) {
                    rate = r[2];
                }
            }
            residual += (t - lastFrame) / 50.0 * rate;
            lastFrame = t;
            int ticks = (int) residual;
            residual -= ticks;
            double frame = 1000.0 / j.fps * (0.8 + 0.4 * rnd.nextDouble());
            if (slowFrames >= 0 && slowFrames < j.nextFrames.length) {
                frame = Math.max(frame, j.nextFrames[slowFrames++]);
            }
            // each tick takes its time: its packets leave when it ends, not all at the frame start
            double at = t;
            for (int i = 0; i < Math.min(10, ticks); i++) {
                boolean quiet = false;
                if (!loaded && t >= j.loadedMs) {
                    loaded = true;
                    quiet = quietLoad;
                    frame = Math.max(frame, j.firstRenderMs);
                    slowFrames = 0;
                }
                boolean heavy = loaded && t < j.heavyUntilMs;
                double work = heavy ? j.heavyWorkMs[0] + (j.heavyWorkMs[1] - j.heavyWorkMs[0]) * rnd.nextDouble()
                        : 0.5 + 1.5 * rnd.nextDouble();
                if (heavy && rnd.nextDouble() < j.gcChance) {
                    work += 80.0 + 170.0 * rnd.nextDouble();
                }
                at += work;
                long sent = joinArrival(j, at, half);
                if (loaded && !quiet) {
                    x += 0.2;
                    events.add(new long[]{sent, 4, Double.doubleToRawLongBits(x)});
                }
                if (tickEnd) {
                    events.add(new long[]{sent, 5, 0});
                }
            }
            if (loaded && t < j.heavyUntilMs && j.heavyFrameMs != null) {
                frame = Math.max(frame,
                        j.heavyFrameMs[0] + (j.heavyFrameMs[1] - j.heavyFrameMs[0]) * rnd.nextDouble());
            }
            if (j.backgroundFrameMs != null && t >= j.backgroundFromMs) {
                frame = Math.max(frame, j.backgroundFrameMs[0]
                        + (j.backgroundFrameMs[1] - j.backgroundFrameMs[0]) * rnd.nextDouble());
            }
            // 3. the render, after the ticks
            double next = at + frame + stall;
            for (long[] f : j.freezes) {
                if (f[0] < next && f[0] + f[1] > t) {
                    next = Math.max(next, f[0] + f[1]);
                }
            }
            t = next;
        }
        events.sort((a, b) -> Long.compare(a[0], b[0]));
        java.util.Map<Long, Integer> ids = new java.util.HashMap<>();
        for (long[] e : events) {
            Clock.set(base + e[0]);
            switch ((int) e[1]) {
                case 0: {
                    int id = tx.createForTest();
                    tx.onPingSent(id);
                    ids.put(e[2], id);
                    break;
                }
                case 1: {
                    Integer id = ids.get(e[2]);
                    if (id != null) {
                        tx.onPong(id);
                    }
                    break;
                }
                case 2:
                    if (e[2] == 1) {
                        d.onRespawnPacket(true); // JOIN_GAME
                    }
                    d.onTeleportSent((int) e[2], tpX[(int) e[2]], 64.0, 100.5, false, false, false, 0f, 0f,
                            true, true);
                    break;
                case 3:
                    d.onTeleportConfirm((int) e[2]);
                    break;
                case 4: {
                    // like RotationListener.handleFlying (the PosRot reply to a confirmation is taken first)
                    double mx = Double.longBitsToDouble(e[2]);
                    boolean reply = d.takeTeleportReply();
                    d.handleTickPacket(false);
                    d.countMovePacket(reply);
                    d.rememberPacketPosition(mx, 64.0, 100.5);
                    d.handleMovement(64.0, mx, 100.5, true);
                    break;
                }
                default:
                    d.onTickEnd();
                    break;
            }
            j.maxBuffer = Math.max(j.maxBuffer, timer.getBuffer());
            if (j.firstFlag < 0 && flags.stream().anyMatch(f -> f.startsWith("timer:"))) {
                j.firstFlag = e[0];
            }
        }
        Clock.release();
        timerDeficitFlag = flags.stream().anyMatch(f -> f.startsWith("timerdeficit:"));
        return flags.stream().anyMatch(f -> f.startsWith("timer:"));
    }

    /**
     * the benches run without the plugin, so every check reads the fallback written in its code
     * ({@code setting("key", fallback)}), while the servers read config.yml. A fallback that differs from the
     * shipped config.yml means the benches measure another threshold than production. Every numeric literal
     * fallback of a check is compared with checks.&lt;name&gt;.&lt;key&gt; of config.yml (and of its Italian copy,
     * lang/config-it.yml), except the differences kept on purpose, which must still differ.
     */
    private static void configFallbacks() {
        // differences kept on purpose, key -> code fallback (none today: speed.iceMultiplier was 2.5 in older versions,
        // the benches are clean on ice with the shipped 1.1)
        java.util.Map<String, Double> wanted = java.util.Map.of();
        java.util.Map<String, org.bukkit.configuration.file.YamlConfiguration> configs = new java.util.LinkedHashMap<>();
        for (String file : new String[]{"config.yml", "lang/config-it.yml"}) {
            try (java.io.InputStream in = Units.class.getClassLoader().getResourceAsStream(file)) {
                configs.put(file, org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                        new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)));
            } catch (Exception broken) {
                expect2("fallbacks: " + file + " readable (" + broken + ")", false);
                return;
            }
        }
        // super(data, "Category", "name") and setting("key", literal); written with character classes, no escapes
        java.util.regex.Pattern owner = java.util.regex.Pattern.compile(
                "super[(][ ]*[A-Za-z_]+[ ]*,[ ]*\"[^\"]*\"[ ]*,[ ]*\"([A-Za-z0-9]+)\"");
        java.util.regex.Pattern call = java.util.regex.Pattern.compile(
                "setting[(]\"([A-Za-z0-9]+)\",[ ]*(-?[0-9][0-9_.]*(?:[eE]-?[0-9]+)?)[dDfF]?[ ]*[)]");
        java.util.List<String> differ = new java.util.ArrayList<>();
        java.util.Set<String> stillWanted = new java.util.HashSet<>();
        int[] counts = new int[3]; // fallbacks compared, checks with fallbacks, files skipped (not one check name)
        java.util.List<java.nio.file.Path> sources;
        try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(
                java.nio.file.Paths.get("src", "main", "java", "dev", "prisma", "ac"))) {
            sources = walk.filter(f -> f.toString().endsWith(".java")).sorted().collect(java.util.stream.Collectors.toList());
        } catch (java.io.IOException broken) {
            expect2("fallbacks: sources readable (" + broken + ")", false);
            return;
        }
        java.util.Map<java.nio.file.Path, String> texts = new java.util.LinkedHashMap<>();
        java.util.Map<java.nio.file.Path, java.util.Set<String>> owners = new java.util.HashMap<>();
        for (java.nio.file.Path source : sources) {
            try {
                String text = java.nio.file.Files.readString(source);
                texts.put(source, text);
                java.util.Set<String> names = new java.util.TreeSet<>();
                java.util.regex.Matcher o = owner.matcher(text);
                while (o.find()) {
                    names.add(o.group(1));
                }
                owners.put(source, names);
            } catch (java.io.IOException broken) {
                expect2("fallbacks: " + source + " readable", false);
            }
        }
        for (java.util.Map.Entry<java.nio.file.Path, String> entry : texts.entrySet()) {
            String file = entry.getKey().getFileName().toString();
            java.util.regex.Matcher calls = call.matcher(entry.getValue());
            // Check.java: punishable, vlWeight, combatOnly are set per check in config.yml on purpose
            if (file.equals("Check.java") || !calls.find()) {
                continue;
            }
            java.util.Set<String> checksHere = new java.util.TreeSet<>(owners.get(entry.getKey()));
            // for an abstract base: the text of each check extending it (a key it sets itself overrides the base's)
            java.util.Map<String, String> subclassText = new java.util.HashMap<>();
            if (checksHere.isEmpty()) {
                // an abstract base (AdvantageCheck): its fallbacks belong to every check that extends it
                java.util.regex.Pattern sub = java.util.regex.Pattern.compile(
                        "extends[ ]+" + file.replace(".java", "") + "[^A-Za-z0-9_]");
                for (java.util.Map.Entry<java.nio.file.Path, String> other : texts.entrySet()) {
                    if (sub.matcher(other.getValue()).find() && owners.get(other.getKey()).size() == 1) {
                        String name = owners.get(other.getKey()).iterator().next();
                        checksHere.add(name);
                        subclassText.put(name, other.getValue());
                    }
                }
            } else if (checksHere.size() > 1) {
                checksHere.clear();
            }
            if (checksHere.isEmpty()) {
                counts[2]++;
                continue;
            }
            counts[1] += checksHere.size();
            for (String check : checksHere) {
                String own = subclassText.get(check);
                calls.reset();
                while (calls.find()) {
                    if (own != null && own.contains("setting(\"" + calls.group(1) + "\",")) {
                        continue;
                    }
                    compareFallback(check + "." + calls.group(1), calls.group(2), configs, wanted, differ, stillWanted, counts);
                }
            }
        }
        // checks whose settings another class reads through value(key, fallback): file, receiver, check name
        String[][] delegates = {{"TimerCheck.java", "deficit", "timerdeficit"}, {"ModCheckService.java", "check", "modcheck"}};
        java.util.List<String> silentDelegates = new java.util.ArrayList<>();
        for (String[] d : delegates) {
            java.util.regex.Pattern read = java.util.regex.Pattern.compile(
                    d[1] + "[.]value[(]\"([A-Za-z0-9]+)\",[ ]*(-?[0-9][0-9_.]*(?:[eE]-?[0-9]+)?)[dDfF]?[ ]*[)]");
            int before = counts[0];
            for (java.util.Map.Entry<java.nio.file.Path, String> entry : texts.entrySet()) {
                if (entry.getKey().getFileName().toString().equals(d[0])) {
                    java.util.regex.Matcher m = read.matcher(entry.getValue());
                    while (m.find()) {
                        compareFallback(d[2] + "." + m.group(1), m.group(2), configs, wanted, differ, stillWanted, counts);
                    }
                }
            }
            if (counts[0] == before) {
                silentDelegates.add(d[0] + " -> " + d[2]);
            }
        }
        expect2("code fallbacks equal to config.yml and config-it.yml (" + counts[0] + " comparisons, " + counts[1]
                + " assignments to checks)" + (differ.isEmpty() ? "" : ": " + differ), differ.isEmpty() && counts[0] > 1000);
        expect2("intended fallbacks still different from config.yml " + wanted.keySet(), stillWanted.equals(wanted.keySet()));
        expect2("fallbacks: files with setting() and without a single check name (" + counts[2] + ")", counts[2] == 0);
        expect2("fallbacks read by another class (timerdeficit, modcheck) compared" + (silentDelegates.isEmpty() ? ""
                : ": no comparison for " + silentDelegates), silentDelegates.isEmpty());
    }

    /** one code fallback against checks.&lt;key&gt; of each config file (see {@link #configFallbacks}). */
    private static void compareFallback(String key, String literal,
                                        java.util.Map<String, org.bukkit.configuration.file.YamlConfiguration> configs,
                                        java.util.Map<String, Double> wanted, java.util.List<String> differ,
                                        java.util.Set<String> stillWanted, int[] counts) {
        double code = Double.parseDouble(literal.replace("_", ""));
        for (java.util.Map.Entry<String, org.bukkit.configuration.file.YamlConfiguration> c : configs.entrySet()) {
            String path = "checks." + key;
            if (!c.getValue().isInt(path) && !c.getValue().isLong(path) && !c.getValue().isDouble(path)) {
                continue;
            }
            counts[0]++;
            double value = c.getValue().getDouble(path);
            if (Math.abs(value - code) > 1.0e-9) {
                if (wanted.containsKey(key) && Math.abs(wanted.get(key) - code) < 1.0e-9) {
                    stillWanted.add(key);
                } else {
                    differ.add(key + " code " + literal + " " + c.getKey() + " " + value);
                }
            }
        }
    }

    /**
     * signal C of the timer (timerdeficit), the slowed-down game (timer under 1.0), on a 1.21.2+ client
     * simulated frame by frame ({@link SlowClient}). Caught: 0.5x-0.95x, also only far from the enemy. Clean: low
     * FPS, minimized window, freezes with ticks really lost, bad networks, server lag, /tick, the clients without a
     * tick end of their own, and the sessions of timer A with a 1.21.2+ client.
     */
    private static void timerDeficit() {
        System.out.println("--- timer C (timerdeficit): the slowed-down game");
        double[] worst = {Double.NEGATIVE_INFINITY};
        dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = over -> worst[0] = Math.max(worst[0], over);
        try {
            Bench.Net rtt86 = new Bench.Net("rtt 86", 43, 0, 0, 0);
            for (double rate : new double[]{0.5, 0.8, 0.9, 0.95}) {
                SlowClient c = new SlowClient(rtt86);
                c.rate = t -> rate;
                long at = c.run();
                expect2("timer C: client at " + rate + "x (rtt 86, 60 FPS) -> caught" + caughtAt(at), at >= 0);
            }
            for (double rate : new double[]{0.8, 0.9}) {
                int caught = 0;
                long last = 0L;
                for (long seed = 1; seed <= 5; seed++) {
                    SlowClient c = new SlowClient(Scenarios.JITTER);
                    c.rate = t -> rate;
                    c.seed = seed;
                    long at = c.run();
                    if (at >= 0) {
                        caught++;
                        last = Math.max(last, at);
                    }
                }
                expect2("timer C: client at " + rate + "x, jitter network 0-90 ms -> caught in " + caught + "/5"
                        + caughtAt(caught > 0 ? last : -1L), caught == 5);
            }
            // how far the threshold reaches: information, not a test
            for (double rate : new double[]{0.9, 0.95}) {
                StringBuilder line = new StringBuilder("info   timer C at " + rate + "x, caught with rtt:");
                for (int rtt : new int[]{86, 150, 200, 250, 300, 400}) {
                    SlowClient c = new SlowClient(new Bench.Net("rtt " + rtt, rtt / 2, 0, 0, 0));
                    c.rate = t -> rate;
                    long at = c.run();
                    line.append(' ').append(rtt).append(at >= 0 ? " yes (" + at / 1000 + " s)," : " no,");
                }
                int caught = 0;
                for (long seed = 1; seed <= 5; seed++) {
                    SlowClient c = new SlowClient(Scenarios.JITTER);
                    c.rate = t -> rate;
                    c.seed = seed;
                    caught += c.run() >= 0 ? 1 : 0;
                }
                System.out.println(line + " jitter network " + caught + "/5");
            }
            // 0.9x only far from the enemy (14 s every 34 s), 1.0x near it: 3 minutes
            SlowClient far = new SlowClient(rtt86);
            far.durationMs = 180_000L;
            far.rate = t -> t % 34_000L < 14_000L ? 0.9 : 1.0;
            long farAt = far.run();
            expect2("timer C: 0.9x for 14 s every 34 s, 1.0x near the enemy -> caught" + caughtAt(farAt), farAt >= 0);
            System.out.println("info   timer C: the cheater closest to the threshold exceeds it by "
                    + Math.round(cheatLowest(rtt86) * 10.0) / 10.0 + " ticks (0.95x, rtt 86)");

            worst[0] = Double.NEGATIVE_INFINITY;
            deficitClean("honest 1.0x, 60 FPS, rtt 86", seed -> new SlowClient(rtt86));
            for (int fps = 1; fps <= 5; fps++) {
                int f = fps;
                deficitClean("honest at " + fps + " FPS, jitter network", seed -> {
                    SlowClient c = new SlowClient(Scenarios.JITTER);
                    c.fps = f;
                    c.fpsJitter = 0.3;
                    return c;
                });
            }
            deficitClean("minimized window (irregular 10 FPS)", seed -> {
                SlowClient c = new SlowClient(Scenarios.JITTER);
                c.fps = 10.0;
                c.fpsJitter = 0.5;
                return c;
            });
            deficitClean("0.6-0.95 s stalls every 4 s (ticks lost) and one of 5 s", seed -> {
                SlowClient c = new SlowClient(Scenarios.JITTER);
                long[][] freezes = new long[30][];
                for (int i = 0; i < 29; i++) {
                    freezes[i] = new long[]{3000L + i * 4000L, 600L + (i * 7919L + seed * 31L) % 350L};
                }
                freezes[29] = new long[]{60_500L, 5000L};
                c.freezes = freezes;
                return c;
            });
            deficitClean("network with 250 ms stalls (STALLS)", seed -> new SlowClient(Scenarios.STALLS));
            deficitClean("terrible network (TERRIBLE)", seed -> new SlowClient(Scenarios.TERRIBLE));
            deficitClean("terrible network at 3 FPS with stalls every 4 s", seed -> {
                SlowClient c = new SlowClient(Scenarios.TERRIBLE);
                c.fps = 3.0;
                c.fpsJitter = 0.3;
                long[][] freezes = new long[29][];
                for (int i = 0; i < freezes.length; i++) {
                    freezes[i] = new long[]{3000L + i * 4000L, 700L};
                }
                c.freezes = freezes;
                return c;
            });
            deficitClean("server lagging (0.3 s every 2 s, 0.9 s every 7 s)", seed -> {
                SlowClient c = new SlowClient(Scenarios.JITTER);
                List<long[]> stalls = new ArrayList<>();
                for (long t = 1000L; t < c.durationMs; t += 2000L) {
                    stalls.add(new long[]{t, 300L});
                }
                for (long t = 4500L; t < c.durationMs; t += 7000L) {
                    stalls.add(new long[]{t, 900L});
                }
                c.serverStalls = stalls.toArray(new long[0][]);
                return c;
            });
            System.out.println("info   timer C: the honest case closest to the threshold stays below it by "
                    + Math.round(-worst[0] * 10.0) / 10.0 + " ticks");

            // /tick: the server at 10 tick/s, the client follows it (0.5x of 20)
            long base = 5_000_000L;
            dev.prisma.ac.check.movement.TimerCheck.testTickRate = () -> 10.0;
            deficitClean("/tick rate 10, the client follows it (0.5x)", seed -> {
                SlowClient c = new SlowClient(rtt86);
                c.rate = t -> 0.5;
                return c;
            });
            dev.prisma.ac.check.movement.TimerCheck.testTickRate = () -> -1.0;
            deficitClean("/tick freeze, the client slows down", seed -> {
                SlowClient c = new SlowClient(rtt86);
                c.rate = t -> 0.3;
                return c;
            });
            // the cache of the tick rate (250 ms) changes after the client: 0.2 s of 0.5x counted at 20
            dev.prisma.ac.check.movement.TimerCheck.testTickRate =
                    () -> Clock.millis() - base < 30_250L || Clock.millis() - base >= 70_000L ? 20.0 : 10.0;
            deficitClean("/tick rate 10 for 40 s, then 20 again", seed -> {
                SlowClient c = new SlowClient(rtt86);
                c.rate = t -> t >= 30_050L && t < 70_050L ? 0.5 : 1.0;
                return c;
            });
            dev.prisma.ac.check.movement.TimerCheck.testTickRate = null;

            // without a tick end of their own: the signal is not there
            for (int protocol : new int[]{767, -1}) {
                SlowClient c = new SlowClient(rtt86);
                c.rate = t -> 0.5;
                c.protocol = protocol;
                expect2("timer C: client " + (protocol < 0 ? "of unknown version" : "1.21.1 (ViaVersion)")
                        + " at 0.5x -> excluded", c.run() < 0);
            }
            SlowClient bedrock = new SlowClient(rtt86);
            bedrock.rate = t -> 0.5;
            bedrock.bedrock = true;
            expect2("timer C: Bedrock client (Floodgate) at 0.5x -> excluded", bedrock.run() < 0);

            // the sessions of timer A with a 1.21.2+ client: timer A unchanged, timer C clean
            timerProtocol = PlayerData.PROTOCOL_26_1;
            boolean join = timerSession(30, 1.0, new long[][]{{2000, 1500, 0}, {4000, 800, 0}, {5500, 1200, 0},
                    {7200, 600, 0}, {8500, 900, 0}}, 86);
            expect2("timer C: join with 5 client stalls (1.21.2+) -> clean", !join && !timerDeficitFlag);
            long[][] laggy = new long[20][];
            for (int i = 0; i < laggy.length; i++) {
                laggy[i] = new long[]{2000 + i * 3000L, 400 + (i % 4) * 250L, 0};
            }
            boolean pc = timerSession(70, 1.0, laggy, 150);
            expect2("timer C: slow PC, a stall every 3 s (ping 150, 1.21.2+) -> clean", !pc && !timerDeficitFlag);
            List<Long> honest = new ArrayList<>();
            boolean steady = timerScheduleSession(honest, (long) timerTicks(honest, 0.0, 800, 1.0), 86);
            expect2("timer C: honest at 1.0x for 40 s (1.21.2+) -> clean", !steady && !timerDeficitFlag);
            boolean fast = timerSession(30, 1.15, new long[0][], 86);
            expect2("timer C: 1.15x stays with timer A (1.21.2+) -> A caught, C clean", fast && !timerDeficitFlag);
        } finally {
            timerProtocol = -1;
            dev.prisma.ac.check.movement.TimerCheck.testTickRate = null;
            dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = null;
        }
    }

    private static String caughtAt(long at) {
        return at >= 0 ? " (at second " + at / 1000 + ")" : "";
    }

    /** the smallest excess over the threshold of a suspicious window of a 0.95x client. */
    private static double cheatLowest(Bench.Net net) {
        double[] lowest = {Double.POSITIVE_INFINITY};
        java.util.function.DoubleConsumer before = dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe;
        dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = over -> lowest[0] = Math.min(lowest[0], over);
        try {
            SlowClient c = new SlowClient(net);
            c.rate = t -> 0.95;
            c.run();
        } finally {
            dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = before;
        }
        return lowest[0];
    }

    /** an honest client must stay clean on 10 sessions with different seeds. */
    private static void deficitClean(String name, java.util.function.LongFunction<SlowClient> make) {
        int flagged = 0;
        int timerA = 0;
        double[] closest = {Double.NEGATIVE_INFINITY};
        java.util.function.DoubleConsumer before = dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe;
        dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = over -> {
            closest[0] = Math.max(closest[0], over);
            if (before != null) {
                before.accept(over);
            }
        };
        try {
            for (long seed = 1; seed <= 10; seed++) {
                SlowClient c = make.apply(seed);
                c.seed = seed;
                if (c.run() >= 0) {
                    flagged++;
                }
                timerA += c.timerFlags;
            }
        } finally {
            dev.prisma.ac.check.movement.TimerCheck.testDeficitProbe = before;
        }
        String under = closest[0] == Double.NEGATIVE_INFINITY ? "no window judged"
                : "under the threshold by " + Math.round(-closest[0] * 10.0) / 10.0 + " ticks";
        expect2("timer C: " + name + " -> clean (" + under + ")" + (flagged > 0 ? ", flags in " + flagged + "/10" : ""),
                flagged == 0);
        if (timerA > 0) {
            System.out.println("info   (timer A/B: " + timerA + " flags in these 10 sessions)");
        }
    }

    /**
     * a 1.21.2+ client for timer C, frame by frame. At each frame it answers the PINGs that reached it and then
     * closes the ticks due at its speed (at most 10 per frame, the rest is lost, like Minecraft), all in one flush.
     * The network delays each PING and each flush (latency, jitter, a stall every few 50 ms slots) and keeps the
     * order; the server sends a PING every 50 ms except while it is stalled.
     */
    private static final class SlowClient {
        final Bench.Net net;
        long durationMs = 120_000L;
        int protocol = PlayerData.PROTOCOL_26_1;
        boolean bedrock;
        /** Client tick speed at instant t (ms). */
        java.util.function.LongToDoubleFunction rate = t -> 1.0;
        double fps = 60.0;
        /** Each frame lasts 1000/fps times 1 +- this. */
        double fpsJitter = 0.1;
        /** {start, duration} ms: no frame in between. */
        long[][] freezes = new long[0][];
        /** {start, duration} ms: the server sends no PING. */
        long[][] serverStalls = new long[0][];
        long seed = 21L;
        int timerFlags;

        SlowClient(Bench.Net net) {
            this.net = net;
        }

        private long delay(java.util.Random random, long at) {
            long d = net.latency + (net.jitter > 0 ? random.nextInt(net.jitter + 1) : 0);
            if (net.stallEvery > 0 && at >= 50L && (at / 50L) % net.stallEvery == 0) {
                d += net.stallMs;
            }
            return d;
        }

        /** Plays the session; returns the instant (ms) of the first timerdeficit flag, -1 if none. */
        long run() {
            PlayerData d = fresh();
            if (bedrock) {
                d = new PlayerData(new UUID(0L, 21L), "bedrock");
            }
            if (protocol > 0) {
                d.setClientProtocol(protocol);
            }
            java.util.Random random = new java.util.Random(seed);
            // {instant at the server, 0 sent by the server / 1 from the client, order, 0 PING / 1 PONG / 2 tick end,
            // PING index}
            List<long[]> events = new ArrayList<>();
            List<long[]> pings = new ArrayList<>(); // {sent, reaches the client}
            long lastDown = 0L;
            for (long s = 0L; s < durationMs; s += 50L) {
                boolean stalled = false;
                for (long[] st : serverStalls) {
                    stalled |= s >= st[0] && s < st[0] + st[1];
                }
                if (stalled) {
                    continue;
                }
                long reach = Math.max(lastDown, s + delay(random, s));
                lastDown = reach;
                events.add(new long[]{s, 0, 0, 0, pings.size()});
                pings.add(new long[]{s, reach});
            }
            double frame = 1000.0 / fps;
            double t = 0.0;
            double due = 0.0;
            int answered = 0;
            long lastUp = 0L;
            long order = 0L;
            while (true) {
                double next = t + frame * (1.0 + fpsJitter * (2.0 * random.nextDouble() - 1.0));
                for (long[] f : freezes) {
                    if (next > f[0] && t < f[0] + f[1]) {
                        next = Math.max(next, f[0] + f[1]);
                    }
                }
                if (next >= durationMs) {
                    break;
                }
                due += (next - t) * rate.applyAsDouble((long) next) / 50.0;
                t = next;
                long now = (long) t;
                long arrive = Math.max(lastUp, now + delay(random, now));
                lastUp = arrive;
                while (answered < pings.size() && pings.get(answered)[1] <= now) {
                    events.add(new long[]{arrive, 1, order++, 1, answered++});
                }
                int ticks = (int) due;
                due -= ticks;
                for (int i = 0; i < Math.min(10, ticks); i++) {
                    events.add(new long[]{arrive, 1, order++, 2, 0});
                }
            }
            events.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0])
                    : a[1] != b[1] ? Long.compare(a[1], b[1]) : Long.compare(a[2], b[2]));
            dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
            int[] ids = new int[pings.size()];
            long base = 5_000_000L;
            long first = -1L;
            int seen = 0;
            for (long[] e : events) {
                Clock.set(base + e[0]);
                if (e[3] == 0) {
                    int id = tx.createForTest();
                    tx.onPingSent(id);
                    ids[(int) e[4]] = id;
                } else if (e[3] == 1) {
                    tx.onPong(ids[(int) e[4]]);
                } else {
                    d.onTickEnd();
                    for (; seen < flags.size(); seen++) {
                        if (first < 0 && flags.get(seen).startsWith("timerdeficit:")) {
                            first = e[0];
                        }
                    }
                }
            }
            Clock.release();
            timerFlags = (int) flags.stream().filter(f -> f.startsWith("timer:")).count();
            return first;
        }
    }

    /**
     * 0.12.1: the menu explanations (lang/it.yml, lang/en.yml). Every check and every numeric parameter of the
     * default config.yml (except those of the top buttons) explains what it does, raising it and lowering it, in
     * both languages; Italian without accented letters, like the rest of the plugin.
     */
    private static void guiExplanations() {
        java.util.Set<String> managed = java.util.Set.of("enabled", "alerts", "sensitivity", "punishable", "autoPunish",
                "hitCancelMs", "vlWeight", "punishAfter");
        org.bukkit.configuration.file.YamlConfiguration factory;
        try (java.io.InputStream in = Units.class.getClassLoader().getResourceAsStream("config.yml")) {
            factory = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception broken) {
            expect2("explanations: factory config.yml readable (" + broken + ")", false);
            return;
        }
        org.bukkit.configuration.ConfigurationSection checks = factory.getConfigurationSection("checks");
        for (String code : new String[]{"it", "en"}) {
            int checkCount = 0;
            int paramCount = 0;
            List<String> missing = new ArrayList<>();
            List<String> notAscii = new ArrayList<>();
            for (String check : checks.getKeys(false)) {
                checkCount++;
                List<String> what = dev.prisma.ac.gui.Lang.checkWhat(code, check);
                if (what.isEmpty()) {
                    missing.add(check);
                }
                for (String line : what) {
                    if (code.equals("it") && !line.chars().allMatch(c -> c < 128)) {
                        notAscii.add(check);
                    }
                }
                org.bukkit.configuration.ConfigurationSection section = checks.getConfigurationSection(check);
                for (String key : section.getKeys(false)) {
                    if (managed.contains(key) || !(section.isInt(key) || section.isLong(key) || section.isDouble(key))) {
                        continue;
                    }
                    paramCount++;
                    dev.prisma.ac.gui.Lang.Param param = dev.prisma.ac.gui.Lang.param(code, check, key);
                    if (param == null || param.what().isBlank() || param.up().isBlank() || param.down().isBlank()) {
                        missing.add(check + "." + key);
                    } else if (code.equals("it") && !(param.what() + param.up() + param.down()).chars().allMatch(c -> c < 128)) {
                        notAscii.add(check + "." + key);
                    }
                }
            }
            expect2("explanations " + code + ": " + checkCount + " checks and " + paramCount + " parameters, missing "
                    + missing.size() + (missing.isEmpty() ? "" : " " + missing.subList(0, Math.min(6, missing.size()))),
                    missing.isEmpty());
            if (code.equals("it")) {
                expect2("explanations it: no accented letters (e', piu', perche')" + (notAscii.isEmpty() ? ""
                        : " " + notAscii.subList(0, Math.min(6, notAscii.size()))), notAscii.isEmpty());
            }
        }
        dev.prisma.ac.gui.Lang.Param fly = dev.prisma.ac.gui.Lang.param("en", "fly", "maxBuffer");
        List<String> lines = fly == null ? List.of() : dev.prisma.ac.gui.Lang.paramLines(fly, false);
        expect2("explanations: a parameter has what it does, raising and lowering (fly.maxBuffer: " + lines.size() + " lines)",
                lines.size() == 3);
    }

    /** 0.12.1: the map of special blocks for the bursts after a network silence (frozen lake video). */
    private static void nearbySpecials() {
        World lake = Scenarios.frozenLake();
        dev.prisma.ac.data.NearbySpecials.Cells cells = (x, y, z) -> lake.isWater(x, y, z)
                || dev.prisma.ac.data.NearbySpecials.specialName(lake.nameAt(x + 0.5, y + 0.5, z + 0.5));
        dev.prisma.ac.data.NearbySpecials map = dev.prisma.ac.data.NearbySpecials.build(7.5, 64.0, 0.5, 0L, cells);
        expect2("map: inside the water hole (y 63.5) -> touches", map.touches(9.5, 63.5, 0.5, 0.3, 1.8) == 1);
        expect2("map: on the ice next to the hole -> clean", map.touches(6.5, 64.0, 0.5, 0.3, 1.8) == 0);
        expect2("map: half a block above the hole's water -> clean (no free fly)",
                map.touches(9.5, 64.4, 0.5, 0.3, 1.8) == 0);
        expect2("map: 10 blocks further on -> off the map (judged)", map.touches(17.5, 64.0, 0.5, 0.3, 1.8) == -1);
        expect2("map: slime, beds and vines recognized, ice not",
                dev.prisma.ac.data.NearbySpecials.specialName("SLIME_BLOCK")
                        && dev.prisma.ac.data.NearbySpecials.specialName("RED_BED")
                        && dev.prisma.ac.data.NearbySpecials.specialName("WEEPING_VINES_PLANT")
                        && !dev.prisma.ac.data.NearbySpecials.specialName("ICE"));

        dev.prisma.ac.data.MovementContext c = new dev.prisma.ac.data.MovementContext();
        dev.prisma.ac.data.NearbySpecials.maintain(c, 50L, 7.5, 64.0, 0.5, 1000L, cells);
        boolean noneWhileMoving = c.nearby == null;
        dev.prisma.ac.data.NearbySpecials.maintain(c, 200L, 7.5, 64.0, 0.5, 1150L, cells);
        boolean builtInSilence = c.nearby != null;
        dev.prisma.ac.data.NearbySpecials first = c.nearby;
        dev.prisma.ac.data.NearbySpecials.maintain(c, 700L, 7.5, 64.0, 0.5, 1650L, cells);
        boolean keptBeforeRefresh = c.nearby == first;
        dev.prisma.ac.data.NearbySpecials.maintain(c, 20L, 7.5, 64.0, 0.5, 1700L, cells);
        dev.prisma.ac.data.NearbySpecials.maintain(c, 30L, 7.5, 64.0, 0.5, 2000L, cells);
        boolean keptAfterBurst = c.nearby != null;
        dev.prisma.ac.data.NearbySpecials.maintain(c, 40L, 7.5, 64.0, 0.5, 2300L, cells);
        boolean droppedLater = c.nearby == null;
        dev.prisma.ac.data.NearbySpecials.maintain(c, 30_000L, 7.5, 64.0, 0.5, 40_000L, cells);
        boolean noneWhenIdle = c.nearby == null;
        expect2("map: nothing while packets arrive, created in the silence, stays 0.5 s after the burst, then gone",
                noneWhileMoving && builtInSilence && keptBeforeRefresh && keptAfterBurst && droppedLater);
        expect2("map: player standing still for 30 s (not lag) -> no map", noneWhenIdle);
    }

    /**
     * 0.12.1: PING ids restart every 65536 (about an hour). The reply of an old marked PING with the
     * same id stayed stored: after an hour pingspoof flagged every keepalive "held back 3,123,151 ms".
     */
    /**
     * 0.12.1 (found with a Baritone test run): breaking powder snow from inside. 2 deep: feet at 61, eyes at 62.62, inside
     * the snow cell (62); looking down vanilla declares the "up" face (1), sideways the opposite one. Before it was
     * "hidden face" (nuker C); outside the block the faces turned the other way stay hidden.
     */
    private static void nukerEyesInside() {
        double[] eyes = {1.27, 1.62};
        boolean inside = true;
        for (int face = 0; face < 6; face++) {
            inside &= !dev.prisma.ac.check.world.NukerCheck.faceHidden(face, 10, 62, 0, 10.5, 61.0, 0.5,
                    eyes[0], eyes[1], 0.03);
        }
        check("nuker C: eyes inside the broken block (powder snow) -> no hidden face", inside, "");
        // outside: standing on top of the block (feet at 63), the bottom face (0) is hidden, the top one (1) is not
        boolean outside = dev.prisma.ac.check.world.NukerCheck.faceHidden(0, 10, 62, 0, 10.5, 63.0, 0.5,
                eyes[0], eyes[1], 0.03)
                && !dev.prisma.ac.check.world.NukerCheck.faceHidden(1, 10, 62, 0, 10.5, 63.0, 0.5,
                eyes[0], eyes[1], 0.03);
        check("nuker C: outside the block the turned face stays hidden", outside, "");
    }

    /**
     * 0.12.1: Q key held down (the system key repeat, ~30 per second): drop + swing, 1 or 2 per
     * tick. It is not an autoclicker. An autoclicker at 30 CPS is still caught, even if it tries to excuse itself by
     * sending a drop before the hit (attack in between: the swing counts).
     */
    private static void dropSwings() {
        dev.prisma.ac.data.PacketSignal drop = new dev.prisma.ac.data.PacketSignal(
                dev.prisma.ac.data.PacketSignal.Type.DROP, 0);
        dev.prisma.ac.data.PacketSignal swing = new dev.prisma.ac.data.PacketSignal(
                dev.prisma.ac.data.PacketSignal.Type.SWING, 0);
        dev.prisma.ac.data.PacketSignal attack = new dev.prisma.ac.data.PacketSignal(
                dev.prisma.ac.data.PacketSignal.Type.ATTACK, 99);
        for (int mode = 0; mode < 3; mode++) {
            PlayerData d = fresh();
            Clock.set(5_000_000L);
            for (int tick = 0; tick < 300; tick++) {
                int n = tick % 2 == 0 ? 2 : 1;
                for (int k = 0; k < n; k++) {
                    if (mode == 0) {
                        d.handlePacketSignal(drop);
                        d.handlePacketSignal(swing);
                    } else if (mode == 1) {
                        d.handlePacketSignal(swing);
                    } else {
                        d.handlePacketSignal(drop);
                        d.handlePacketSignal(attack);
                        d.handlePacketSignal(swing);
                    }
                }
                Clock.set(Clock.millis() + 50L);
                d.onTickEnd();
            }
            expect(mode == 0 ? "autoclicker: Q key held down (drop + swing, 30 per second)"
                    : mode == 1 ? "autoclicker: 30 CPS without drop" : "autoclicker: 30 CPS with a drop before the hit",
                    "autoclicker", mode != 0);
        }
    }

    /**
     * left button held while digging a tunnel. After every broken block the vanilla client waits 5 ticks
     * (MultiPlayerGameMode.destroyDelay) before the next START, and in each of them continueDestroyBlock returns
     * true: one swing per tick and no dig packet. The swings 3-5 ticks after FINISHED used to count as clicks 1 tick
     * apart: autoclicker B, C or D. Blocks of 2, 6 and 23 ticks; the crosshair straight on the next
     * block, or 3 ticks on air first (the delay only runs down on a block); a 1.21.2+ client and one without tick
     * end. An autoclicker that digs a block between its bursts is still caught.
     */
    private static void tunnelSwings() {
        long clockBefore = Clock.millis(); // the tests after this one keep the clock dropSwings left them
        for (int modern = 1; modern >= 0; modern--) {
            String client = modern == 1 ? " (1.21.11)" : " (1.21.1)";
            StringBuilder legit = new StringBuilder();
            for (int digTicks : new int[]{2, 6, 23}) {
                for (int air = 0; air <= 3; air += 3) {
                    String found = tunnel(modern == 1, digTicks, air, 0, false);
                    if (!found.isEmpty()) {
                        legit.append(digTicks).append(" ticks, ").append(air).append(" in the air: ").append(found)
                                .append("; ");
                    }
                }
            }
            check("autoclicker: tunnel with the left button held, 2/6/23 tick blocks" + client, legit.length() == 0,
                    legit.length() == 0 ? "(no flag)" : legit.toString());
            String inAir = tunnel(modern == 1, 6, 0, 40, false);
            String onEntity = tunnel(modern == 1, 6, 0, 40, true);
            check("autoclicker: one block and then 40 clicks at 20 CPS, in the air or on an entity" + client,
                    !inAir.isEmpty() && !onEntity.isEmpty(), "in the air " + clickerTests(inAir)
                            + ", on an entity " + clickerTests(onEntity));
        }
        Clock.set(clockBefore);
    }

    /**
     * the tests B, C and D one by one, on a 1.21.11 client (tick end) and a 1.21.1 one (movement packets,
     * server clock). Each clicker has to be caught by its own test and an honest hand by none: the clicks are those
     * of bancoClick (ClickSim), with a fixed seed. The jitter click (11 - 14 CPS, steady) is not here: C and D flag
     * it now and then (1 - 3 sessions in 20 on bancoClick), a known limit. Then a 1.21.1 client whose network freezes for 1.5 s every 5 s:
     * the clicks of a freeze reach the server all together, and an even honest hand (about 8.5 CPS) must read
     * neither as 30 CPS (A) nor as a flat distribution (D: the zeros of the burst).
     */
    private static void clickerByTest() {
        long clockBefore = Clock.millis();
        Object[][] cases = {
                {ClickSim.Profile.TICK_2, 'B'},
                {ClickSim.Profile.DELAY_8_16, 'C'},
                {ClickSim.Profile.TICK_1_3, 'D'},
                {ClickSim.Profile.NORMAL, '-'},
                {ClickSim.Profile.FAST, '-'},
        };
        for (ClickSim.Net net : new ClickSim.Net[]{ClickSim.Net.MODERN, ClickSim.Net.LAN}) {
            for (Object[] c : cases) {
                ClickSim.Profile p = (ClickSim.Profile) c[0];
                char test = (Character) c[1];
                long seed = 151L + p.ordinal();
                java.util.Random r = new java.util.Random(seed);
                List<ClickSim.Press> presses = p.presses(r, 180.0);
                List<ClickSim.Tick> ticks = ClickSim.client(presses, new ClickSim.Targets('e', r), 60.0, r, 180.0);
                int[] n = ClickSim.session(ticks, net, r, seed);
                boolean ok;
                if (test == '-') {
                    ok = n[0] + n[1] + n[2] + n[3] + n[4] == 0;
                } else {
                    ok = n[test - 'A'] > 0;
                }
                check("autoclicker " + (test == '-' ? "honest" : test) + ": " + p.label + " (" + net.label + ")", ok,
                        ClickSim.letters(n));
            }
        }
        String honest = frozenClicks(false);
        check("autoclicker A-D: even hand at ~8.5 CPS on 1.21.1, the network stops 1.5 s every 5 s", honest.isEmpty(),
                honest.isEmpty() ? "(no flag)" : honest);
        String fast = frozenClicks(true);
        check("autoclicker A: 30 CPS on 1.21.1 with the same stops", fast.contains("autoclicker: A"),
                clickerTests(fast));
        Clock.set(clockBefore);
    }

    /**
     * three minutes of a 1.21.1 client (an even hand, 1 - 4 ticks between clicks and mostly 2 or 3, with
     * a fixed seed; or 1 and 2 swings in turn: 30 CPS) whose network holds ticks 70 - 99 of every 100 and then
     * delivers them in the same millisecond, in the client's order (the swings of a tick, then its movement packet).
     * Returns the autoclicker flags, empty if none.
     */
    private static String frozenClicks(boolean fast) {
        PlayerData d = fresh();
        d.setClientProtocol(767);
        long base = 5_000_000L;
        PacketSignal swing = new PacketSignal(PacketSignal.Type.SWING, 0);
        PacketSignal move = new PacketSignal(PacketSignal.Type.MOVE, 0);
        int[] hand = {1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3, 3, 3, 4};
        java.util.Random r = new java.util.Random(151L);
        int next = 0;
        for (int tick = 0; tick < 3600; tick++) {
            int phase = tick % 100;
            Clock.set(base + 50L * (phase >= 70 ? tick - phase + 100 : tick));
            int clicks;
            if (fast) {
                clicks = tick % 2 == 0 ? 2 : 1;
            } else if (tick == next) {
                clicks = 1;
                next = tick + hand[r.nextInt(hand.length)];
            } else {
                clicks = 0;
            }
            for (int i = 0; i < clicks; i++) {
                d.handlePacketSignal(swing);
            }
            d.handlePacketSignal(move);
            d.onPacketMove();
        }
        StringBuilder found = new StringBuilder();
        for (String f : flags) {
            if (f.startsWith("autoclicker:")) {
                found.append(found.length() == 0 ? "" : ", ").append(f);
            }
        }
        return found.toString();
    }

    /** The autoclicker tests in a list of its flags, e.g. "[B, E]", or "no flag". */
    private static String clickerTests(String found) {
        java.util.TreeSet<Character> tests = new java.util.TreeSet<>();
        String prefix = "autoclicker: ";
        for (int i = found.indexOf(prefix); i >= 0; i = found.indexOf(prefix, i + 1)) {
            tests.add(found.charAt(i + prefix.length()));
        }
        return tests.isEmpty() ? "no flag" : tests.toString();
    }

    /**
     * Three minutes of tunnel. Per block: the START tick, digTicks ticks of digging (FINISHED in the last one), air
     * ticks with no swing, the 5 swings of destroyDelay, then clicks lone swings (each after a hit if hits).
     * Returns the autoclicker flags, empty if none.
     */
    private static String tunnel(boolean modern, int digTicks, int air, int clicks, boolean hits) {
        PlayerData d = fresh();
        Clock.set(5_000_000L);
        PacketSignal swing = new PacketSignal(PacketSignal.Type.SWING, 0);
        PacketSignal start = new PacketSignal(PacketSignal.Type.DIG_START, 0);
        PacketSignal finished = new PacketSignal(PacketSignal.Type.DIG_END, 1);
        PacketSignal attack = new PacketSignal(PacketSignal.Type.ATTACK, 99);
        int ticks = 0;
        while (ticks < 3600) {
            tunnelTick(d, modern, start, swing);
            for (int i = 1; i <= digTicks; i++) {
                if (i == digTicks) {
                    tunnelTick(d, modern, finished, swing);
                } else {
                    tunnelTick(d, modern, swing);
                }
            }
            for (int i = 0; i < air; i++) {
                tunnelTick(d, modern);
            }
            for (int i = 0; i < 5; i++) {
                tunnelTick(d, modern, swing);
            }
            for (int i = 0; i < clicks; i++) {
                if (hits) {
                    tunnelTick(d, modern, attack, swing);
                } else {
                    tunnelTick(d, modern, swing);
                }
            }
            ticks += 1 + digTicks + air + 5 + clicks;
        }
        StringBuilder found = new StringBuilder();
        for (String f : flags) {
            if (f.startsWith("autoclicker:")) {
                found.append(found.length() == 0 ? "" : ", ").append(f);
            }
        }
        return found.toString();
    }

    /** One client tick: the packets, then the tick end (1.21.2+) or the movement packet (older clients). */
    private static void tunnelTick(PlayerData d, boolean modern, PacketSignal... signals) {
        for (PacketSignal s : signals) {
            d.handlePacketSignal(s);
        }
        Clock.set(Clock.millis() + 50L);
        if (modern) {
            d.onTickEnd();
        } else {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
        }
    }

    /**
     * 0.12.1: inventory F (LiquidBounce's MoreCarry): click in the inventory, no close, then moves around with
     * items in the 2x2 grid. The normal player closes (close packet), the empty grid gives no
     * advantage, respawning and a chest opened by the server remove the screen without a client close.
     */
    private static void moreCarry() {
        String[] names = {"inventory F: MoreCarry (no close, 3 items in the 2x2 grid)",
                "inventory F: closes the inventory (vanilla)", "inventory F: empty grid (sorting mod)",
                "inventory F: respawn after death with the inventory open",
                "inventory F: the server opens a chest over the inventory"};
        for (int mode = 0; mode < names.length; mode++) {
            PlayerData d = fresh();
            final int items = mode == 2 ? 0 : 3;
            dev.prisma.ac.check.combat.InventoryCheck.testGrid = x -> items;
            derpStart(d);
            d.getInventoryCheck().onClick(0, "PICKUP", 1);
            d.getInventoryCheck().onClick(0, "PICKUP", 2);
            if (mode == 1) {
                d.getInventoryCheck().onClientClose(0);
            } else if (mode == 3) {
                d.getInventoryCheck().onRespawn();
            } else if (mode == 4) {
                d.getInventoryCheck().onServerOpen(3, 0);
            }
            float yaw = 0f;
            for (int i = 0; i < 8; i++) {
                yaw += 7.5f;
                derpRot(d, yaw, 2f, 1100L);
            }
            dev.prisma.ac.check.combat.InventoryCheck.testGrid = null;
            boolean flagged = flags.stream().anyMatch(f -> f.startsWith("inventory:") && f.contains("F:"));
            expect2(names[mode] + (mode == 0 ? " -> caught" : " -> nothing"), flagged == (mode == 0));
        }
    }

    private static void markerIdWrap() {
        Clock.set(2_000_000L);
        PlayerData d = fresh();
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        tx.setCounterForTest(100);
        int old = 0;
        boolean oldAcked = true;
        for (int i = 0; i < 12; i++) {
            int id = tx.createMarkerForTest();
            old = i == 0 ? id : old;
            tx.onPingSent(id);
            Clock.set(2_000_050L + i);
            tx.onPong(id);
            oldAcked &= tx.markerAckTime(id) == 2_000_050L + i;
        }
        // an hour later the counter is back to the same ids
        Clock.set(5_600_000L);
        tx.setCounterForTest(100 + 65536);
        int again = tx.createMarkerForTest();
        tx.onPingSent(again);
        expect2("transactions: marked id restarted after 65536 PINGs (same id) -> " + (again == old),
                again == old && oldAcked);
        expect2("transactions: the new marked one does not have the old one's reply",
                tx.markerAckTime(again) == 0L);
        // pingspoof A: keepalive and transaction sent together, the keepalive comes back first (vanilla)
        for (int i = 0; i < 6; i++) {
            long t0 = 5_600_100L + i * 15_000L;
            Clock.set(t0 - 60L);
            int alive = tx.createForTest(); // transactions work (recent PONG)
            tx.onPingSent(alive);
            Clock.set(t0 - 20L);
            tx.onPong(alive);
            Clock.set(t0);
            int marker = tx.createMarkerForTest();
            tx.onPingSent(marker);
            d.getPingSpoofCheck().onKeepAliveSent(1000L + i, t0, marker);
            Clock.set(t0 + 40L);
            d.getPingSpoofCheck().onKeepAliveResponse(1000L + i, t0 + 40L);
            Clock.set(t0 + 45L);
            tx.onPong(marker);
        }
        expect("pingspoof: keepalive on time after an hour of play (ids restarted) -> clean", "pingspoof", false);
        Clock.release();
    }

    private static void fakeLag() {
        int honestFlags = 0;
        int honestSessions = 0;
        double[] nets = {15, 60, 150, 300};
        double[] fpsList = {144, 60, 20, 5};
        for (double net : nets) {
            for (double fps : fpsList) {
                for (int s = 0; s < 3; s++) {
                    honestSessions++;
                    if (fakeLagSession(1000L * s + (long) net * 7 + (long) fps, 1800, net, fps, 0.0, 120, true) >= 0) {
                        honestFlags++;
                    }
                }
            }
        }
        expect2("fakelag: " + honestSessions + " honest 30 minute sessions (network 15-300 ms, 5-144 FPS, sudden stalls)"
                + " -> " + honestFlags + " flags", honestFlags == 0);
        double[] added = {100, 150, 300};
        for (double add : added) {
            int caught = 0;
            int worst = 0;
            for (int s = 0; s < 6; s++) {
                int at = fakeLagSession(500L + s, 600, 40.0 + 30 * s, 60, add, 120, true);
                if (at >= 0) {
                    caught++;
                    worst = Math.max(worst, at);
                }
            }
            expect2("fakelag: client adding " + (int) add + " ms caught " + caught + "/6 (last at " + worst + " s)",
                    caught == 6);
        }
        int low = 0;
        for (int s = 0; s < 6; s++) {
            if (fakeLagSession(900L + s, 600, 50, 60, 60, 120, true) >= 0) {
                low++;
            }
        }
        expect2("fakelag: 60 ms added stay under the threshold (100): " + low + "/6 (declared limit)", low == 0);
        expect2("fakelag: without TCP ping (Windows, proxy) silent even with 300 ms added",
                fakeLagSession(77L, 600, 50, 60, 300, 0, false) < 0);
    }

    /**
     * the box the noclip samplers judge: cut to its width (the crawling box), shrunk by 1/16; the
     * crawling and sleeping boxes stay as they are, and a scaled player keeps its own width.
     */
    /** NoClipCells, a block that changed with the box already in it is held until the box leaves it. */
    private static void noClipCells() {
        Object world = new Object();
        dev.prisma.ac.check.movement.NoClipCells c = new dev.prisma.ac.check.movement.NoClipCells();
        // tick 1: the box in the cell of an open door (no shape in the box); tick 2: the door closes on it
        c.begin(world);
        boolean t1 = c.held(0, 64, 0, "OPEN", false);
        c.end();
        c.begin(world);
        boolean t2 = c.held(0, 64, 0, "CLOSED", true);
        c.end();
        // tick 3: still in it, same state: still held; tick 4: out of it; tick 5: back in, same state: not held
        c.begin(world);
        boolean t3 = c.held(0, 64, 0, "CLOSED", true);
        c.end();
        c.begin(world);
        boolean t4 = c.held(0, 64, 0, "CLOSED", false);
        c.end();
        c.begin(world);
        boolean t5 = c.held(0, 64, 0, "CLOSED", true);
        c.end();
        check("noclip cells: door closed on the player held while the box stays in it, no longer after leaving it",
                !t1 && t2 && t3 && !t4 && !t5, t1 + " " + t2 + " " + t3 + " " + t4 + " " + t5);

        // a wall that never changed: never held; a cell first seen already overlapping: not held (strict edge)
        c = new dev.prisma.ac.check.movement.NoClipCells();
        c.begin(world);
        boolean w1 = c.held(1, 64, 0, "STONE", true);
        boolean f1 = c.held(5, 64, 0, "STONE", true);
        c.end();
        c.begin(world);
        boolean w2 = c.held(1, 64, 0, "STONE", true);
        c.end();
        check("noclip cells: unchanged wall never held, cell first seen already inside not held",
                !w1 && !f1 && !w2, w1 + " " + f1 + " " + w2);

        // held door, then the box moves into the stone beside it: the stone is not held
        c = new dev.prisma.ac.check.movement.NoClipCells();
        c.begin(world);
        c.held(0, 64, 0, "OPEN", false);
        c.held(1, 64, 0, "STONE", false);
        c.end();
        c.begin(world);
        boolean d2 = c.held(0, 64, 0, "CLOSED", true);
        boolean s2 = c.held(1, 64, 0, "STONE", true);
        c.end();
        check("noclip cells: door closed on the player and then into the stone beside it -> the stone counts",
                d2 && !s2, d2 + " " + s2);

        // a change of state while held keeps it held; another world forgets everything
        c = new dev.prisma.ac.check.movement.NoClipCells();
        c.begin(world);
        c.held(0, 64, 0, "OPEN", false);
        c.end();
        c.begin(world);
        c.held(0, 64, 0, "CLOSED", true);
        c.end();
        c.begin(world);
        boolean again = c.held(0, 64, 0, "OPEN", true);
        c.end();
        c.begin(new Object());
        boolean other = c.held(0, 64, 0, "CLOSED", true);
        c.end();
        // negative coordinates do not collide with positive ones in the key
        c = new dev.prisma.ac.check.movement.NoClipCells();
        c.begin(world);
        c.held(-1, 64, -1, "OPEN", false);
        c.end();
        c.begin(world);
        boolean pos = c.held(1, 64, 1, "CLOSED", true);
        boolean neg = c.held(-1, 64, -1, "CLOSED", true);
        c.end();
        check("noclip cells: a state change while held stays held; another world none; negative coordinates",
                again && !other && !pos && neg, again + " " + other + " " + pos + " " + neg);
    }

    private static void noClipJudgedBox() {
        double[] stand = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(-0.3, 64, -0.3, 0.3, 65.8, 0.3);
        expect2("noclip: standing box 1.8 -> judged 0.6 tall (64.0625-64.5375) "
                + String.format(java.util.Locale.ROOT, "%.4f-%.4f", stand[1], stand[4]),
                Math.abs(stand[1] - 64.0625) < 1e-9 && Math.abs(stand[4] - 64.5375) < 1e-9
                        && Math.abs(stand[0] + 0.2375) < 1e-9 && Math.abs(stand[3] - 0.2375) < 1e-9);
        double[] crawl = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(-0.3, 64, -0.3, 0.3, 64.6, 0.3);
        double[] sneak = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(-0.3, 64, -0.3, 0.3, 65.5, 0.3);
        expect2("noclip: crawling box unchanged, the crouching one equal to it",
                Math.abs(crawl[4] - 64.5375) < 1e-9 && java.util.Arrays.equals(crawl, sneak));
        double[] sleep = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(-0.1, 64, -0.1, 0.1, 64.2, 0.1);
        expect2("noclip: sleeping box 0.2 unchanged", Math.abs(sleep[4] - 64.1375) < 1e-9);
        double[] big = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(-0.6, 64, -0.6, 0.6, 67.6, 0.6);
        expect2("noclip: scale 2 (1.2 wide) -> 1.2 tall", Math.abs(big[4] - (65.2 - 0.0625)) < 1e-9);
    }

    /**
     * 0.12.1: handnoclip B with high CPS. Stepped terrain with scattered blocks on top; vanilla click (the client's
     * real ray) on every block under the crosshair within 4.5: none must turn out covered. And blocks
     * hidden behind a wall, clicked while looking at them (chest aura, nuker), stay covered.
     */
    private static void handNoClipTerrain() {
        java.util.Random rnd = new java.util.Random(4242L);
        RayWorld w = new RayWorld();
        int size = 48;
        int[][] top = new int[size][size];
        for (int x = 0; x < size; x++) {
            for (int z = 0; z < size; z++) {
                // gentle hills with one-block steps
                double h = 1.5 + Math.sin(x * 0.35) + Math.cos(z * 0.27) + 0.6 * Math.sin((x + z) * 0.5);
                top[x][z] = 62 + (int) Math.round(Math.max(0.0, h));
                for (int y = 58; y <= top[x][z]; y++) {
                    w.set(x, y, z);
                }
            }
        }
        // blocks scattered on the terrain (1 or 2 high) and a few small walls
        for (int i = 0; i < 260; i++) {
            int x = rnd.nextInt(size);
            int z = rnd.nextInt(size);
            int hgt = 1 + rnd.nextInt(2);
            for (int k = 1; k <= hgt; k++) {
                w.set(x, top[x][z] + k, z);
            }
            top[x][z] += hgt;
        }
        dev.prisma.ac.check.combat.HitRaycast ray = new dev.prisma.ac.check.combat.HitRaycast();
        double[] eyes = {1.62, 1.27};
        int clicks = 0;
        int oldBlocked = 0;
        int pointsBlocked = 0;
        int finalBlocked = 0;
        int hidden = 0;
        int caught = 0;
        for (int i = 0; i < 60000; i++) {
            int px = 6 + rnd.nextInt(size - 12);
            int pz = 6 + rnd.nextInt(size - 12);
            double fx = px + 0.31 + rnd.nextDouble() * 0.38;
            double fy = top[px][pz] + 1.0;
            double fz = pz + 0.31 + rnd.nextDouble() * 0.38;
            double ey = fy + 1.62;
            if (i % 2 == 0) {
                // a vanilla click: the block under the crosshair
                float yaw = rnd.nextFloat() * 360f - 180f;
                float pitch = 3f + rnd.nextFloat() * 70f;
                double[] look = dev.prisma.ac.check.combat.HitboxMath.look(yaw, pitch);
                double[] hit = w.trace(fx, ey, fz, look[0], look[1], look[2], 4.5);
                if (hit == null || hit[0] <= 0.0) {
                    continue;
                }
                clicks++;
                int bx = (int) hit[1];
                int by = (int) hit[2];
                int bz = (int) hit[3];
                int mx = (int) hit[4];
                int my = (int) hit[5];
                int mz = (int) hit[6];
                org.bukkit.block.Block target = w.block(bx, by, bz);
                // before 0.12.1: center, four corners at 0.1 from the edge, block center
                List<double[]> old = new ArrayList<>(dev.prisma.ac.check.combat.HitRaycast.facePoints(bx, by, bz,
                        mx, my, mz).subList(0, 5));
                old.add(new double[]{bx + 0.5, by + 0.5, bz + 0.5});
                if (ray.testBlock(new dev.prisma.ac.compat.BukkitBlockWorld(w.world), fx, fy, fz, eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(target), old)
                        == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED) {
                    oldBlocked++;
                }
                if (ray.testBlock(new dev.prisma.ac.compat.BukkitBlockWorld(w.world), fx, fy, fz, eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(target),
                        dev.prisma.ac.check.combat.HitRaycast.facePoints(target.getX(), target.getY(), target.getZ(), mx, my, mz))
                        == dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED) {
                    pointsBlocked++;
                    if (ray.testLook(new dev.prisma.ac.compat.BukkitBlockWorld(w.world), fx, fy, fz, eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(target),
                            java.util.Collections.singletonList(new float[]{yaw, pitch}), 5.5)
                            != dev.prisma.ac.check.combat.HitRaycast.Result.VISIBLE) {
                        finalBlocked++;
                    }
                }
            } else {
                // the cheat: a block within 4.5 with its face toward the air but behind another block
                int bx = px - 4 + rnd.nextInt(9);
                int bz = pz - 4 + rnd.nextInt(9);
                int by = (int) Math.floor(ey) - 3 + rnd.nextInt(5);
                int[] f = FACES[rnd.nextInt(FACES.length)];
                if (!w.isSolid(bx, by, bz) || w.isSolid(bx + f[0], by + f[1], bz + f[2])) {
                    continue;
                }
                double cx = bx + 0.5 + f[0] * 0.5;
                double cy = by + 0.5 + f[1] * 0.5;
                double cz = bz + 0.5 + f[2] * 0.5;
                double dx = cx - fx;
                double dy = cy - ey;
                double dz = cz - fz;
                double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist > 4.5 || dist < 1.0) {
                    continue;
                }
                org.bukkit.block.Block target = w.block(bx, by, bz);
                if (ray.testBlock(new dev.prisma.ac.compat.BukkitBlockWorld(w.world), fx, fy, fz, eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(target),
                        dev.prisma.ac.check.combat.HitRaycast.facePoints(target.getX(), target.getY(), target.getZ(), f[0], f[1], f[2]))
                        != dev.prisma.ac.check.combat.HitRaycast.Result.BLOCKED) {
                    continue; // it is visible: not through a wall
                }
                hidden++;
                float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                float pitch = (float) Math.toDegrees(-Math.asin(dy / dist));
                if (ray.testLook(new dev.prisma.ac.compat.BukkitBlockWorld(w.world), fx, fy, fz, eyes, dev.prisma.ac.compat.BukkitBlockWorld.coords(target),
                        java.util.Collections.singletonList(new float[]{yaw, pitch}), 5.5)
                        != dev.prisma.ac.check.combat.HitRaycast.Result.VISIBLE) {
                    caught++;
                }
            }
        }
        expect2("handnoclip B: " + clicks + " vanilla clicks on the stepped terrain -> covered " + finalBlocked
                + " (before " + oldBlocked + ", with the points only " + pointsBlocked + ")", finalBlocked == 0 && clicks > 5000);
        expect2("handnoclip B: blocks behind a wall clicked while looking at them -> covered " + caught + "/" + hidden,
                hidden > 100 && caught >= hidden * 0.95);
    }

    /**
     * 0.12.1: /ban /kick /freeze /vanish /sc and the other plugins. Who "already has" a shortcut (Minecraft and the
     * server do not count), the alert clicks that always go to PrismaAC, the config values.
     */
    private static void staffCommandLabels() {
        org.bukkit.plugin.Plugin us = fakePlugin("PrismaAC");
        org.bukkit.plugin.Plugin lite = fakePlugin("LiteBans");
        org.bukkit.plugin.Plugin ess = fakePlugin("Essentials");
        java.util.Map<String, org.bukkit.command.Command> known = new java.util.HashMap<>();
        org.bukkit.command.Command vanillaBan = plainCommand("ban");
        known.put("ban", vanillaBan);
        known.put("minecraft:ban", vanillaBan);
        known.put("kick", plainCommand("kick"));
        known.put("minecraft:kick", known.get("kick"));
        expect2("commands: Minecraft's /ban is not 'another plugin's'",
                dev.prisma.ac.staff.StaffCommandLabels.rival(known, "ban", us) == null);
        org.bukkit.command.Command liteBan = pluginCommand("ban", lite);
        known.put("ban", liteBan);
        known.put("litebans:ban", liteBan);
        expect2("commands: LiteBans /ban recognized",
                "LiteBans".equals(dev.prisma.ac.staff.StaffCommandLabels.rival(known, "ban", us)));
        // Essentials without the bare name (another plugin held it): essentials:vanish is enough
        org.bukkit.command.Command ours = pluginCommand("vanish", us);
        known.put("vanish", ours);
        known.put("prismaac:vanish", ours);
        known.put("essentials:vanish", pluginCommand("vanish", ess));
        expect2("commands: /vanish ours but also Essentials' -> Essentials",
                "Essentials".equals(dev.prisma.ac.staff.StaffCommandLabels.rival(known, "vanish", us)));
        known.put("freeze", pluginCommand("freeze", us));
        known.put("prismaac:freeze", known.get("freeze"));
        expect2("commands: /freeze only ours -> free",
                dev.prisma.ac.staff.StaffCommandLabels.rival(known, "freeze", us) == null);
        expect2("commands: vanilla /kick -> free", dev.prisma.ac.staff.StaffCommandLabels.rival(known, "kick", us) == null);

        java.util.Set<String> none = java.util.Set.of();
        java.util.Set<String> mine = java.util.Set.of("ban", "punish");
        expect2("commands: [APPLY] with another plugin's /ban goes to /pban",
                "/pban Mario killaura".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/ban Mario killaura", none)));
        expect2("commands: another plugin's /punish goes to /pban",
                "/pban Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/punish Mario", none)));
        expect2("commands: our /ban stays /ban",
                "/ban Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/ban Mario", mine)));
        expect2("commands: /pban, /sus tp, /tp are not touched",
                "/pban Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/pban Mario", none))
                        && "/sus tp Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/sus tp Mario", none))
                        && "/tp Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/tp Mario", none)));
        expect2("commands: /sc and /ss go to /pstaffchat and /pfreeze",
                "/pstaffchat ciao".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/sc ciao", none))
                        && "/pfreeze Mario".equals(dev.prisma.ac.staff.StaffCommandLabels.toOurs("/ss Mario", none)));
        expect2("commands: staffCommands auto/true/false (and si/no, wrong = auto)",
                dev.prisma.ac.staff.StaffCommandLabels.mode("auto") == dev.prisma.ac.staff.StaffCommandLabels.Mode.AUTO
                        && dev.prisma.ac.staff.StaffCommandLabels.mode("true") == dev.prisma.ac.staff.StaffCommandLabels.Mode.ALWAYS
                        && dev.prisma.ac.staff.StaffCommandLabels.mode("no") == dev.prisma.ac.staff.StaffCommandLabels.Mode.NEVER
                        && dev.prisma.ac.staff.StaffCommandLabels.mode("forse") == dev.prisma.ac.staff.StaffCommandLabels.Mode.AUTO
                        && dev.prisma.ac.staff.StaffCommandLabels.mode(null) == dev.prisma.ac.staff.StaffCommandLabels.Mode.AUTO);
    }

    /**
     * 0.12.1 (performance): the neighbors of a chunk looked up only once (EdgeCache.around) answer like the
     * previous lookup, block by block: present chunks, missing ones, heights below and above the world, edges.
     */
    private static void edgeCacheAround() {
        dev.prisma.ac.esp.EdgeCache cache = new dev.prisma.ac.esp.EdgeCache();
        java.util.Random rnd = new java.util.Random(7);
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                if (rnd.nextInt(4) == 0) {
                    continue; // some chunks not sent yet
                }
                long[] edges = new long[24 * 16];
                for (int i = 0; i < edges.length; i++) {
                    edges[i] = rnd.nextLong();
                }
                cache.put("world", cx, cz, -64, edges);
            }
        }
        int checked = 0;
        int differ = 0;
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                dev.prisma.ac.esp.ChunkObfuscator.Neighbors around = cache.around("world", cx, cz);
                for (int i = 0; i < 4000; i++) {
                    int x = cx * 16 - 18 + rnd.nextInt(52);
                    int z = cz * 16 - 18 + rnd.nextInt(52);
                    int y = -70 + rnd.nextInt(400);
                    checked++;
                    if (around.covering(x, y, z) != cache.covering("world", x, y, z)) {
                        differ++;
                    }
                }
            }
        }
        expect2("anti-xray: neighbors looked up once (EdgeCache.around) = the previous lookup (" + differ + "/"
                + checked + " different)", differ == 0);
    }

    /**
     * 0.12.1 (performance): the fast section decoding (raw longs in a row, palette in a table) gives
     * the same states as the block-by-block read: sections with 1, 3, 20, 200 and 3000 different states (list,
     * map and global palette), also after a write-and-read round trip as in the real packet.
     */
    private static void decodeSection() {
        java.util.Random rnd = new java.util.Random(11);
        int[] kinds = {1, 3, 20, 200, 3000};
        int differ = 0;
        int sections = 0;
        for (int kind : kinds) {
            for (int rep = 0; rep < 4; rep++) {
                com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18 c =
                        new com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18();
                int[] states = new int[kind];
                for (int s = 0; s < kind; s++) {
                    states[s] = 1 + rnd.nextInt(20000);
                }
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            c.set(x, y, z, states[rnd.nextInt(kind)]);
                        }
                    }
                }
                com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk section = c;
                if (rep % 2 == 1) {
                    try {
                        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                        com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18.write(
                                new com.github.retrooper.packetevents.protocol.stream.NetStreamOutput(bytes), c);
                        section = com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18.read(
                                new com.github.retrooper.packetevents.protocol.stream.NetStreamInput(
                                        new java.io.ByteArrayInputStream(bytes.toByteArray())));
                    } catch (Exception e) {
                        differ++;
                        continue;
                    }
                }
                int[] fast = dev.prisma.ac.esp.ChunkObfuscator.decodeSection(section);
                sections++;
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            if (fast[(y << 8) | (z << 4) | x] != section.getBlockId(x, y, z)) {
                                differ++;
                            }
                        }
                    }
                }
            }
        }
        expect2("anti-xray: fast section decoding = block by block (" + differ + " different out of "
                + sections * 4096 + ")", differ == 0 && sections == 20);
    }

    /**
     * 0.12.1 (performance): the anti-ESP IntMap (open addressing, deletion that shifts entries back) behaves
     * like a HashMap: 200 000 random operations (insert, replace, remove, read) on keys that are close together
     * (entity ids), far apart and negative, with growth and clears.
     */
    private static void intMap() {
        java.util.Random rnd = new java.util.Random(5);
        dev.prisma.ac.util.IntMap<Integer> m = new dev.prisma.ac.util.IntMap<>();
        java.util.Map<Integer, Integer> ref = new java.util.HashMap<>();
        int wrong = 0;
        for (int op = 0; op < 200_000; op++) {
            int key;
            switch (rnd.nextInt(3)) {
                case 0:
                    key = rnd.nextInt(600);               // close ids
                    break;
                case 1:
                    key = rnd.nextInt(64) * 1024;         // same low digits
                    break;
                default:
                    key = rnd.nextInt() | 0x80000000;     // negatives
                    break;
            }
            int what = rnd.nextInt(10);
            if (what < 4) {
                Integer v = rnd.nextInt();
                if (!java.util.Objects.equals(m.put(key, v), ref.put(key, v))) {
                    wrong++;
                }
            } else if (what < 7) {
                if (!java.util.Objects.equals(m.remove(key), ref.remove(key))) {
                    wrong++;
                }
            } else if (!java.util.Objects.equals(m.get(key), ref.get(key))) {
                wrong++;
            }
            if (m.size() != ref.size()) {
                wrong++;
            }
            if (op % 50_000 == 49_999) {
                // all present keys are found again, and nothing else
                int[] keys = m.keySnapshot();
                if (keys.length != ref.size()) {
                    wrong++;
                }
                for (int k : keys) {
                    if (!ref.containsKey(k) || !ref.get(k).equals(m.get(k))) {
                        wrong++;
                    }
                }
                if (op == 99_999) {
                    m.clear();
                    ref.clear();
                }
            }
        }
        expect2("anti-ESP: IntMap like HashMap in 200 000 random operations (" + wrong + " differences)", wrong == 0);
    }

    /**
     * 0.12.1 (security): only a safe name gets into console commands. On offline Spigot "@a" is a valid
     * name: "kick %player%" became "kick @a" (everyone kicked). Also "-s" (an option of many ban plugins),
     * slashes, colons, brackets; normal names and Floodgate's Bedrock player prefix are accepted.
     */
    private static void consoleCommands() {
        String[] ok = {"Mario", "razzo1", "a_b_c", "X", "Abcdefghijklmnop", ".BedrockTizio", "*Bedrock_2"};
        String[] bad = {"@a", "@e[type=player]", "-s", "a b", "a/b", "..\\x", "a:b", "x;y", "Ab@", "", null,
                "Abcdefghijklmnopq", "\u00a7cRosso", "..x"};
        int wrong = 0;
        for (String n : ok) {
            String c = dev.prisma.ac.util.ConsoleCommands.withPlayer("kick %player% Cheating", n, null, "prova");
            if (c == null || !c.equals("kick " + n + " Cheating")) {
                wrong++;
                System.out.println("  good name rejected: " + n);
            }
        }
        for (String n : bad) {
            if (dev.prisma.ac.util.ConsoleCommands.withPlayer("kick %player% Cheating", n, null, "prova") != null) {
                wrong++;
                System.out.println("  dangerous name accepted: " + n);
            }
        }
        boolean noPlaceholder = "say ciao".equals(dev.prisma.ac.util.ConsoleCommands.withPlayer("say ciao", "@a", null,
                "prova"));
        expect2("security: only safe names in console commands (no @a, -s, / ; :), Bedrock yes (" + wrong
                + " errors)", wrong == 0 && noPlaceholder);
    }

    private static org.bukkit.plugin.Plugin fakePlugin(String name) {
        return (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(Units.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getName":
                            return name;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return name;
                        default:
                            return null;
                    }
                });
    }

    private static org.bukkit.command.Command plainCommand(String name) {
        return new org.bukkit.command.Command(name) {
            @Override
            public boolean execute(org.bukkit.command.CommandSender sender, String label, String[] args) {
                return true;
            }
        };
    }

    private static final class FakePluginCommand extends org.bukkit.command.Command
            implements org.bukkit.command.PluginIdentifiableCommand {
        private final org.bukkit.plugin.Plugin owner;

        FakePluginCommand(String name, org.bukkit.plugin.Plugin owner) {
            super(name);
            this.owner = owner;
        }

        @Override
        public boolean execute(org.bukkit.command.CommandSender sender, String label, String[] args) {
            return true;
        }

        @Override
        public org.bukkit.plugin.Plugin getPlugin() {
            return owner;
        }
    }

    private static org.bukkit.command.Command pluginCommand(String name, org.bukkit.plugin.Plugin owner) {
        return new FakePluginCommand(name, owner);
    }

    /**
     * 0.12.1: installing PacketEvents without network. A wrong file does not get into plugins/ (and no .tmp is
     * left behind), a PacketEvents jar already present is not downloaded again. The real jar, if the local
     * server's one is there, passes the fingerprint check.
     */
    private static void packetEventsInstaller() {
        java.io.File dir;
        try {
            dir = java.nio.file.Files.createTempDirectory("plugins").toFile();
        } catch (java.io.IOException e) {
            expect2("packetevents: temporary folder (" + e.getMessage() + ")", false);
            return;
        }
        String[] err = new String[2];
        int[] calls = {0};
        try {
            dev.prisma.ac.compat.PacketEventsInstaller.install(dir, (url, max) -> new byte[5_723_413]);
            err[0] = "";
        } catch (java.io.IOException e) {
            err[0] = e.getMessage();
        }
        try {
            dev.prisma.ac.compat.PacketEventsInstaller.install(dir, (url, max) -> new byte[100]);
            err[1] = "";
        } catch (java.io.IOException e) {
            err[1] = e.getMessage();
        }
        java.io.File[] left = dir.listFiles();
        expect2("packetevents: file with another fingerprint rejected (" + err[0] + ")", err[0].contains("impronta"));
        expect2("packetevents: file too short rejected (" + err[1] + ")", err[1].contains("byte invece di"));
        expect2("packetevents: after the errors plugins/ stays empty", left != null && left.length == 0);
        String msg = "";
        try {
            java.nio.file.Files.write(new java.io.File(dir, "packetevents-spigot-2.9.0.jar").toPath(), new byte[]{1});
            msg = dev.prisma.ac.compat.PacketEventsInstaller.install(dir, (url, max) -> {
                calls[0]++;
                return new byte[0];
            });
        } catch (java.io.IOException e) {
            msg = e.getMessage();
        }
        expect2("packetevents: a jar already present is not downloaded again (" + msg + ")", calls[0] == 0 && msg.contains("c'e' gia'"));
        java.io.File real = new java.io.File("../server-locale/dl-pe214/packetevents-spigot-2.14.0.jar");
        if (real.isFile()) {
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(real.toPath());
                java.io.File clean = java.nio.file.Files.createTempDirectory("plugins").toFile();
                String done = dev.prisma.ac.compat.PacketEventsInstaller.install(clean, (url, max) -> bytes);
                java.io.File put = new java.io.File(clean, dev.prisma.ac.compat.PacketEventsInstaller.FILE_NAME);
                expect2("packetevents: the real release jar passes and ends up in plugins/", put.length() == bytes.length
                        && done.contains("scaricato"));
                put.delete();
                clean.delete();
            } catch (java.io.IOException e) {
                expect2("packetevents: the real release jar passes (" + e.getMessage() + ")", false);
            }
        } else {
            System.out.printf("%-6s %-62s%n", "NOTE", "packetevents: test with the real jar skipped (local server missing)");
        }
        java.io.File[] all = dir.listFiles();
        if (all != null) {
            for (java.io.File f : all) {
                f.delete();
            }
        }
        dir.delete();
    }

    /** 1.9 - 1.21.1 clients: the movement packet closes the tick, with the "surely one tick" flag. */
    /**
     * dimension changes (Nether portal, respawn) with 26.3 clients. The confirmation carries the position
     * and no PosRot reply follows; the client does not tick until the level is loaded (2 s here). Standing in the
     * arrival portal, back and forth with a height difference: no movement flag, for 26.3 and for 1.21.11 (which
     * sends the reply).
     */
    private static void portalRespawn() {
        java.util.Set<String> movement = java.util.Set.of("step", "fly", "badpackets", "prediction", "simulation",
                "physics", "speed", "timer", "nofall", "groundspoof", "strafe");
        for (int protocol : new int[]{PlayerData.PROTOCOL_26_3, 774}) {
            for (double[] heights : new double[][]{{64.0, 70.0}, {64.0, 58.0}}) {
                PlayerData d = fresh();
                d.setClientProtocol(protocol);
                long t = 20_000_000L;
                Clock.set(t);
                double x = 800.5;
                double z = 400.5;
                // 2 s standing in the overworld portal
                for (int i = 0; i < 40; i++) {
                    t += 50L;
                    Clock.set(t);
                    if (i % 20 == 0) {
                        d.handleMovement(heights[0], x, z, true);
                    }
                    d.onTickEnd();
                }
                boolean nether = false;
                for (int crossing = 0; crossing < 6; crossing++) {
                    nether = !nether;
                    double[] dest = nether ? new double[]{x / 8.0, heights[1], z / 8.0} : new double[]{x, heights[0], z};
                    int id = 100 + crossing;
                    d.onRespawnPacket();
                    d.onTeleportSent(id, dest[0], dest[1], dest[2], false, false, false, 0f, 0f, false, false);
                    t += 60L;
                    Clock.set(t);
                    d.onTeleportConfirm(id);
                    if (protocol < PlayerData.PROTOCOL_26_3) {
                        d.handleMovement(dest[1], dest[0], dest[2], true); // the PosRot reply
                    }
                    t += 2000L; // the level loads: the client does not tick
                    Clock.set(t);
                    // 4 s standing in the arrival portal: a tick end every 50 ms, a position every second
                    for (int i = 0; i < 80; i++) {
                        t += 50L;
                        Clock.set(t);
                        if (i % 20 == 0) {
                            d.handleMovement(dest[1], dest[0], dest[2], true);
                        }
                        d.onTickEnd();
                    }
                }
                java.util.List<String> hit = flags.stream().map(f -> f.substring(0, f.indexOf(':')))
                        .filter(movement::contains).distinct().sorted().collect(java.util.stream.Collectors.toList());
                expect2("portal " + (protocol == PlayerData.PROTOCOL_26_3 ? "26.3" : "1.21.11") + " y " + (int) heights[0]
                        + " <-> " + (int) heights[1] + ", loading 2 s: no movement flag " + hit, hit.isEmpty());
            }
        }
    }

    /**
     * a client seen by RotationListener.handleFlying, one tick end every 50 ms. {@code discounted}: the
     * listener passes the reply flag ({@link PlayerData#takeTeleportReply}) as it does now; false: as it was, every
     * packet counted as one of the tick's movements.
     */
    private static final class Flyer {
        final PlayerData d = fresh();
        final boolean discounted;
        long t = 30_000_000L;
        int nextId = 1;
        double x = 0.5;

        Flyer(int protocol, boolean discounted) {
            this.discounted = discounted;
            d.setClientProtocol(protocol);
            Clock.set(t);
            d.onTickEnd();
            d.handleMovement(64.0, x, 0.5, true);
            end();
        }

        /** A movement packet with a new position: the reply flag first, then the count and the engine. */
        void pos(double dx) {
            boolean reply = d.takeTeleportReply();
            d.countMovePacket(discounted && reply);
            x += dx;
            d.handleMovement(64.0, x, 0.5, true);
        }

        /** A rotation-only packet (a passenger, or a player standing still who moves the mouse). */
        void rot() {
            boolean reply = d.takeTeleportReply();
            d.countMovePacket(discounted && reply);
        }

        /** The server sends a short teleport (relative, the rotation kept); its id. */
        int teleport() {
            int id = nextId++;
            d.onTeleportSent(id);
            return id;
        }

        void confirm(int id) {
            d.onTeleportConfirm(id);
        }

        /** The client's tick end, then 50 ms. */
        void end() {
            d.onTickEnd();
            t += 50L;
            Clock.set(t);
        }
    }

    /**
     * getting on and off a boat many times, and the server's corrections while standing on it. Before
     * 26.3 vanilla handles a teleport before its tick: the confirmation and the PosRot reply go out at once, then
     * the tick sends its own movement, 2 movement packets in the tick (3 with two teleports). Over the teleport
     * budget the pause after the confirmation covers only those 2 movements, and timer B took the reply for a
     * second movement of the tick (24 flags on 23/11). Each honest case runs with the listener as it was (B: the
     * case reproduces the flags) and as it is (nothing). The cheats that send 2 movements per tick stay caught, also
     * when they provoke a teleport every 2 ticks and when they send invented confirmations.
     */
    private static void vehicleTeleports() {
        String[] honest = {
                "20 quick boardings and exits from the boat",
                "10 s standing on the boat, a server correction every 3 ticks",
                "two teleports in the same tick, every 10 ticks"};
        for (int kind = 0; kind < honest.length; kind++) {
            for (boolean discounted : new boolean[]{false, true}) {
                Flyer f = new Flyer(774, discounted);
                if (kind == 0) {
                    for (int ride = 0; ride < 20; ride++) {
                        int on = f.teleport();
                        f.d.setInVehicle(true);
                        f.rot();
                        f.end();
                        f.confirm(on);
                        f.pos(0.3); // the reply: on the seat
                        f.rot(); // the tick's own packet, a passenger's
                        f.end();
                        for (int k = 0; k < 6; k++) {
                            f.rot();
                            f.end();
                        }
                        int off = f.teleport();
                        f.d.setInVehicle(false);
                        f.rot();
                        f.end();
                        f.confirm(off);
                        f.pos(0.7); // the reply: beside the boat
                        f.pos(0.1); // the tick's own movement
                        f.end();
                        for (int k = 0; k < 4; k++) {
                            f.pos(0.2);
                            f.end();
                        }
                    }
                } else if (kind == 1) {
                    int pending = -1;
                    for (int k = 0; k < 200; k++) {
                        if (pending >= 0) {
                            f.confirm(pending);
                            f.pos(-0.05); // the reply: back where the server put it
                            pending = -1;
                        }
                        f.pos(0.1);
                        if (k % 3 == 0) {
                            pending = f.teleport();
                        }
                        f.end();
                    }
                } else {
                    int a = -1;
                    int b = -1;
                    for (int k = 0; k < 200; k++) {
                        if (a >= 0) {
                            f.confirm(a);
                            f.pos(0.5);
                            f.confirm(b);
                            f.pos(0.3);
                            a = -1;
                        }
                        f.pos(0.1);
                        if (k % 10 == 0) {
                            a = f.teleport();
                            b = f.teleport();
                        }
                        f.end();
                    }
                }
                expect("timer B: " + honest[kind] + (discounted ? " (legit)" : " (listener as it was: B)"),
                        "timer", !discounted);
            }
        }
        // cheats: a teleport provoked every 2 ticks, confirmed with the reply (1.21.11) or without (26.3, which sends
        // none), and 2 movements of its own in every tick
        for (int protocol : new int[]{774, PlayerData.PROTOCOL_26_3}) {
            Flyer f = new Flyer(protocol, true);
            int pending = -1;
            for (int k = 0; k < 100; k++) {
                if (pending >= 0) {
                    f.confirm(pending);
                    if (protocol < PlayerData.PROTOCOL_26_3) {
                        f.pos(-0.5); // the reply: the setback
                    }
                    pending = -1;
                }
                f.pos(0.25);
                f.pos(0.25);
                if (k % 2 == 0) {
                    pending = f.teleport();
                }
                f.end();
            }
            expect("timer B: blink " + (protocol < PlayerData.PROTOCOL_26_3 ? "1.21.11" : "26.3")
                    + ", 2 positions per tick and a setback every 2 ticks", "timer", true);
        }
        Flyer f = new Flyer(774, true);
        for (int k = 0; k < 40; k++) {
            f.confirm(9000 + k); // not one of ours: nothing to discount
            f.pos(0.25);
            f.pos(0.25);
            f.end();
        }
        expect("timer B: blink with an invented confirmation every tick", "timer", true);
    }

    /**
     * on top of a boat every tick is out of the model ("on top of an entity") and speed judges it with its
     * fixed maximum. Walking without sprint, vanilla reaches 0.098 / (1 - 0.546) = 0.216 blocks per tick on the
     * ground (0.10 is the speed attribute, not the speed): with walkSpeed 0.10 the momentum ran out within a dozen
     * ticks and the honest walk flagged (v=0.215 max=0.1 on 23/11). Speed, a sprint beyond vanilla and NoSlow on the
     * boat stay caught.
     */
    private static void entityTopSpeed() {
        String[] names = {"walks without sprint (legit)", "sprints (legit)", "walks sneaking (legit)",
                "Speed at 0.30 without sprint", "sprints at 0.36", "sneaking at 0.20 (NoSlow)"};
        boolean[] sprint = {false, true, false, false, true, false};
        boolean[] sneak = {false, false, true, false, false, true};
        double[] cheatSpeed = {0, 0, 0, 0.30, 0.36, 0.20};
        for (int i = 0; i < names.length; i++) {
            PlayerData d = fresh();
            MovementContext c = d.getContext();
            c.sprinting = sprint[i];
            c.packetSprinting = sprint[i];
            c.sneaking = sneak[i];
            c.packetSneaking = sneak[i];
            long t = 31_000_000L;
            Clock.set(t);
            d.onTickEnd();
            // vanilla on the ground (friction 0.6): v = v x 0.546 + 0.1 x 0.98, x1.3 sprinting, x0.3 sneaking
            double accel = 0.098 * (sprint[i] ? 1.3 : 1.0) * (sneak[i] ? 0.3 : 1.0);
            double x = 0.5;
            double v = 0.0;
            for (int k = 0; k < 160; k++) {
                t += 50L;
                Clock.set(t);
                c.supportedByBlock = true;
                c.lastSupportedAt = t;
                c.lastEntitySupportAt = t;
                c.sampledAt = t;
                v = cheatSpeed[i] > 0 ? cheatSpeed[i] : v * 0.546 + accel;
                x += v;
                d.handleMovement(64.0, x, 0.5, true);
                d.onTickEnd();
            }
            expect("speed: on top of the boat, " + names[i], "speed", cheatSpeed[i] > 0);
        }
    }

    /**
     * Going down stairs: the client lands on the edge of a step (vertical move first, at the start-of-tick x/z) and
     * moves past it in the same tick. The sampler must also look at (start x/z, new height), where the support is;
     * before, only the end position was offered and a one-tick landing was never confirmed (simulation and fly
     * flagged every step).
     */
    private static void edgeLanding() {
        PlayerData d = fresh();
        Clock.set(30_000_000L);
        d.handleMovement(64.0, 0.30, 0.5, true);
        d.drainRecentPositions();
        d.handleMovement(63.6, 0.55, 0.5, false);
        java.util.List<double[]> air = d.drainRecentPositions();
        d.handleMovement(63.0, 0.80, 0.5, true);
        java.util.List<double[]> landing = d.drainRecentPositions();
        boolean start = landing.stream().anyMatch(p -> p[0] == 0.55 && p[1] == 63.0 && p[2] == 0.5);
        boolean end = landing.stream().anyMatch(p -> p[0] == 0.80 && p[1] == 63.0 && p[2] == 0.5);
        expect2("landing on the edge of a step: the sampler also sees the start-of-tick x/z at the new height",
                start && end && landing.size() == 2);
        expect2("in the air: only the final position (no extra point)", air.size() == 1);
        d.handleMovement(63.0, 0.80, 0.5, true);
        expect2("standing on the ground: only the final position", d.drainRecentPositions().size() == 1);
    }

    private static void packetTicks() {
        PlayerData d = fresh();
        d.setClientProtocol(767);
        long t = 5_000_000L;
        Clock.set(t);
        d.handleMovement(64.0, 0.0, 0.0, true);
        d.onPacketMove();
        boolean[] certain = new boolean[6];
        for (int i = 0; i < certain.length; i++) {
            t += 50L;
            Clock.set(t);
            certain[i] = d.isTickCertain();
            d.handleRotation(new Vec2f(i, 0f));
            d.onPacketMove();
        }
        check("1.21.1: a packet every 50 ms -> certain windows after the first", d.hasTickClock() && !certain[0]
                && certain[1] && certain[5] && d.isTickViewSettled(), "");
        t += 150L;
        Clock.set(t);
        boolean idle = d.isTickCertain();
        d.handleRotation(new Vec2f(10f, 0f));
        d.onPacketMove();
        check("1.21.1: 150 ms without packets (standing, mouse still) -> uncertain window", !idle && !d.isTickViewSettled(), "");
        long before = d.getClientTick();
        d.noteFlyingKind(true, false);
        d.onPacketMove();
        check("1.21.1: duplicate (same position and rotation) -> no tick end", d.getClientTick() == before, "");
        t += 50L;
        Clock.set(t);
        d.handleMovement(64.0, 0.2, 0.0, true);
        d.handleRotation(new Vec2f(11f, 0f));
        d.onPacketMove();
        before = d.getClientTick();
        t += 20L;
        Clock.set(t);
        d.noteFlyingKind(false, true);
        d.onPacketMove();
        check("1.21.1: extra PosRot at the same position right after a movement (packet rotation) -> no tick end",
                !d.hasPendingPacketTick() && d.getClientTick() == before, "");
        t += 1000L;
        Clock.set(t);
        d.noteFlyingKind(false, true);
        d.onPacketMove();
        boolean pending = d.hasPendingPacketTick();
        d.cancelPendingPacketTick();
        check("1.21.1: standing for 1 s, PosRot at the same position and then USE_ITEM -> no tick end, uncertain window",
                pending && d.getClientTick() == before && !d.isTickCertain(), "");

        // the beat is broken (two packets 10 ms apart): only the momentum makes the next window certain
        boolean[] forced = new boolean[2];
        for (int k = 0; k < 2; k++) {
            PlayerData p = fresh();
            p.setClientProtocol(767);
            long u = 6_000_000L;
            Clock.set(u);
            double x = 0.0;
            p.handleMovement(64.0, x, 0.0, true);
            p.onPacketMove();
            u += 50L;
            Clock.set(u);
            x += k == 0 ? 0.28 : 0.0;
            p.handleMovement(64.0, x, 0.0, true);
            p.handleRotation(new Vec2f(1f, 0f));
            p.onPacketMove();
            u += 10L;
            Clock.set(u);
            x += k == 0 ? 0.28 : 0.0;
            if (k == 0) {
                p.handleMovement(64.0, x, 0.0, true);
            }
            p.handleRotation(new Vec2f(2f, 0f));
            p.onPacketMove();
            u += 50L;
            Clock.set(u);
            forced[k] = p.isTickCertain();
        }
        check("1.21.1: sprint on the ground (0.28 per tick) -> certain window even off the beat; standing -> no", forced[0] && !forced[1],
                "sprint " + forced[0] + " standing " + forced[1]);

        PlayerData m = fresh();
        m.setClientProtocol(774);
        m.handleRotation(new Vec2f(0f, 0f));
        m.onTickEnd();
        check("1.21.11: real tick end -> always certain, never a packet tick", m.isTickCertain() && m.isTickViewSettled()
                && !m.isPacketTickClient(), "");
    }

    // ---------------- droppedattack: a swing on a sure target without the attack ----------------
    private static boolean droppedWall;

    private static final dev.prisma.ac.platform.BlockWorld DROPPED_WORLD = new dev.prisma.ac.platform.BlockWorld() {
        @Override
        public boolean isChunkLoaded(int chunkX, int chunkZ) {
            return true;
        }

        @Override
        public boolean isSolid(int x, int y, int z) {
            return droppedWall;
        }

        @Override
        public String blockName(int x, int y, int z) {
            return droppedWall ? "GLASS" : "AIR";
        }

        @Override
        public List<double[]> collisionBoxes(int x, int y, int z) {
            return java.util.Collections.emptyList();
        }

        @Override
        public double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                                 boolean collision) {
            return droppedWall ? new double[]{x + dx, y + dy, z + dz} : null;
        }
    };

    private static void droppedAttack() {
        String[] names = {
                "swing alone on the target at 2.2 blocks -> flagged",
                "hit and swing every tick (vanilla) -> nothing",
                "swing with DROP in the same tick -> nothing",
                "swing with USE in the same tick -> nothing",
                "off-hand swing -> nothing",
                "spear in hand -> nothing",
                "item with its own reach -> nothing",
                "target changing size every tick -> nothing",
                "target spectating or riding -> nothing",
                "block in between (server trace) -> nothing",
                "block changed along the ray -> nothing",
                "block changed outside the ray -> flagged",
                "target at 3.2 blocks (beyond reach) -> nothing",
                "crosshair on the edge of the hitbox -> nothing",
        };
        boolean[] want = {true, false, false, false, false, false, false, false, false, false, false, true, false,
                false};
        for (int sc = 0; sc < names.length; sc++) {
            PlayerData k = fresh();
            droppedWall = sc == 9;
            dev.prisma.ac.check.combat.DroppedAttackCheck.testWorld = DROPPED_WORLD;
            long t = 14_000_000L + sc * 100_000L;
            Clock.set(t);
            int id = 300 + sc;
            dev.prisma.ac.data.ClientEntityView view = k.getEntityView();
            double tx = sc == 13 ? 0.27 : 0.0;
            double tz = sc == 12 ? 3.5 : 2.5;
            view.onSpawn(id, tx, 64.0, tz, 1, true);
            view.onAck(2);
            k.handleMovement(64.0, 0.0, 0.0, true);
            k.onTickEnd();
            MovementContext c = k.getContext();
            for (int tick = 0; tick < 60; tick++) {
                t += 50;
                Clock.set(t);
                view.onAck(2);
                c.heldSpear = sc == 5;
                c.itemReach = sc == 6 ? 3.0 : 0.0;
                double h = sc == 7 && tick % 2 == 1 ? 1.5 : 1.8;
                dev.prisma.ac.data.ClientEntityView.noteDimensions(id, 0.6, h, t, sc != 8);
                if (sc == 10) {
                    k.markBlockChange(0, 65, 1);
                } else if (sc == 11) {
                    k.markBlockChange(3, 65, 1);
                }
                k.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                if (tick < 10 || tick % 2 == 0 && sc == 1) {
                    k.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, id));
                    k.handleAttack(id);
                    k.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                } else if (tick >= 20 && tick % 2 == 0) {
                    k.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, sc == 4 ? 1 : 0));
                    if (sc == 2) {
                        k.handlePacketSignal(new PacketSignal(PacketSignal.Type.DROP, 0));
                    } else if (sc == 3) {
                        k.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
                    }
                }
                k.handleMovement(64.0, 0.0, 0.0, true);
                k.onTickEnd();
            }
            boolean flagged = flags.stream().anyMatch(f -> f.startsWith("droppedattack:"));
            expect2("droppedattack: " + names[sc], flagged == want[sc]);
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(id);
        }
        droppedWall = false;
        dev.prisma.ac.check.combat.DroppedAttackCheck.testWorld = null;
    }

    private static long afkClock = 30_000_000L;

    /** n client ticks, 50 ms apart; {@code press} says on which ones jump (or sneak) is held. */
    private static void afkTicks(PlayerData d, int n, java.util.function.IntPredicate press, boolean sneak) {
        afkTicks(d, n, press, sneak, t -> { });
    }

    /** As above; {@code each} runs before every tick end (a hand action, a turn of the view). */
    private static void afkTicks(PlayerData d, int n, java.util.function.IntPredicate press, boolean sneak,
                                 java.util.function.IntConsumer each) {
        MovementContext c = d.getContext();
        c.inputKnown = true;
        for (int t = 0; t < n; t++) {
            afkClock += 50L;
            Clock.set(afkClock);
            boolean on = press.test(t);
            if (sneak) {
                c.packetSneaking = on;
            } else {
                c.inputJump = on;
            }
            each.accept(t);
            d.onTickEnd();
        }
        c.inputJump = false;
        c.packetSneaking = false;
    }

    /** anti-AFK macros through PlayerData (the tick end and the PLAYER_INPUT keys). */
    private static void afkMacro() {
        PlayerData d = modernClient();
        afkTicks(d, 1200, t -> t % 40 == 0, false);
        expect("afkmacro: exact jump every 2 s for 1 minute (macro)", "afkmacro", true);
        d = modernClient();
        afkTicks(d, 1200, t -> t % 30 < 3, true);
        expect("afkmacro: exact shift every 1.5 s for 1 minute (macro)", "afkmacro", true);
        d = modernClient();
        afkTicks(d, 2400, t -> false, false);
        expect("afkmacro: standing for 2 minutes (AFK, legit)", "afkmacro", false);
        d = modernClient();
        // a hand: the same jump, but the gaps vary by a few ticks
        boolean[] jumps = new boolean[2400];
        for (int t = 0, k = 0; t < jumps.length; t += 25 + (k * 17) % 31, k++) {
            jumps[t] = true;
        }
        afkTicks(d, jumps.length, t -> jumps[t], false);
        expect("afkmacro: jumps at irregular times for 2 minutes (legit)", "afkmacro", false);
        d = modernClient();
        // a weight on the attack button at a cobblestone generator: the block grows back every 30 ticks and is dug
        // in 3, only the hand moves
        PlayerData gen = d;
        afkTicks(d, 2400, t -> false, false, t -> {
            if (t % 30 < 3) {
                gen.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
            }
        });
        expect("afkmacro: attack held on a generator for 2 minutes (legit)", "afkmacro", false);
        d = modernClient();
        // a sensor trembling on the desk: one count (0.15 degrees) out and back on two ticks, every few seconds
        boolean[] tremor = new boolean[2400];
        for (int t = 10, k = 0; t + 1 < tremor.length; t += 25 + (k * 17) % 31, k++) {
            tremor[t] = true;
        }
        PlayerData tr = d;
        afkTicks(d, tremor.length, t -> false, false, t -> {
            if (tremor[t]) {
                tr.handleRotation(new Vec2f(0.15f, 0f));
            } else if (t > 0 && tremor[t - 1]) {
                tr.handleRotation(new Vec2f(0f, 0f));
            }
        });
        expect("afkmacro: sensor trembling while standing for 2 minutes (legit)", "afkmacro", false);
        d = modernClient();
        d.setInVehicle(true);
        afkTicks(d, 1200, t -> t % 40 == 0, false);
        expect("afkmacro: exact jump but on a vehicle (not judged)", "afkmacro", false);
        d = modernClient();
        d.setClientProtocol(767);
        afkTicks(d, 1200, t -> t % 40 == 0, false);
        expect("afkmacro: exact jump from a 1.21.1 client (not judged)", "afkmacro", false);
        Clock.release();
    }

    private static long clutchClock = 20_000_000L;

    /**
     * A clutch fall: 10 ticks standing at {@code startY}, then off the edge ({@code vy0} 0.42 = a jump, -0.0784 = a
     * step off) down to the floor, braked like water below {@code waterTop}, then 6 ticks on the floor. out[0] = the
     * landing tick, out[1] = the first tick in which the floor is within 4.5 blocks of the eyes (computed here).
     */
    private static double[] clutchPath(double startY, double floor, double vy0, double waterTop, int[] out) {
        List<Double> ys = new ArrayList<>();
        for (int t = 0; t < 10; t++) {
            ys.add(startY);
        }
        double y = startY;
        double vy = vy0;
        while (true) {
            y += vy;
            if (y <= floor) {
                y = floor;
                break;
            }
            ys.add(y);
            vy = y < waterTop ? vy * 0.8 - 0.02 : (vy - 0.08) * 0.98;
        }
        out[0] = ys.size();
        for (int t = 0; t < 6; t++) {
            ys.add(floor);
        }
        out[1] = -1;
        for (int t = 10; t <= out[0]; t++) {
            if (ys.get(t - 1) + 1.62 - floor <= 4.5) {
                out[1] = t;
                break;
            }
        }
        double[] r = new double[ys.size()];
        for (int t = 0; t < r.length; t++) {
            r[t] = ys.get(t);
        }
        return r;
    }

    /** Plays the fall: the click before the movement, then the movement, the rotation and the tick end. */
    private static void clutchRun(PlayerData k, double[] ys, int landing, float[] pitch, boolean[] click) {
        for (int t = 0; t < ys.length; t++) {
            clutchClock += 50L;
            Clock.set(clutchClock);
            if (click[t]) {
                k.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            }
            k.handleMovement(ys[t], 0.5, 0.5, t < 10 || t >= landing);
            k.handleRotation(new Vec2f(0f, pitch[t]));
            k.onTickEnd();
        }
    }

    /**
     * The module: the view at 10 degrees, one tick at 90 with the click {@code delay} ticks after the first useful
     * tick and back at once; the pickup in the tick after the landing with another one-tick snap.
     */
    private static void clutchRobot(int n, int first, int landing, int delay, float[] pitch, boolean[] click) {
        java.util.Arrays.fill(pitch, 10f);
        int c = first + delay;
        pitch[c] = 90f;
        click[c] = true;
        pitch[landing + 1] = 90f;
        click[landing + 1] = true;
    }

    /**
     * A hand: the view goes down to 88 over 6 ticks with a bell-shaped speed, the click {@code delay} ticks after the
     * first useful tick, the view stays down until the pickup and goes up again slowly.
     */
    private static void clutchHuman(int n, int first, int landing, int delay, float[] pitch, boolean[] click) {
        int c = first + delay;
        for (int t = 0; t < n; t++) {
            double s = Math.max(0.0, Math.min(1.0, (t - (c - 6)) / 6.0));
            double down = 10.0 + 78.0 * s * s * (3.0 - 2.0 * s);
            double u = Math.max(0.0, Math.min(1.0, (t - (landing + 2)) / 5.0));
            pitch[t] = (float) (down - 60.0 * u * u * (3.0 - 2.0 * u));
        }
        click[c] = true;
        click[landing + 1] = true;
    }

    /**
     * 0.12.1: clutch (AutoMLG). The useful window by height and speed equals the one computed from the fall; a
     * landing on a slab is judged; a fall into existing water, a click out of reach and a fall without a clutch item
     * are not; three saves of the module flag, five by hand do not.
     */
    private static void clutch() {
        List<int[]> events = new ArrayList<>();
        dev.prisma.ac.check.movement.ClutchCheck.testEvents = events::add;
        try {
            // the useful window: {start, floor, vy0}
            double[][] windows = {{69, 64, -0.0784}, {72, 64, -0.0784}, {79, 64, -0.0784}, {94, 64, -0.0784},
                    {124, 64, -0.0784}, {72, 64, 0.42}, {79, 64, 0.42}, {83.5, 63.5, -0.0784}};
            for (double[] w : windows) {
                PlayerData k = fresh();
                k.getContext().heldItemType = "WATER_BUCKET";
                events.clear();
                int[] at = new int[2];
                double[] ys = clutchPath(w[0], w[1], w[2], -1e9, at);
                float[] pitch = new float[ys.length];
                boolean[] click = new boolean[ys.length];
                clutchRobot(ys.length, at[1], at[0], 0, pitch, click);
                clutchRun(k, ys, at[0], pitch, click);
                int want = at[0] - at[1] + 1;
                boolean ok = events.size() == 1 && events.get(0)[6] == want && events.get(0)[7] == 0;
                String what = (w[1] % 1.0 != 0.0 ? "on half a block, " : "") + (w[2] > 0 ? "with a jump, " : "")
                        + "fall of " + (int) (w[0] - w[1]) + " blocks";
                check("clutch: useful window, " + what, ok,
                        "expected " + want + ", seen " + (events.isEmpty() ? "no verdict" : events.get(0)[6]));
            }

            // not judged: existing water 3 blocks deep (the click in the landing tick, so that only the braking
            // stops it), the click 3 ticks before the reach, no clutch item
            String[] names = {"fall braked by water already there -> not judged",
                    "click before the floor is in reach -> not judged",
                    "no clutch item in hand -> not judged"};
            for (int sc = 0; sc < names.length; sc++) {
                PlayerData k = fresh();
                k.getContext().heldItemType = sc == 2 ? "STONE" : "WATER_BUCKET";
                events.clear();
                int[] at = new int[2];
                double[] ys = clutchPath(84, 64, -0.0784, sc == 0 ? 67 : -1e9, at);
                float[] pitch = new float[ys.length];
                boolean[] click = new boolean[ys.length];
                clutchRobot(ys.length, at[1], at[0], sc == 0 ? at[0] - at[1] : sc == 1 ? -3 : 0, pitch, click);
                clutchRun(k, ys, at[0], pitch, click);
                expect2("clutch: " + names[sc], events.isEmpty());
            }

            // sequences of 20-block falls down a staircase: the module flags at the third save, a hand never
            for (int human = 0; human < 2; human++) {
                PlayerData k = fresh();
                k.getContext().heldItemType = "WATER_BUCKET";
                events.clear();
                int saves = human == 1 ? 5 : 3;
                int robotic = 0;
                int flaggedAt = -1;
                for (int s = 0; s < saves; s++) {
                    int[] at = new int[2];
                    double top = 200 - 20 * s;
                    double[] ys = clutchPath(top, top - 20, -0.0784, -1e9, at);
                    float[] pitch = new float[ys.length];
                    boolean[] click = new boolean[ys.length];
                    if (human == 1) {
                        clutchHuman(ys.length, at[1], at[0], s % 2, pitch, click);
                    } else {
                        clutchRobot(ys.length, at[1], at[0], 0, pitch, click);
                    }
                    clutchRun(k, ys, at[0], pitch, click);
                    for (int[] e : events) {
                        robotic += e[0];
                        if (e[8] == 1 && flaggedAt < 0) {
                            flaggedAt = s + 1;
                        }
                    }
                    events.clear();
                }
                boolean flagged = flags.stream().anyMatch(f -> f.startsWith("clutch:"));
                if (human == 1) {
                    check("clutch: 5 saves by hand -> nothing", !flagged && robotic == 0,
                            "robotic " + robotic + "/" + saves);
                } else {
                    check("clutch: 3 saves of the module -> flagged at the third", flagged && flaggedAt == 3
                            && robotic == 3, "robotic " + robotic + "/" + saves + ", flag at " + flaggedAt);
                }
            }
        } finally {
            dev.prisma.ac.check.movement.ClutchCheck.testEvents = null;
        }
    }

    // ---------------- the strafe target's movement (/prisma bersaglio) ----------------
    /** Blocks for the strafe target: boxes listed under the cell of their min corner, every chunk loaded. */
    private static final class StrafeWorld implements dev.prisma.ac.platform.BlockWorld {
        private final java.util.Map<Long, List<double[]>> cells = new java.util.HashMap<>();

        private static long key(int x, int y, int z) {
            return (((long) x + 1000) * 4096 + (y + 1000)) * 4096 + (z + 1000);
        }

        StrafeWorld box(double x0, double y0, double z0, double x1, double y1, double z1) {
            cells.computeIfAbsent(key((int) Math.floor(x0), (int) Math.floor(y0), (int) Math.floor(z0)),
                    k -> new ArrayList<>()).add(new double[]{x0, y0, z0, x1, y1, z1});
            return this;
        }

        /** Full blocks for the cells x0..x1, y0..y1, z0..z1 (inclusive). */
        StrafeWorld fill(int x0, int x1, int y0, int y1, int z0, int z1) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        box(x, y, z, x + 1, y + 1, z + 1);
                    }
                }
            }
            return this;
        }

        @Override
        public boolean isChunkLoaded(int chunkX, int chunkZ) {
            return true;
        }

        @Override
        public boolean isSolid(int x, int y, int z) {
            return !collisionBoxes(x, y, z).isEmpty();
        }

        @Override
        public String blockName(int x, int y, int z) {
            return isSolid(x, y, z) ? "STONE" : "AIR";
        }

        @Override
        public List<double[]> collisionBoxes(int x, int y, int z) {
            return cells.getOrDefault(key(x, y, z), java.util.Collections.emptyList());
        }

        @Override
        public double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                                 boolean collision) {
            return null;
        }
    }

    /** {x, y, z, onGround, dir} at the start and after each of {@code ticks} ticks around (cx, cz). */
    private static double[][] strafeTrace(StrafeWorld world, StrafeMotion m, double cx, double cz, int ticks,
                                          java.util.Random random) {
        double[][] t = new double[ticks + 1][];
        t[0] = new double[]{m.x(), m.y(), m.z(), m.onGround() ? 1 : 0, m.dir()};
        for (int i = 1; i <= ticks; i++) {
            m.tick(world, cx, cz, random);
            t[i] = new double[]{m.x(), m.y(), m.z(), m.onGround() ? 1 : 0, m.dir()};
        }
        return t;
    }

    /** Ticks in which the target's box overlaps a block. */
    private static int strafeInBlock(StrafeWorld world, double[][] trace) {
        int n = 0;
        for (double[] p : trace) {
            if (!StrafeMotion.free(world, p[0], p[1], p[2])) {
                n++;
            }
        }
        return n;
    }

    /** Ground ticks at level {@code a}, at level {@code b} and anywhere else. */
    private static int[] strafeLevels(double[][] trace, double a, double b) {
        int[] n = new int[3];
        for (double[] p : trace) {
            if (p[3] == 1) {
                n[Math.abs(p[1] - a) < 1e-9 ? 0 : Math.abs(p[1] - b) < 1e-9 ? 1 : 2]++;
            }
        }
        return n;
    }

    /**
     * the strafe target of /prisma bersaglio. On flat ground at the three speeds: always 2.5-3.2 blocks from
     * the owner, never faster than its speed, jumps with the player arc, turns every 6-30 ticks. Then the blocks:
     * a wall makes it turn back, an exact slot holds it, it climbs a slab, goes down a block by falling, a low
     * ceiling stops the jump, at a cliff edge it turns back and never falls; never inside a block. Then where it
     * appears and where it looks.
     */
    private static void strafeTarget() {
        System.out.println("--- strafe target (/prisma bersaglio)");
        double cx = 0.5;
        double cz = 0.5;
        StrafeWorld flat = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8);
        String[] names = {"slow", "normal", "fast"};
        double[] speeds = {StrafeMotion.SLOW, StrafeMotion.NORMAL, StrafeMotion.FAST};
        for (int s = 0; s < speeds.length; s++) {
            java.util.Random random = new java.util.Random(103 + s);
            StrafeMotion m = StrafeMotion.spawn(flat, cx, 64, cz, 0f, speeds[s], random);
            if (m == null) {
                check("target " + names[s] + ": appears on the plane", false, "no place");
                continue;
            }
            double[][] t = strafeTrace(flat, m, cx, cz, 4000, random);
            double minD = Double.MAX_VALUE;
            double maxD = 0;
            double path = 0;
            double maxStep = 0;
            for (int i = 0; i < t.length; i++) {
                double d = Math.hypot(t[i][0] - cx, t[i][2] - cz);
                minD = Math.min(minD, d);
                maxD = Math.max(maxD, d);
                if (i > 0) {
                    double step = Math.hypot(t[i][0] - t[i - 1][0], t[i][2] - t[i - 1][2]);
                    path += step;
                    maxStep = Math.max(maxStep, step);
                }
            }
            double mean = path / (t.length - 1);
            int jumps = 0;
            int badJumps = 0;
            String badJump = "";
            for (int i = 1; i < t.length; i++) {
                if (t[i][3] == 0 && t[i - 1][3] == 1) {
                    jumps++;
                    int air = 0;
                    double peak = 0;
                    int j = i;
                    while (j < t.length && t[j][3] == 0) {
                        peak = Math.max(peak, t[j][1] - 64);
                        air++;
                        j++;
                    }
                    if (j < t.length && (air != 11 || Math.abs(peak - 1.2522) > 1e-3
                            || Math.abs(t[i][1] - 64.42) > 1e-9 || Math.abs(t[j][1] - 64) > 1e-9)) {
                        badJumps++;
                        badJump = String.format("in the air %d ticks, peak %.4f", air, peak);
                    }
                }
            }
            int inside = strafeInBlock(flat, t);
            check("target " + names[s] + ": distance always between 2.5 and 3.2",
                    minD >= StrafeMotion.MIN_DISTANCE - 1e-9 && maxD <= StrafeMotion.MAX_DISTANCE + 1e-9,
                    String.format("%.3f-%.3f", minD, maxD));
            check("target " + names[s] + ": mean speed close to its own, never above",
                    mean >= 0.6 * speeds[s] && mean <= speeds[s] && maxStep <= speeds[s] + 1e-9,
                    String.format("mean %.3f, max %.3f (given %.2f)", mean, maxStep, speeds[s]));
            check("target " + names[s] + ": jumps with the player's arc (0.42, peak 1.252, down at the 12th tick)",
                    jumps >= 20 && badJumps == 0, jumps + " jumps, " + badJumps + " crooked " + badJump);
            check("target " + names[s] + ": never inside a block", inside == 0, inside + " ticks");
            if (s == 1) {
                int last = 0;
                int turns = 0;
                int minGap = Integer.MAX_VALUE;
                int maxGap = 0;
                for (int i = 1; i < t.length; i++) {
                    if (t[i][4] != t[i - 1][4]) {
                        minGap = Math.min(minGap, i - last);
                        maxGap = Math.max(maxGap, i - last);
                        last = i;
                        turns++;
                    }
                }
                check("target: changes direction every 6-30 ticks", turns > 100 && minGap >= StrafeMotion.MIN_TURN
                        && maxGap <= StrafeMotion.MAX_TURN, turns + " changes, " + minGap + "-" + maxGap + " ticks");
            }
        }
        java.util.Random draws = new java.util.Random(7);
        int lo = Integer.MAX_VALUE;
        int hi = 0;
        for (int i = 0; i < 10_000; i++) {
            int n = StrafeMotion.interval(draws);
            lo = Math.min(lo, n);
            hi = Math.max(hi, n);
        }
        check("target: direction change interval from 6 to 30 inclusive", lo == 6 && hi == 30, lo + "-" + hi);

        // a wall at x = 3: it turns back before it, and still goes all around the free side
        StrafeWorld walled = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8).fill(3, 3, 64, 66, -8, 8);
        java.util.Random random = new java.util.Random(31);
        StrafeMotion m = StrafeMotion.spawn(walled, cx, 64, cz, 90f, StrafeMotion.FAST, random);
        double[][] t = strafeTrace(walled, m, cx, cz, 3000, random);
        double maxX = -99;
        double minZ = 99;
        double maxZ = -99;
        for (double[] p : t) {
            maxX = Math.max(maxX, p[0]);
            minZ = Math.min(minZ, p[2]);
            maxZ = Math.max(maxZ, p[2]);
        }
        int inside = strafeInBlock(walled, t);
        check("target: wall -> turns back, never inside, goes all around the free side",
                inside == 0 && maxX <= 2.7 + 1e-9 && minZ < -1.5 && maxZ > 2.5,
                String.format("x max %.3f, z %.2f..%.2f, inside %d", maxX, minZ, maxZ, inside));

        // an exact slot (0.6 wide) across the strafe: blocked both ways, it never moves sideways
        StrafeWorld slot = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8);
        for (int y = 64; y <= 65; y++) {
            slot.box(3, y, 0, 4, y + 1, 0.2).box(3, y, 0.8, 4, y + 1, 1);
        }
        random = new java.util.Random(5);
        m = new StrafeMotion(3.5, 64, 0.5, StrafeMotion.NORMAL, random);
        t = strafeTrace(slot, m, 0.7, 0.5, 400, random);
        double sideways = 0;
        for (double[] p : t) {
            sideways = Math.max(sideways, Math.abs(p[2] - 0.5));
        }
        inside = strafeInBlock(slot, t);
        check("target: stuck between two blocks -> does not move sideways, never inside",
                sideways < 1e-9 && inside == 0, String.format("sideways %.4f, inside %d", sideways, inside));

        // slabs from x = 2: it steps up 0.5 and down again, standing only on the two levels
        StrafeWorld slabs = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8);
        for (int x = 2; x <= 8; x++) {
            for (int z = -8; z <= 8; z++) {
                slabs.box(x, 64, z, x + 1, 64.5, z + 1);
            }
        }
        random = new java.util.Random(11);
        m = StrafeMotion.spawn(slabs, cx, 64, cz, 90f, StrafeMotion.NORMAL, random);
        t = strafeTrace(slabs, m, cx, cz, 3000, random);
        int[] levels = strafeLevels(t, 64, 64.5);
        inside = strafeInBlock(slabs, t);
        check("target: steps up onto the slab and down again, never inside",
                levels[0] > 0 && levels[1] > 0 && levels[2] == 0 && inside == 0,
                levels[0] + " ticks down, " + levels[1] + " on the slab, " + levels[2] + " elsewhere, inside " + inside);

        // one block lower from x = 2: it goes down by falling
        StrafeWorld ledge = new StrafeWorld().fill(-8, 1, 63, 63, -8, 8).fill(2, 8, 62, 62, -8, 8);
        random = new java.util.Random(13);
        m = StrafeMotion.spawn(ledge, cx, 64, cz, 90f, StrafeMotion.NORMAL, random);
        t = strafeTrace(ledge, m, cx, cz, 3000, random);
        levels = strafeLevels(t, 64, 63);
        inside = strafeInBlock(ledge, t);
        check("target: goes down a block by falling, never inside",
                levels[0] > 0 && levels[1] > 0 && levels[2] == 0 && inside == 0,
                levels[0] + " ticks above, " + levels[1] + " below, " + levels[2] + " elsewhere, inside " + inside);

        // a ceiling 2 blocks up: the jump does not go into it
        StrafeWorld low = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8).fill(-8, 8, 66, 66, -8, 8);
        random = new java.util.Random(17);
        m = StrafeMotion.spawn(low, cx, 64, cz, 0f, StrafeMotion.NORMAL, random);
        t = strafeTrace(low, m, cx, cz, 2000, random);
        double top = 0;
        for (double[] p : t) {
            top = Math.max(top, p[1]);
        }
        inside = strafeInBlock(low, t);
        check("target: ceiling at 2 blocks -> the jump stops, never inside",
                top <= 64 + 1e-9 && inside == 0, String.format("y max %.3f, inside %d", top, inside));

        // the floor ends at x = 2 over the void: it turns back at the edge and never falls
        StrafeWorld cliff = new StrafeWorld().fill(-8, 1, 63, 63, -8, 8);
        random = new java.util.Random(19);
        m = StrafeMotion.spawn(cliff, cx, 64, cz, 90f, StrafeMotion.FAST, random);
        t = strafeTrace(cliff, m, cx, cz, 3000, random);
        double minY = 99;
        maxX = -99;
        for (double[] p : t) {
            minY = Math.min(minY, p[1]);
            maxX = Math.max(maxX, p[0]);
        }
        inside = strafeInBlock(cliff, t);
        check("target: edge over the void -> turns back, never falls",
                minY >= 64 - 1e-9 && maxX < 2.3 && maxX > 1.5 && inside == 0,
                String.format("y min %.3f, x max %.3f, inside %d", minY, maxX, inside));

        // where it appears and where it looks
        StrafeMotion front = StrafeMotion.spawn(flat, cx, 64, cz, 0f, StrafeMotion.NORMAL, new java.util.Random(1));
        check("target: appears 2.8 blocks in front (toward +z with yaw 0)", front != null
                && Math.abs(front.x() - 0.5) < 1e-9 && Math.abs(front.z() - 3.3) < 1e-9 && front.y() == 64,
                front == null ? "null" : String.format("%.3f %.3f %.3f", front.x(), front.y(), front.z()));
        StrafeWorld blocked = new StrafeWorld().fill(-8, 8, 63, 63, -8, 8).fill(-3, 3, 64, 65, 3, 3);
        StrafeMotion aside = StrafeMotion.spawn(blocked, cx, 64, cz, 0f, StrafeMotion.NORMAL,
                new java.util.Random(1));
        check("target: wall in front -> appears to the side, free and at 2.8", aside != null && aside.z() < 2.7
                && StrafeMotion.free(blocked, aside.x(), aside.y(), aside.z())
                && Math.abs(Math.hypot(aside.x() - cx, aside.z() - cz) - 2.8) < 1e-9,
                aside == null ? "null" : String.format("%.3f %.3f", aside.x(), aside.z()));
        check("target: in the void without support -> no place",
                StrafeMotion.spawn(new StrafeWorld(), cx, 64, cz, 0f, StrafeMotion.NORMAL,
                        new java.util.Random(1)) == null, "");
        float[] look = StrafeMotion.look(2.8, 64 + 1.74, 0, 0, 64 + 1.62, 0);
        check("target: looks at the eyes of the one toward -x (yaw 90, slightly down)",
                Math.abs(look[0] - 90f) < 1e-3 && look[1] > 0f && look[1] < 5f,
                String.format("yaw %.3f, pitch %.3f", look[0], look[1]));
    }

    private static long fishClock;
    private static long fishTick;

    /** how one bite goes, as the listeners see it. */
    private static final int FISH_PULL = 0;
    /** The pull reaches the server before the bite's PONG. */
    private static final int FISH_EARLY = 1;
    /** The PONG that comes back is another marked one, not the bite's. */
    private static final int FISH_FOREIGN = 2;
    /** The held slot changes between the PONG and the pull. */
    private static final int FISH_SLOT = 3;
    /** The pull comes from the off hand, the rod is in the main hand. */
    private static final int FISH_OFFHAND = 4;
    /** A pull with no bite at all (and no fish coming). */
    private static final int FISH_NO_BITE = 5;
    /** No pull: the fish gets away (FAILED_ATTEMPT). */
    private static final int FISH_MISSED = 6;

    /** One bite: LURED, BITE with its marked PING, PONG at a client tick, the pull {@code ticks}/{@code gapMs} later. */
    private static void fishBite(PlayerData d, int how, int ticks, long gapMs) {
        dev.prisma.ac.check.world.AutoFishCheck c = d.getAutoFishCheck();
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        fishClock += 5000;
        Clock.set(fishClock);
        if (how == FISH_NO_BITE) {
            c.onUseItem(false, fishTick);
            c.onFishingOver();
            fishTick += 100;
            return;
        }
        c.onLured();
        fishClock += 2000;
        Clock.set(fishClock);
        int id = tx.createMarkerForTest();
        tx.onPingSent(id);
        c.onBite(id, true, false);
        fishClock += 40;
        Clock.set(fishClock);
        fishTick += 140;
        if (how == FISH_EARLY) {
            c.onUseItem(false, fishTick);
        }
        int answered = id;
        if (how == FISH_FOREIGN) {
            answered = tx.createMarkerForTest();
            tx.onPingSent(answered);
        }
        if (tx.onPong(answered) >= 0) {
            c.onPong(answered, fishTick);
        }
        if (how == FISH_SLOT) {
            c.onSlotChange();
        }
        fishClock += gapMs;
        Clock.set(fishClock);
        if (how == FISH_MISSED) {
            c.onMissed();
        } else if (how != FISH_EARLY) {
            c.onUseItem(how == FISH_OFFHAND, fishTick + ticks);
        }
        fishTick += ticks + 20;
        c.onFishingOver();
    }

    private static PlayerData fishFresh(boolean tickEnd) {
        PlayerData d = fresh();
        fishClock = 30_000_000L;
        fishTick = 1000;
        Clock.set(fishClock);
        if (tickEnd) {
            d.onTickEnd();
        }
        return d;
    }

    /** AutoFish, the pull counted in client ticks after the bite's PONG. */
    private static void autoFish() {
        PlayerData d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, 0, 20);
        }
        expect("autofish: 24 pulls always at the first tick (instant module)", "autofish", true);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, 5, 260);
        }
        expect("autofish: 24 pulls always at 5 ticks (fixed delay)", "autofish", true);

        int[] spread = {2, 4, 3, 5, 3, 6, 4, 2, 5, 3, 4, 7, 0, 1, 3};
        d = fishFresh(true);
        for (int i = 0; i < 45; i++) {
            fishBite(d, FISH_PULL, spread[i % spread.length], 50L * spread[i % spread.length] + 10);
        }
        expect("autofish: 45 pulls spread over 0-7 ticks (a hand)", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, i % 3 == 0 ? 1 : 0, 30);
        }
        expect("autofish: 24 pulls at 0-1 ticks (hand anticipating)", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 40; i++) {
            fishBite(d, i % 10 == 9 ? FISH_EARLY : FISH_PULL, 0, 20);
        }
        expect("autofish: first tick but an early pull every 10", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 40; i++) {
            fishBite(d, i % 8 == 7 ? FISH_MISSED : FISH_PULL, 0, 20);
        }
        expect("autofish: first tick but a missed bite every 8", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_FOREIGN, 0, 20);
        }
        expect("autofish: the PONG of another PING does not arm the reaction", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_SLOT, 0, 20);
        }
        expect("autofish: slot changed between bite and pull: no sample", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_OFFHAND, 0, 20);
        }
        expect("autofish: use with the hand without a rod: ignored", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_NO_BITE, 0, 20);
        }
        expect("autofish: rod used without a bite: nothing", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, i % 2, 300);
        }
        expect("autofish: 0-1 ticks but 300 ms after the reply (client stalled)", "autofish", false);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, 2, 300);
        }
        expect("autofish: 2 ticks and 300 ms: the stall counts only within 1 tick", "autofish", true);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, 0, 20);
            d.getAutoFishCheck().onReelIn();
        }
        expect("autofish: empty rod pull with no fish coming: not an early pull", "autofish", true);

        d = fishFresh(true);
        for (int i = 0; i < 24; i++) {
            fishBite(d, FISH_PULL, 0, 20);
            if (i % 10 == 9) {
                d.getAutoFishCheck().onLured();
                d.getAutoFishCheck().onReelIn();
            }
        }
        expect("autofish: empty rod pull with the fish coming: early pull", "autofish", false);
    }

    /**
     * where the server looks for the entities in contact (EntityContact), one region for the
     * pushing and the solid ones. A boat floating over a player swimming up touches the head, 1.8 above the feet; a
     * strider standing on the lava pushes as soon as the head touches its bottom, 1.7 above the feet (the pushers
     * stopped at 1.5). A lower pose counts as standing (the client stands up as soon as it fits), a taller box
     * (scale) reaches higher.
     */
    private static void entityContact() {
        // a boat at the water surface, its bottom at 63.75, centred on x 10.5 z 0.5
        double[] boat = {9.8125, 63.75, -0.1875, 11.1875, 64.3125, 1.1875};
        double[] swim = dev.prisma.ac.physics.EntityContact.region(10.5, 61.95, 0.5, 62.55);
        expect2("contact: boat on the head in contact",
                dev.prisma.ac.physics.EntityContact.overlaps(swim, boat));
        expect2("contact: in the swimming pose the head counts as standing (1.8)", swim[4] == 61.95 + 1.8 + 1.0);
        double[] low = dev.prisma.ac.physics.EntityContact.region(10.5, 60.5, 0.5, 62.3);
        expect2("contact: boat more than a block above the head does not count",
                !dev.prisma.ac.physics.EntityContact.overlaps(low, boat));
        double[] tall = dev.prisma.ac.physics.EntityContact.region(10.5, 60.5, 0.5, 63.0);
        expect2("contact: a taller player (scale) reaches the boat",
                dev.prisma.ac.physics.EntityContact.overlaps(tall, boat));
        double[] side = dev.prisma.ac.physics.EntityContact.region(12.125, 63.0, 0.5, 64.8);
        double[] away = dev.prisma.ac.physics.EntityContact.region(12.25, 63.0, 0.5, 64.8);
        expect2("contact: to the side within a block counts, beyond it does not",
                dev.prisma.ac.physics.EntityContact.overlaps(side, boat)
                        && !dev.prisma.ac.physics.EntityContact.overlaps(away, boat));
        // a strider on the lava (bottom 63.5, 0.9 wide, 1.7 high) over a player with the feet at 61.78
        double[] strider = {12.05, 63.5, 0.05, 12.95, 65.2, 0.95};
        double[] under = dev.prisma.ac.physics.EntityContact.region(12.3, 61.78, 0.6, 63.58);
        expect2("contact: strider above the head in contact (bottom 1.72 above the feet)",
                dev.prisma.ac.physics.EntityContact.overlaps(under, strider));
        // a mob standing on the block over a ceiling 2 high: its feet 1.2 over the head
        double[] onCeiling = {10.2, 67.0, 0.2, 10.8, 68.95, 0.8};
        double[] floor = dev.prisma.ac.physics.EntityContact.region(10.5, 64.0, 0.5, 65.8);
        expect2("contact: a mob on the block above a ceiling 2 high does not count",
                !dev.prisma.ac.physics.EntityContact.overlaps(floor, onCeiling));
    }

    /**
     * the bancoMira reader on a synthetic aim recording with a known reaction (180 ms after the target
     * reverses its strafe) and a known overshoot (2 degrees past the box, back inside 140 ms after leaving it).
     */
    private static void aimRecording() {
        java.nio.file.Path file = null;
        java.nio.file.Path cut = null;
        try {
            file = java.nio.file.Files.createTempFile("aim-unita-", ".csv.gz");
            MiraSim.Sample s = MiraSim.writeSample(file);
            MiraSim.Report r = MiraSim.analyze(MiraSim.read(file));
            check("aim: synthetic file read in full", r.rec.n > 0 && r.rec.badLines == 0 && !r.rec.truncated
                    && r.foreign == 0, r.rec.n + " frame, " + r.rec.badLines + " unreadable lines, "
                    + r.foreign + " rotations without mouse");
            check("aim: one reaction to the reversal, " + (int) s.reactionMs() + " ms",
                    r.reactionMs.size() == 1 && Math.abs(r.reactionMs.get(0) - s.reactionMs()) < 0.01
                            && r.anticipated == 0 && r.noResponse == 0,
                    r.reactionMs + " ms, anticipated " + r.anticipated + ", without response " + r.noResponse);
            check("aim: one flick toward the target, " + (int) s.flickMs() + " ms",
                    r.flicks.size() == 1 && r.toward == 1 && Math.abs(r.flicks.get(0).ms() - s.flickMs()) < 0.01,
                    r.flicks.size() + " flick, " + r.toward + " toward the target"
                            + (r.flicks.isEmpty() ? "" : ", " + r.flicks.get(0).ms() + " ms"));
            check("aim: overshoot " + s.overshootDeg() + " degrees, back in " + (int) s.backMs() + " ms",
                    r.overshootDeg.size() == 1 && Math.abs(r.overshootDeg.get(0) - s.overshootDeg()) < 0.01
                            && r.backMs.size() == 1 && Math.abs(r.backMs.get(0) - s.backMs()) < 0.01,
                    r.overshootDeg + " degrees, back " + r.backMs + " ms, without return " + r.noBack);
            check("aim: " + s.presses() + " clicks at " + s.cps() + " CPS, " + s.fullCharge() + " hits at full charge",
                    r.presses == s.presses() && Math.abs(r.cps() - s.cps()) < 0.01 && r.fullCharge == s.fullCharge()
                            && r.missCount() == s.misses(),
                    r.presses + " clicks, " + r.cps() + " CPS, full charge " + r.fullCharge + ", missed " + r.missCount());
            // A game closed badly leaves the gzip cut short: the reader keeps the frames before the cut.
            byte[] all = java.nio.file.Files.readAllBytes(file);
            cut = java.nio.file.Files.createTempFile("aim-unita-cut-", ".csv.gz");
            java.nio.file.Files.write(cut, java.util.Arrays.copyOf(all, all.length / 2));
            MiraSim.Recording half = MiraSim.read(cut);
            check("aim: truncated file read as far as it goes", half.truncated && half.n > 0 && half.n < r.rec.n,
                    half.n + " of " + r.rec.n + " frames, truncated " + half.truncated);
        } catch (java.io.IOException e) {
            check("aim: synthetic file", false, e.toString());
        } finally {
            for (java.nio.file.Path p : new java.nio.file.Path[] {file, cut}) {
                if (p != null) {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (java.io.IOException ignored) {
                        // a temp file left behind is harmless
                    }
                }
            }
        }
    }

    /**
     * The starting model in the jar (src/main/resources/model.yml): it has one weight, mean and std per feature of
     * the extractor and it loads; AimModel.installDefault copies it byte for byte into a folder without model.yml and
     * never replaces a model.yml already there (the admin's, or a retrained one). The Fabric jar packs it too.
     */
    private static void bundledModel() {
        java.nio.file.Path dir = null;
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger("prisma-units-bundled-model");
        logger.setUseParentHandlers(false);
        List<String> log = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                log.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            byte[] bundled;
            try (java.io.InputStream in = Units.class.getClassLoader().getResourceAsStream("model.yml")) {
                expect2("starting model: model.yml is a resource of the jar", in != null);
                if (in == null) {
                    return;
                }
                bundled = in.readAllBytes();
            }
            String text = new String(bundled, java.nio.charset.StandardCharsets.UTF_8);
            dev.prisma.ac.platform.YamlConfigView yml =
                    dev.prisma.ac.platform.YamlConfigView.load(new java.io.StringReader(text));
            int features = dev.prisma.ac.ml.FeatureExtractor.FEATURES;
            int weights = yml.getStringList("weights").size();
            int means = yml.getStringList("mean").size();
            int stds = yml.getStringList("std").size();
            expect2("starting model: " + weights + " weights, " + means + " means, " + stds + " std; the extractor has "
                    + features + " features", weights == features && means == features && stds == features);

            dir = java.nio.file.Files.createTempDirectory("prisma-model-start-");
            java.nio.file.Path target = dir.resolve("model.yml");
            boolean copied = dev.prisma.ac.ml.AimModel.installDefault(dir.toFile(), logger);
            expect2("starting model: copied into a folder without model.yml, byte for byte",
                    copied && java.util.Arrays.equals(java.nio.file.Files.readAllBytes(target), bundled));
            dev.prisma.ac.ml.AimModel model = new dev.prisma.ac.ml.AimModel();
            model.load(target.toFile(), logger);
            String said = log.isEmpty() ? "" : log.get(log.size() - 1);
            expect2("starting model: it loads, and the log says it is the starting model",
                    model.isLoaded() && (said.contains("starting model") || said.contains("modello di partenza")));

            // the admin's own model: another sample count, otherwise the same
            byte[] own = text.replace("samples: ", "samples: 1").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(target, own);
            boolean again = dev.prisma.ac.ml.AimModel.installDefault(dir.toFile(), logger);
            boolean kept = !again && java.util.Arrays.equals(java.nio.file.Files.readAllBytes(target), own);
            log.clear();
            model.load(target.toFile(), logger);
            said = log.isEmpty() ? "" : log.get(log.size() - 1);
            expect2("starting model: a model.yml already there is not replaced, and loads as the admin's",
                    kept && model.isLoaded() && !said.contains("starting model") && !said.contains("modello di partenza"));

            String fabric = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("fabric", "build.gradle")),
                    java.nio.charset.StandardCharsets.UTF_8);
            expect2("starting model: the Fabric jar packs it too",
                    java.util.regex.Pattern.compile("include [^\\n]*'model\\.yml'").matcher(fabric).find());
        } catch (Exception broken) {
            expect2("starting model: " + broken, false);
        } finally {
            logger.removeHandler(handler);
            if (dir != null) {
                try {
                    java.nio.file.Files.deleteIfExists(dir.resolve("model.yml"));
                    java.nio.file.Files.deleteIfExists(dir);
                } catch (java.io.IOException ignored) {
                    // a temp folder left behind is harmless
                }
            }
        }
    }

    private static long modelClock;
    private static float modelYaw;
    private static float modelPitch;

    /**
     * {@code ticks} rotations 50 ms apart, smooth (a steady turn, the same size every tick) or jittery (a
     * human-like spread). The smooth pitch changes sign every tick, so the turn never looks like the decaying tail
     * of the cinematic camera (which the check skips).
     */
    private static void modelTicks(PlayerData d, java.util.Random rnd, int ticks, boolean smooth, boolean attack) {
        for (int i = 0; i < ticks; i++) {
            modelClock += 50L;
            Clock.set(modelClock);
            if (attack && i % 10 == 0) {
                d.handleAttack(99);
            }
            double dy = smooth ? 2.0 + rnd.nextGaussian() * 0.03 : rnd.nextGaussian() * 3.0;
            double dp = smooth ? (i % 2 == 0 ? 0.4 : -0.4) + rnd.nextGaussian() * 0.01 : rnd.nextGaussian() * 1.5;
            if (Math.abs(modelPitch + dp) > 60.0) {
                dp = -dp;
            }
            modelYaw += (float) dy;
            modelPitch += (float) dp;
            d.handleRotation(new Vec2f(modelYaw, modelPitch));
            d.onTickEnd();
        }
    }

    /**
     * tools/train_model.py must judge the blocks as AimModelCheck does. The same rotations go through the
     * check, with a fixed test model, and, written as a recording by the bench exporter, through the "features" mode
     * of the trainer: the ten features, the llr and the sum must be the same (1e-9), and so must the flags. Then the
     * sum itself: one suspicious block among honest ones does not flag, a run of suspicious blocks does.
     */
    private static void modelParity() {
        java.nio.file.Path dir = null;
        try {
            dir = java.nio.file.Files.createTempDirectory("prisma-model-");
            java.nio.file.Path yml = dir.resolve("model.yml");
            java.nio.file.Path csv = dir.resolve("parity.csv");
            // The cv decides (a steady turn has cv near 0, a human spread near 0.5); the other weights are small but
            // not zero, so that every feature counts in the comparison. One std is 0: both sides must read it as 1.
            String[] weights = {"0.01", "0.01", "-12.0", "0.01", "0.01", "0.01", "0.01", "0.01", "0.01", "0.01"};
            String[] means = {"1.0", "1.0", "0.0", "1.0", "1.0", "1.0", "0.0", "3.0", "1.0", "1.0"};
            String[] stds = {"2.0", "2.0", "1.0", "2.0", "2.0", "0.5", "1.0", "3.0", "2.0", "0.0"};
            StringBuilder model = new StringBuilder("samples: 1\nbias: 4.0\n");
            for (String[] list : new String[][] {weights, means, stds}) {
                model.append(list == weights ? "weights" : list == means ? "mean" : "std").append(":\n");
                for (String value : list) {
                    model.append("  - ").append(value).append('\n');
                }
            }
            java.nio.file.Files.write(yml, model.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.util.logging.Logger quiet = java.util.logging.Logger.getLogger("prisma-units-model");
            quiet.setUseParentHandlers(false);
            dev.prisma.ac.ml.AimModel loaded = new dev.prisma.ac.ml.AimModel();
            loaded.load(yml.toFile(), quiet);

            List<double[]> javaRows = new ArrayList<>();
            List<Long> javaTimes = new ArrayList<>();
            dev.prisma.ac.check.aim.AimModelCheck.testModel = loaded;
            dev.prisma.ac.check.aim.AimModelCheck.testBlocks = row -> {
                javaRows.add(row);
                javaTimes.add(Clock.millis());
            };
            PlayerData d = fresh();
            ModelData.Tap tap = new ModelData.Tap(d);
            d.getChecks().add(tap);
            java.util.Random rnd = new java.util.Random(159L);
            modelClock = 30_000_000L;
            modelYaw = 0f;
            modelPitch = 0f;
            Clock.set(modelClock);
            d.onTickEnd();
            d.handleRotation(new Vec2f(0f, 0f));
            modelTicks(d, rnd, 800, false, true);   // 20 honest blocks
            modelTicks(d, rnd, 40, true, true);     // one odd block
            modelTicks(d, rnd, 800, false, true);   // 20 honest blocks
            modelTicks(d, rnd, 100, false, false);  // 5 s out of combat: the block being filled is emptied
            long runStart = modelClock;
            modelTicks(d, rnd, 400, true, true);    // 10 suspicious blocks in a row
            modelTicks(d, rnd, 400, false, true);   // 10 honest blocks
            java.nio.file.Files.write(csv, tap.csv().getBytes(java.nio.charset.StandardCharsets.UTF_8));

            int javaFlags = 0;
            boolean flaggedBeforeRun = false;
            for (int i = 0; i < javaRows.size(); i++) {
                if (javaRows.get(i)[12] > 0.5) {
                    javaFlags++;
                    flaggedBeforeRun |= javaTimes.get(i) < runStart;
                }
            }
            boolean sinkFlag = flags.stream().anyMatch(f -> f.startsWith("model:"));
            check("model: one suspicious block among honest blocks does not flag", !flaggedBeforeRun && javaRows.size() > 40,
                    javaRows.size() + " blocks");
            check("model: ten suspicious blocks in a row flag", javaFlags >= 1 && sinkFlag,
                    javaFlags + " flags");

            List<String> python = modelTrainer(csv, yml);
            if (python == null) {
                System.out.printf("%-6s %-62s %s%n", "SKIP", "model: Java/Python feature parity",
                        "python or tools/train_model.py not found");
                return;
            }
            List<String[]> pyRows = new ArrayList<>();
            for (String line : python) {
                if (!line.isBlank()) {
                    pyRows.add(line.trim().split(" "));
                }
            }
            boolean sameCount = pyRows.size() == javaRows.size();
            double worst = 0.0;
            int flagDiff = 0;
            int timeDiff = 0;
            boolean parsed = true;
            for (int i = 0; sameCount && i < javaRows.size(); i++) {
                double[] a = javaRows.get(i);
                String[] b = pyRows.get(i);
                if (b.length != 14) {
                    parsed = false;
                    break;
                }
                for (int k = 0; k < 12; k++) {
                    double y = Double.parseDouble(b[k + 1]);
                    double scale = Math.max(1.0, Math.max(Math.abs(a[k]), Math.abs(y)));
                    worst = Math.max(worst, Math.abs(a[k] - y) / scale);
                }
                if ((a[12] > 0.5) != b[13].equals("1")) {
                    flagDiff++;
                }
                long pyGap = Long.parseLong(b[0]) - Long.parseLong(pyRows.get(0)[0]);
                if (pyGap != javaTimes.get(i) - javaTimes.get(0)) {
                    timeDiff++;
                }
            }
            check("model: same blocks in Java and in Python", sameCount && parsed && timeDiff == 0,
                    "Java " + javaRows.size() + ", Python " + pyRows.size() + ", different times " + timeDiff);
            check("model: features, llr and sum equal in Java and in Python", sameCount && parsed && worst <= 1e-9,
                    "max relative deviation " + worst);
            check("model: same flags in Java and in Python", sameCount && parsed && flagDiff == 0,
                    javaFlags + " flags in Java, " + flagDiff + " different");
        } catch (java.io.IOException | InterruptedException e) {
            check("model: Java/Python parity", false, e.toString());
        } finally {
            dev.prisma.ac.check.aim.AimModelCheck.testModel = null;
            dev.prisma.ac.check.aim.AimModelCheck.testBlocks = null;
            Clock.release();
            if (dir != null) {
                for (String name : new String[] {"model.yml", "parity.csv"}) {
                    try {
                        java.nio.file.Files.deleteIfExists(dir.resolve(name));
                    } catch (java.io.IOException ignored) {
                        // a temp file left behind is harmless
                    }
                }
                try {
                    java.nio.file.Files.deleteIfExists(dir);
                } catch (java.io.IOException ignored) {
                    // a temp folder left behind is harmless
                }
            }
        }
    }

    /** The output of {@code train_model.py features}, or null without Python (python3, then python) or the script. */
    private static List<String> modelTrainer(java.nio.file.Path csv, java.nio.file.Path yml)
            throws java.io.IOException, InterruptedException {
        java.nio.file.Path script = java.nio.file.Paths.get("tools", "train_model.py");
        if (!java.nio.file.Files.exists(script)) {
            return null;
        }
        for (String python : new String[] {"python3", "python"}) {
            Process process;
            try {
                process = new ProcessBuilder(python, script.toString(), "features", csv.toString(),
                        "--model", yml.toString()).redirectErrorStream(true).start();
            } catch (java.io.IOException missing) {
                continue;
            }
            byte[] out = process.getInputStream().readAllBytes();
            if (process.waitFor() == 0) {
                return java.util.Arrays.asList(new String(out, java.nio.charset.StandardCharsets.UTF_8).split("\\R"));
            }
        }
        return null;
    }

    /**
     * the engine's walk of the cells a move passes through (InsideBlocks, where a bubble column pushes)
     * against the bench client's own port (InsideWalk), written apart from the game's code: the same cells, in the
     * same order, with the same touch and long-step marks, on random moves (still, tiny, short, long; recorded or not;
     * both axis orders; positions on the block grid too). A move with a cell at the edge (the engine leaves those
     * bubbles out of the model) is counted, not compared. Then the push: WorldForces.bubblePush against the
     * client's vBubble, on a grid of velocities.
     */
    private static void bubbleVisitParity() {
        java.util.Random r = new java.util.Random(182);
        double[] heights = {1.8, (double) 1.5F, (double) 0.6F};
        double[] halves = {0.6 / 2.0, (double) 0.6F / 2.0};
        int compared = 0;
        int same = 0;
        int atEdge = 0;
        int longMoves = 0;
        int byAxis = 0;
        String first = "";
        for (int i = 0; i < 40000; i++) {
            double[] from = new double[3];
            for (int a = 0; a < 3; a++) {
                from[a] = r.nextDouble() * 10.0 - 5.0;
                if (r.nextInt(4) == 0) {
                    // on the block grid (sixteenths), where the box edges meet the cell faces
                    from[a] = Math.round(from[a] * 16.0) / 16.0;
                }
            }
            int mode = i % 6;
            double size = mode == 0 ? 0.0 : mode == 1 ? 1.0E-6 : mode == 2 ? 0.08 : mode == 3 ? 0.5 : mode == 4 ? 1.3 : 3.5;
            double[] to = new double[3];
            for (int a = 0; a < 3; a++) {
                double d = (r.nextDouble() * 2.0 - 1.0) * size;
                if (r.nextInt(3) == 0) {
                    d = 0.0; // one axis still: a fall, a walk on the level
                }
                to[a] = from[a] + d;
            }
            boolean axis = r.nextBoolean();
            double askX = (r.nextDouble() * 2.0 - 1.0) * size;
            double askZ = (r.nextDouble() * 2.0 - 1.0) * size;
            double half = halves[r.nextInt(halves.length)];
            double height = heights[r.nextInt(heights.length)];
            List<int[]> core = dev.prisma.ac.physics.BubbleProbe.visits(from, to, axis, askX, askZ, half, height);
            boolean edge = false;
            boolean longStep = false;
            for (int[] v : core) {
                edge |= v[5] == 1;
                longStep |= v[4] == 1;
            }
            if (edge) {
                atEdge++;
                continue;
            }
            compared++;
            longMoves += longStep ? 1 : 0;
            byAxis += axis ? 1 : 0;
            List<int[]> bench = InsideWalk.walk(from, to, axis, askX, askZ, half, height);
            boolean ok = core.size() == bench.size();
            for (int k = 0; ok && k < core.size(); k++) {
                for (int j = 0; j < 5; j++) {
                    ok &= core.get(k)[j] == bench.get(k)[j];
                }
            }
            if (ok) {
                same++;
            } else if (first.isEmpty()) {
                first = " first difference: from " + java.util.Arrays.toString(from) + " to " + java.util.Arrays.toString(to)
                        + " axes " + axis + " (" + askX + ", " + askZ + ") half " + half + " height " + height
                        + ": engine " + core.size() + " cells, bench " + bench.size();
            }
        }
        check("bubbles: visited cells, engine and bench", same == compared && compared > 30000,
                same + "/" + compared + " equal (long " + longMoves + ", by axes " + byAxis + "), " + atEdge
                        + " at the edge skipped" + first);
        Client c = new Client(new World(), 0.0, 0.0, 0.0);
        int pushes = 0;
        int pushSame = 0;
        String pushFirst = "";
        for (int n = -260; n <= 260; n++) {
            double vy = n / 100.0 + (n % 7) * 1.0E-9;
            for (int m = 0; m < 4; m++) {
                boolean down = (m & 1) == 1;
                boolean top = (m & 2) == 2;
                double[] a = dev.prisma.ac.physics.BubbleProbe.push(vy, 3.0, down, top);
                double[] b = c.bubbleForTest(vy, 3.0, down, top);
                pushes++;
                if (a[0] == b[0] && a[1] == b[1]) {
                    pushSame++;
                } else if (pushFirst.isEmpty()) {
                    pushFirst = " first difference: vy " + vy + (down ? " down" : " up") + (top ? " above" : " inside")
                            + ": engine " + a[0] + "/" + a[1] + ", bench " + b[0] + "/" + b[1];
                }
            }
        }
        check("bubbles: push, engine and bench", pushSame == pushes, pushSame + "/" + pushes + " equal" + pushFirst);
    }

    /** the Riptide window of the old engine's movement checks (RiptideWindow). */
    private static void riptideWindow() {
        // the server's flag alone
        dev.prisma.ac.data.RiptideWindow w = new dev.prisma.ac.data.RiptideWindow();
        boolean idle = w.update(false, 0, 1000L, 1L, 1L);
        boolean flag = w.update(true, 1, 1050L, 1L, 1L);
        boolean after = w.update(false, 2, 1100L, 2L, 1L);
        check("riptide window: the server's flag alone", !idle && flag && !after, idle + " " + flag + " " + after);
        // a sure release with no flag: open on the release and one sample, closed at the second
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(true, true, 1000L + 1300L, 10);
        boolean r0 = w.update(false, 10, 1000L, 5L, 5L);
        boolean r1 = w.update(false, 11, 1050L, 5L, 5L);
        boolean r2 = w.update(false, 12, 1100L, 5L, 5L);
        check("riptide window: sure release, no server flag", r0 && r1 && !r2, r0 + " " + r1 + " " + r2);
        // a sure release the server launches: open through the flag, then until a transaction sent after it is acked
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(true, true, 1000L + 1300L, 10);
        boolean s0 = w.update(false, 10, 1000L, 5L, 5L);
        boolean s1 = w.update(true, 11, 1050L, 6L, 5L);
        boolean s2 = w.update(true, 21, 1550L, 15L, 14L);
        boolean s3 = w.update(false, 22, 1600L, 20L, 19L);
        boolean s4 = w.update(false, 23, 1650L, 21L, 19L);
        boolean s5 = w.update(false, 24, 1700L, 22L, 20L);
        check("riptide window: sure release, flag, then the ack", s0 && s1 && s2 && s3 && s4 && !s5,
                s0 + " " + s1 + " " + s2 + " " + s3 + " " + s4 + " " + s5);
        // an uncertain release the exact engine explains as a launch, tick after tick: open past the samples, until
        // the spin and the ping margin are over
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(false, true, 1000L + 1300L, 10);
        boolean u0 = w.update(false, 10, 1000L, 5L, 5L);
        w.onExactTick(true, true);
        boolean u1 = w.update(false, 12, 1100L, 5L, 5L);
        w.onExactTick(true, false);
        boolean u2 = w.update(false, 30, 2300L, 5L, 5L);
        w.onExactTick(true, false);
        boolean u3 = w.update(false, 31, 2301L, 5L, 5L);
        check("riptide window: uncertain release explained, the spin and the ping", u0 && u1 && u2 && !u3,
                u0 + " " + u1 + " " + u2 + " " + u3);
        // ... the first tick it does not explain closes it before the next movement
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(false, true, 1000L + 1300L, 10);
        boolean e0 = w.update(false, 10, 1000L, 5L, 5L);
        w.onExactTick(true, true);
        boolean e1 = w.update(false, 12, 1100L, 5L, 5L);
        w.onExactTick(false, false);
        boolean e2 = w.update(false, 12, 1150L, 5L, 5L);
        check("riptide window: uncertain release, a tick not explained", e0 && e1 && !e2, e0 + " " + e1 + " " + e2);
        // ... a release tick explained without the launch's push: closed at the second sample, as a sure one
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(false, true, 1000L + 1300L, 10);
        boolean p0 = w.update(false, 10, 1000L, 5L, 5L);
        w.onExactTick(true, false);
        boolean p1 = w.update(false, 11, 1050L, 5L, 5L);
        w.onExactTick(true, false);
        boolean p2 = w.update(false, 12, 1100L, 5L, 5L);
        check("riptide window: uncertain release, no launch in the engine", p0 && p1 && !p2, p0 + " " + p1 + " " + p2);
        // ... and with riptidephysics off (no engine to explain it): closed at the second sample
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(false, false, 1000L + 1300L, 10);
        boolean m0 = w.update(false, 10, 1000L, 5L, 5L);
        w.onExactTick(true, true);
        boolean m1 = w.update(false, 12, 1100L, 5L, 5L);
        check("riptide window: uncertain release, riptidephysics off", m0 && !m1, m0 + " " + m1);
        // the cap: transactions never acked after the flag go off
        w = new dev.prisma.ac.data.RiptideWindow();
        w.onRelease(true, true, 1000L + 1300L, 10);
        w.update(true, 11, 1050L, 6L, 5L);
        boolean c0 = w.update(false, 22, 2300L, 30L, 5L);
        boolean c1 = w.update(false, 23, 2350L, 31L, 5L);
        check("riptide window: the cap without acks", c0 && !c1, c0 + " " + c1);
        // a new release opens it again
        w.onRelease(true, true, 3000L + 1300L, 40);
        boolean n0 = w.update(false, 40, 3000L, 32L, 32L);
        check("riptide window: a new release", n0 && w.isOpen() && !w.serverLaunched(), String.valueOf(n0));
        // the server's launch: confirmed while its flag is on and until the window closes after it
        w.update(true, 41, 3050L, 33L, 32L);
        boolean l0 = w.serverLaunched();
        w.update(false, 42, 3100L, 34L, 33L);
        boolean l1 = w.serverLaunched();
        w.update(false, 43, 3150L, 35L, 34L);
        boolean l2 = w.serverLaunched();
        check("riptide window: the server's launch confirmed", l0 && l1 && !l2, l0 + " " + l1 + " " + l2);
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-62s %s%n", ok ? "OK" : "ERROR", name, detail);
    }

    private static Check byName(PlayerData d, String name) {
        for (Check c : d.getChecks()) {
            if (c.getName().equals(name)) {
                return c;
            }
        }
        throw new IllegalStateException(name);
    }

    /** Sus list score: weights, variety, halving, order, offline. */
    private static void susList() {
        Check.testSink = (c, i) -> { };
        dev.prisma.ac.sus.SuspicionService sus = new dev.prisma.ac.sus.SuspicionService(null);
        long t0 = 20_000_000L;
        Clock.set(t0);
        PlayerData a = new PlayerData(new UUID(1L, 1L), "Alfa");
        PlayerData b = new PlayerData(new UUID(2L, 2L), "Beta");
        PlayerData c = new PlayerData(new UUID(3L, 3L), "Gamma");
        // Alfa: 5 flags from the same check (default weight 1) -> 5 points
        for (int i = 0; i < 5; i++) {
            sus.onViolation(a, byName(a, "killaura"), "test");
        }
        // Beta: 3 flags -> 3 points, below the threshold of 4
        for (int i = 0; i < 3; i++) {
            sus.onViolation(b, byName(b, "reach"), "test");
        }
        // Gamma: 4 flags from 3 different categories -> 1 + 1.3 + 1.6 + 1.6 = 5.5
        sus.onViolation(c, byName(c, "killaura"), "Combat");
        sus.onViolation(c, byName(c, "fly"), "Movement");
        sus.onViolation(c, byName(c, "quantization"), "Aim");
        sus.onViolation(c, byName(c, "quantization"), "Aim");
        java.util.List<dev.prisma.ac.sus.SuspicionService.Suspect> list = sus.snapshot();
        check("sus: below the threshold not listed (Beta 3 points)",
                list.stream().noneMatch(s -> s.name.equals("Beta")), list.size() + " in the list");
        check("sus: variety of categories weighs more (Gamma 5.5)",
                Math.abs(sus.scoreOf(c.getUuid()) - 5.5) < 1e-6, "Gamma=" + sus.scoreOf(c.getUuid()));
        check("sus: order by score (Gamma before Alfa)",
                list.size() == 2 && list.get(0).name.equals("Gamma") && list.get(1).name.equals("Alfa"),
                list.isEmpty() ? "-" : list.get(0).name + ", " + list.get(list.size() - 1).name);
        check("sus: count per check in the card",
                list.get(0).counts.get("quantization") == 2, list.get(0).counts.toString());
        Clock.set(t0 + 10 * 60_000L);
        check("sus: halves in 10 minutes (Alfa 5 -> 2.5)",
                Math.abs(sus.scoreOf(a.getUuid()) - 2.5) < 1e-6, "Alfa=" + sus.scoreOf(a.getUuid()));
        check("sus: after halving it leaves the list", sus.snapshot().stream()
                .noneMatch(s -> s.name.equals("Alfa")), "");
        // offline: stays in the list (gray) and then disappears
        Clock.set(t0 + 11 * 60_000L);
        for (int i = 0; i < 20; i++) {
            sus.onViolation(a, byName(a, "killaura"), "test");
        }
        sus.onQuit(a.getUuid());
        Clock.set(t0 + 20 * 60_000L);
        dev.prisma.ac.sus.SuspicionService.Suspect off = sus.find(a.getUuid());
        check("sus: who quits stays in the list as offline", off != null && !off.isOnline(), off == null ? "gone" : "offline");
        Clock.set(t0 + 27 * 60_000L);
        check("sus: after 15 minutes offline it disappears", sus.find(a.getUuid()) == null, "");
        check("sus: clear", !sus.clear(new UUID(9L, 9L)) && sus.clear(c.getUuid()), "");
        Check.testSink = null;
    }

    // =====================================================================
    //  Resource pack: the answers to the server's resource pack
    // =====================================================================

    private static final UUID RP1 = new UUID(199L, 1L);
    private static final UUID RP2 = new UUID(199L, 2L);
    private static final UUID RP3 = new UUID(199L, 3L);
    /** 0 = factory values, 1 = B on (minLoadMs 500). Per mode: honest cases, their flags, fake cases, caught. */
    private static int rpMode;
    private static final int[][] rpCount = new int[2][4];

    /** A player of the given protocol (-1 = not known yet), Bedrock if asked. */
    private static ResourcePackCheck rpPlayer(int protocol, boolean bedrock) {
        PlayerData d = fresh();
        if (bedrock) {
            d = new PlayerData(new UUID(0L, 199L), "bedrock");
        }
        d.setClientProtocol(protocol);
        return d.getResourcePackCheck();
    }

    /** One case: the expected number of resourcepack flags. */
    private static void rpCase(String name, boolean honest, int expected) {
        long got = flags.stream().filter(f -> f.startsWith("resourcepack:")).count();
        boolean ok = got == expected;
        if (!ok) {
            failures++;
        }
        int[] n = rpCount[rpMode];
        if (honest) {
            n[0]++;
            n[1] += (int) got;
        } else {
            n[2]++;
            n[3] += got > 0 ? 1 : 0;
        }
        System.out.printf("%-6s %-62s %s%n", ok ? "OK" : "ERROR", "resourcepack: " + name,
                got == 0 ? "(no flag)" : flags.toString());
    }

    /** A real client's pack: ACCEPTED, DOWNLOADED and SUCCESSFULLY_LOADED at the given offsets from the push. */
    private static void rpReal(ResourcePackCheck c, UUID pack, long push, long accepted, long downloaded, long loaded) {
        c.onPush(pack, push);
        c.onAnswer(pack, ResourcePackCheck.ACCEPTED, push + accepted);
        c.onAnswer(pack, ResourcePackCheck.DOWNLOADED, push + downloaded);
        c.onAnswer(pack, ResourcePackCheck.SUCCESSFULLY_LOADED, push + loaded);
    }

    /** The bench's factory settings with only resourcepack.minLoadMs changed (0 = the factory value). */
    private static Object[] rpMinLoad(double ms, Object[] restore) {
        try {
            java.lang.reflect.Field factory = Check.class.getDeclaredField("FACTORY");
            factory.setAccessible(true);
            dev.prisma.ac.Settings settings = (dev.prisma.ac.Settings) factory.get(null);
            java.lang.reflect.Field snapshot = dev.prisma.ac.Settings.class.getDeclaredField("snapshot");
            snapshot.setAccessible(true);
            java.lang.reflect.Field mitigation = dev.prisma.ac.mitigation.Mitigation.class.getDeclaredField("config");
            mitigation.setAccessible(true);
            if (restore != null) {
                snapshot.set(settings, restore[0]);
                mitigation.set(null, restore[1]);
                return null;
            }
            Object[] saved = {snapshot.get(settings), mitigation.get(null)};
            org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
            y.set("checks.resourcepack.minLoadMs", ms);
            settings.load(new dev.prisma.ac.compat.BukkitConfigView(y));
            return saved;
        } catch (ReflectiveOperationException broken) {
            throw new IllegalStateException(broken);
        }
    }

    private static void resourcePack() {
        final int acc = ResourcePackCheck.ACCEPTED;
        final int dl = ResourcePackCheck.DOWNLOADED;
        final int ok = ResourcePackCheck.SUCCESSFULLY_LOADED;
        final long t = 9_900_000L;
        ResourcePackCheck.Early.clear();
        ResourcePackCheck c;

        // ---- honest, factory values: 0 flags ----
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 60, 900, 2200);
        rpCase("new pack (downloaded in 840 ms, loaded after 1.3 s)", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 40, 45, 1120);
        rpCase("cached pack (DOWNLOADED 5 ms after ACCEPTED)", true, 0);

        c = rpPlayer(777, false);
        rpReal(c, RP1, t, 8000, 8050, 9100);
        rpCase("pack screen, click on Yes after 8 s (26.3)", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, ResourcePackCheck.DECLINED, t + 40);
        rpCase("declined / server packs disabled", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        rpCase("required one declined: the client disconnects", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, ResourcePackCheck.INVALID_URL, t + 40);
        rpCase("invalid URL", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, ResourcePackCheck.FAILED_DOWNLOAD, t + 3000);
        rpCase("download failed", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onPush(RP2, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP2, acc, t + 40);
        c.onAnswer(RP1, ResourcePackCheck.FAILED_DOWNLOAD, t + 2000);
        c.onAnswer(RP2, ResourcePackCheck.DISCARDED, t + 2000);
        rpCase("batch: one pack failed, the other DISCARDED", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, dl, t + 500);
        c.onAnswer(RP1, ResourcePackCheck.FAILED_RELOAD, t + 1700);
        rpCase("reload failed", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        rpCase("pop before the download (then nothing)", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 40, 600, 1800);
        rpReal(c, RP2, t + 5000, 40, 600, 1800);
        c.onAnswer(RP1, ok, t + 6800); // the second reload loads the first pack again
        c.onAnswer(RP2, ok, t + 20000); // the pop of the first: the other one is loaded again
        rpCase("pop after / second pack: SUCCESSFULLY_LOADED repeated", true, 0);

        c = rpPlayer(774, false);
        for (UUID p : new UUID[]{RP1, RP2, RP3}) {
            c.onPush(p, t);
            c.onAnswer(p, acc, t + 40);
        }
        for (UUID p : new UUID[]{RP1, RP2, RP3}) {
            c.onAnswer(p, dl, t + 700);
        }
        for (UUID p : new UUID[]{RP1, RP2, RP3}) {
            c.onAnswer(p, ok, t + 1900);
        }
        rpCase("three packs in the same push (one batch, one reload)", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 40, 45, 1100);
        rpReal(c, RP1, t + 30000, 40, 45, 1100);
        rpCase("same UUID sent again (the old one goes silent)", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, dl, t + 45);
        c.onPush(RP1, t + 1095);
        c.onAnswer(RP1, ok, t + 1100); // sent before the client saw the second push
        c.onAnswer(RP1, acc, t + 1140);
        c.onAnswer(RP1, dl, t + 1145);
        c.onAnswer(RP1, ok, t + 2200);
        rpCase("sent again with SUCCESSFULLY_LOADED in flight", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 400, 405, 1500);
        rpCase("ping 400 ms", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 1600, 1600, 1600);
        rpCase("burst: the three answers together 1.6 s after the push", true, 0);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 60, 65, 70);
        rpCase("user reload in progress: loaded RTT+10 ms after the push", true, 0);

        rpPlayer(774, false);
        UUID player = new UUID(7L, 7L);
        ResourcePackCheck.Early.hold(player, RP1, ResourcePackCheck.PUSH, t);
        ResourcePackCheck.Early.hold(player, RP1, acc, t + 40);
        ResourcePackCheck.Early.hold(player, RP1, dl, t + 45);
        ResourcePackCheck.Early.hold(player, RP1, ok, t + 1100);
        c = rpPlayer(774, false);
        ResourcePackCheck.Early.replay(player, c);
        rpCase("configuration phase, replayed on join", true, 0);
        expect2("resourcepack: buffer empty after the join", ResourcePackCheck.Early.size() == 0);

        c = rpPlayer(764, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, ok, t + 1200);
        rpCase("client 1.20.2 (764) via ViaVersion, no DOWNLOADED", true, 0);

        c = rpPlayer(765, false);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, ok, t + 40);
        rpCase("client 1.20.3 (765): excluded until it is read", true, 0);

        c = rpPlayer(774, true);
        rpReal(c, RP1, t, 30, 30, 30);
        c.onAnswer(RP2, acc, t + 30);
        c.onAnswer(RP2, ok, t + 30);
        rpCase("Bedrock (Geyser answers by itself)", true, 0);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, ok, t + 40);
        rpCase("proxy answer without ACCEPTED", true, 0);

        c = rpPlayer(-1, false);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, ok, t + 40);
        rpCase("client version not known yet", true, 0);

        // ---- spoofed, factory values ----
        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 60);
        c.onAnswer(RP1, ok, t + 60);
        rpCase("spoof: DECLINED replaced by ACCEPTED+LOADED", false, 1);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 60);
        c.onAnswer(RP1, ok, t + 60);
        c.onAnswer(RP1, dl, t + 700);
        c.onAnswer(RP1, ok, t + 1900);
        rpCase("spoof: ACCEPTED replaced (then the real download)", false, 1);

        c = rpPlayer(777, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, ok, t + 3040);
        rpCase("ACCEPTED, SUCCESSFULLY_LOADED 3 s later, no DOWNLOADED", false, 1);

        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 300);
        c.onAnswer(RP1, ok, t + 300);
        rpCase("spoofer with ping 300 ms", false, 1);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 40, 600, 1800);
        rpReal(c, RP2, t, 40, 600, 1800);
        c.onAnswer(RP3, acc, t + 40);
        c.onAnswer(RP3, ok, t + 40);
        rpCase("three packs, only one fake", false, 1);

        rpPlayer(774, false);
        ResourcePackCheck.Early.hold(player, RP1, ResourcePackCheck.PUSH, t);
        ResourcePackCheck.Early.hold(player, RP1, acc, t + 50);
        ResourcePackCheck.Early.hold(player, RP1, ok, t + 50);
        c = rpPlayer(774, false);
        ResourcePackCheck.Early.replay(player, c);
        rpCase("fake in configuration, flagged on join", false, 1);

        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 30, 30, 30);
        rpCase("also fakes DOWNLOADED (B off: not caught)", false, 0);

        // ---- B on (minLoadMs 500), only to measure it ----
        rpMode = 1;
        Object[] saved = rpMinLoad(500.0, null);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 30, 30, 30);
        rpCase("B 500: also fakes DOWNLOADED, all 30 ms after the push", false, 1);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 300, 300, 300);
        rpCase("B 500: also fakes DOWNLOADED, ping 300 ms", false, 1);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 40, 45, 1120);
        rpCase("B 500: cached pack", true, 0);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 400, 405, 1500);
        rpCase("B 500: ping 400 ms", true, 0);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 1600, 1600, 1600);
        rpCase("B 500: burst 1.6 s after the push", true, 0);
        c = rpPlayer(774, false);
        c.onPush(RP1, t);
        c.onAnswer(RP1, acc, t + 40);
        c.onAnswer(RP1, dl, t + 45);
        c.onPush(RP1, t + 1095);
        c.onAnswer(RP1, ok, t + 1100);
        rpCase("B 500: sent again with SUCCESSFULLY_LOADED in flight", true, 0);
        c = rpPlayer(774, false);
        rpReal(c, RP1, t, 60, 65, 70);
        rpCase("B 500: user reload in progress (limit: B off)", true, 1);
        rpMinLoad(0.0, saved);
        rpMode = 0;

        // ---- the configuration-phase buffer ----
        ResourcePackCheck.Early.clear();
        for (int i = 0; i <= ResourcePackCheck.Early.MAX_EVENTS; i++) {
            ResourcePackCheck.Early.hold(player, RP1, i == 1 ? acc : (i == 2 ? ok : dl), t + i);
        }
        c = rpPlayer(774, false);
        ResourcePackCheck.Early.replay(player, c);
        expect2("resourcepack: beyond " + ResourcePackCheck.Early.MAX_EVENTS + " packets everything is dropped (no flag)",
                flags.isEmpty() && ResourcePackCheck.Early.size() == 0);
        for (int i = 0; i < ResourcePackCheck.Early.MAX_PLAYERS + 100; i++) {
            ResourcePackCheck.Early.hold(new UUID(299L, i), RP1, acc, t);
        }
        expect2("resourcepack: at most " + ResourcePackCheck.Early.MAX_PLAYERS + " players waiting",
                ResourcePackCheck.Early.size() == ResourcePackCheck.Early.MAX_PLAYERS);
        ResourcePackCheck.Early.hold(new UUID(299L, 99_999L), RP1, acc, t + ResourcePackCheck.Early.MAX_AGE_MS + 1);
        expect2("resourcepack: waits older than 2 minutes are dropped", ResourcePackCheck.Early.size() == 1);
        ResourcePackCheck.Early.forget(new UUID(299L, 99_999L));
        expect2("resourcepack: quit = wait forgotten", ResourcePackCheck.Early.size() == 0);
        ResourcePackCheck.Early.clear();

        int[] f = rpCount[0];
        int[] b = rpCount[1];
        System.out.println("resourcepack, factory values: " + f[0] + " honest cases, " + f[1] + " flags; " + f[2]
                + " fake cases, " + f[3] + " flagged. With B at 500 ms: " + b[0] + " honest, " + b[1] + " flags; "
                + b[2] + " fake, " + b[3] + " flagged");
    }

    /**
     * a player the anti-ESP hides stays on the viewer's locator bar only as a direction. Vanilla's angle
     * convention and rules, the step and its limits, the precision and the packets of the rounded direction, the
     * order of hide and release, and a random run of hides, shows, moves and server packets (also block and chunk
     * waypoints a server without the canSee check would send): a hidden player's block or chunk never reaches the
     * client, and once shown again the client's entry follows the server's (no player missing from the bar).
     */
    private static void locatorBar() {
        // vanilla's convention: receiver minus source, turned 90 degrees clockwise ((x, z) -> (-z, x)), atan2(z, x)
        java.util.Random rnd = new java.util.Random(230);
        double worst = 0.0;
        for (int i = 0; i < 2000; i++) {
            double sx = rnd.nextDouble() * 200 - 100;
            double sz = rnd.nextDouble() * 200 - 100;
            double rx = rnd.nextDouble() * 200 - 100;
            double rz = rnd.nextDouble() * 200 - 100;
            double vx = rx - sx;
            double vz = rz - sz;
            double turnedX = -vz;
            double turnedZ = vx;
            double vanilla = Math.atan2(turnedZ, turnedX);
            worst = Math.max(worst, Math.abs(dev.prisma.ac.esp.LocatorBarDirection.wrap(
                    dev.prisma.ac.esp.LocatorBarDirection.azimuth(sx, sz, rx, rz) - vanilla)));
        }
        expect2("locator bar: the angle as vanilla computes it (2000 random pairs, worst "
                + String.format(java.util.Locale.ROOT, "%.1e", worst) + " rad)", worst < 1.0e-6);
        float north = dev.prisma.ac.esp.LocatorBarDirection.azimuth(0, 0, 0, -10);
        float east = dev.prisma.ac.esp.LocatorBarDirection.azimuth(0, 0, 10, 0);
        float south = dev.prisma.ac.esp.LocatorBarDirection.azimuth(0, 0, 0, 10);
        float west = dev.prisma.ac.esp.LocatorBarDirection.azimuth(0, 0, -10, 0);
        expect2("locator bar: viewer north / east / south / west of the hidden player = 0 / 90 / 180 / -90 degrees",
                Math.abs(north) < 1e-6 && Math.abs(east - Math.PI / 2) < 1e-6
                        && Math.abs(Math.abs(south) - Math.PI) < 1e-6 && Math.abs(west + Math.PI / 2) < 1e-6);

        // the step from the config: cut to [0.5, 45], not a number = 5
        expect2("locator bar: step 0 -> 0.5, 100 -> 45, NaN -> 5, 7 stays 7",
                dev.prisma.ac.esp.LocatorBarDirection.step(0) == 0.5
                        && dev.prisma.ac.esp.LocatorBarDirection.step(100) == 45.0
                        && dev.prisma.ac.esp.LocatorBarDirection.step(Double.NaN) == 5.0
                        && dev.prisma.ac.esp.LocatorBarDirection.step(7) == 7.0);

        // vanilla's rules (canSee aside): the default ranges are 6e7; crouching, invisibility, a pumpkin or a head = 0
        double far = 6.0e7;
        expect2("locator bar: shown with the default ranges at 30 blocks",
                dev.prisma.ac.esp.LocatorBarDirection.shows(true, false, false, far, far, 30));
        expect2("locator bar: not shown with the gamerule off, a spectator, a rider, transmit 0, out of range",
                !dev.prisma.ac.esp.LocatorBarDirection.shows(false, false, false, far, far, 30)
                        && !dev.prisma.ac.esp.LocatorBarDirection.shows(true, true, false, far, far, 30)
                        && !dev.prisma.ac.esp.LocatorBarDirection.shows(true, false, true, far, far, 30)
                        && !dev.prisma.ac.esp.LocatorBarDirection.shows(true, false, false, 0.0, far, 30)
                        && !dev.prisma.ac.esp.LocatorBarDirection.shows(true, false, false, 20.0, far, 30)
                        && !dev.prisma.ac.esp.LocatorBarDirection.shows(true, false, false, far, 20.0, 30));

        // precision and packets: a hidden player running around the viewer at 20 blocks (5.6 blocks/s), 60 s,
        // the anti-ESP's turn every 2 ticks; then standing still; then jittering on a sector's edge
        double step = dev.prisma.ac.esp.LocatorBarDirection.DEFAULT_STEP;
        double stepRad = Math.toRadians(step);
        dev.prisma.ac.esp.LocatorBarDirection.Pair pair = new dev.prisma.ac.esp.LocatorBarDirection.Pair(new java.util.Random(230)::nextDouble);
        int packets = 0;
        double maxErr = 0.0;
        boolean centers = true;
        double omega = 5.6 / 20.0; // rad/s
        for (int tick = 0; tick <= 1200; tick += 2) {
            double a = omega * tick / 20.0;
            float trueAngle = dev.prisma.ac.esp.LocatorBarDirection.azimuth(20 * Math.cos(a), 20 * Math.sin(a), 0, 0);
            dev.prisma.ac.esp.LocatorBarDirection.Op op = pair.next(true, trueAngle, step);
            if (op != dev.prisma.ac.esp.LocatorBarDirection.Op.NONE) {
                packets++;
                double k = pair.angle() / stepRad;
                centers &= Math.abs(k - Math.rint(k)) < 1e-4 || Math.abs(Math.abs(pair.angle()) - Math.PI) < 1e-4;
            }
            maxErr = Math.max(maxErr, Math.abs(dev.prisma.ac.esp.LocatorBarDirection.wrap(trueAngle - pair.angle())));
        }
        expect2("locator bar: running around at 20 blocks, 60 s: error at most 0.95 step ("
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.toDegrees(maxErr)) + " degrees)",
                maxErr <= dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MAX * stepRad + 1e-6);
        expect2("locator bar: ... every direction sent is a sector's center", centers);
        expect2("locator bar: ... " + packets + " packets in 60 s (at most 4 per second)", packets <= 240 && packets >= 60);
        int still = 0;
        for (int tick = 0; tick < 400; tick += 2) {
            if (pair.next(true, pair.angle() + 0.001f, step) != dev.prisma.ac.esp.LocatorBarDirection.Op.NONE) {
                still++;
            }
        }
        // on the edge, +-0.2 step: a share drawn below 0.7 can let one packet through, a share above it stays
        int edge = 0;
        int edgeLate = 0;
        float base = (float) (pair.angle() + 0.5 * stepRad);
        for (int tick = 0; tick < 400; tick += 2) {
            float jitter = (float) (base + (tick % 4 == 0 ? 0.2 : -0.2) * stepRad);
            if (pair.next(true, jitter, step) != dev.prisma.ac.esp.LocatorBarDirection.Op.NONE) {
                edge++;
                if (tick >= 200) {
                    edgeLate++;
                }
            }
        }
        expect2("locator bar: standing still 0 packets (" + still + "), jittering on a sector's edge a few at first ("
                + edge + "), then none (" + edgeLate + ")", still == 0 && edge <= 4 && edgeLate == 0);

        // the moment of an update: the true direction turning slowly (0.01 degrees per turn, about 400 sectors),
        // its distance from the center sent before when the next one goes out is a share drawn anew each time
        dev.prisma.ac.esp.LocatorBarDirection.Pair slow = new dev.prisma.ac.esp.LocatorBarDirection.Pair(new java.util.Random(232)::nextDouble);
        int crossings = 0;
        double nearest = Double.MAX_VALUE;
        double farthest = 0.0;
        boolean within = true;
        int[] quarters = new int[4];
        for (int turn = 0; turn <= 200_000; turn++) {
            float trueAngle = (float) dev.prisma.ac.esp.LocatorBarDirection.wrap(Math.toRadians(turn * 0.01));
            boolean had = slow.sent();
            float before = slow.angle();
            if (slow.next(true, trueAngle, step) == dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE && had) {
                double at = Math.abs(dev.prisma.ac.esp.LocatorBarDirection.wrap(trueAngle - before)) / stepRad;
                crossings++;
                nearest = Math.min(nearest, at);
                farthest = Math.max(farthest, at);
                within &= at >= dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MIN - 0.01 && at <= dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MAX + 0.01;
                quarters[Math.max(0, Math.min(3, (int) ((at - dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MIN)
                        / (dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MAX - dev.prisma.ac.esp.LocatorBarDirection.HYSTERESIS_MIN) * 4)))]++;
            }
        }
        int fewest = java.util.Arrays.stream(quarters).min().getAsInt();
        expect2("locator bar: at an update the true direction is not always as far from the center: " + crossings
                        + " crossings, from " + String.format(java.util.Locale.ROOT, "%.2f to %.2f", nearest, farthest)
                        + " step, by quarter " + java.util.Arrays.toString(quarters),
                crossings >= 300 && within && farthest - nearest > 0.3
                        && fewest >= crossings / 8);

        // the order of hide and release
        dev.prisma.ac.esp.LocatorBarDirection.Filter filter = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        UUID viewer = new UUID(1, 230);
        UUID target = new UUID(2, 230);
        List<String> calls = new ArrayList<>();
        dev.prisma.ac.esp.LocatorBarDirection.Client order = new dev.prisma.ac.esp.LocatorBarDirection.Client() {
            @Override
            public void hideEntity() {
                calls.add("hide filter=" + filter.isHidden(viewer, target));
            }

            @Override
            public void send(dev.prisma.ac.esp.LocatorBarDirection.Op op, float angle) {
                calls.add(op + " filter=" + filter.isHidden(viewer, target));
            }
        };
        dev.prisma.ac.esp.LocatorBarDirection.Pair p2 = new dev.prisma.ac.esp.LocatorBarDirection.Pair(new java.util.Random(2)::nextDouble);
        dev.prisma.ac.esp.LocatorBarDirection.hide(filter, p2, viewer, target, order, true, 1.0f, step);
        dev.prisma.ac.esp.LocatorBarDirection.release(filter, p2, viewer, target, order, true);
        dev.prisma.ac.esp.LocatorBarDirection.hide(filter, p2, viewer, target, order, false, 1.0f, step);
        dev.prisma.ac.esp.LocatorBarDirection.release(filter, p2, viewer, target, order, false);
        expect2("locator bar: hide = filter, hidePlayer, TRACK; release = UNTRACK, then the filter lets go " + calls,
                calls.equals(List.of("hide filter=true", "TRACK filter=true", "UNTRACK filter=true",
                        "hide filter=true", "UNTRACK filter=true"))
                        && !filter.isHidden(viewer, target));

        // case B: hidden and shown again without a block change, the server's connection survived and it sends only
        // updates: the first one takes over (as a track), the player is not missing from the bar
        LocatorBarModel model = new LocatorBarModel(filter, viewer, target);
        model.server = "block"; // visible: the server tracks a block waypoint, the client has it
        model.vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK, "block");
        model.hide(true, 0.5f);
        model.show();
        model.vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE, "block"); // the surviving connection
        expect2("locator bar: shown again before any block change, the server's update takes over (client has "
                + model.client + ", server " + model.server + ")", model.client != null && model.client.equals(model.server));

        // the listener's order: first the hidden pairs (dropped), then the handover; hidden again during a handover,
        // the handover is gone and the server's block update is dropped, not turned into a track
        dev.prisma.ac.esp.LocatorBarDirection.Filter f3 = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        f3.hide(viewer, target);
        f3.release(viewer, target);
        f3.hide(viewer, target);
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict again = f3.onServer(viewer, target,
                dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE);
        f3.release(viewer, target);
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict first = f3.onServer(viewer, target,
                dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE);
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict second = f3.onServer(viewer, target,
                dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE);
        expect2("locator bar: hidden again in a handover the update is dropped (" + again + "), shown again the first "
                        + "is a track (" + first + "), then as it is (" + second + ")",
                again == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.DROP
                        && first == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.AS_TRACK
                        && second == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.PASS);
        // the handover never stays: it ends at the first server packet (track, untrack or update), a new hide, a quit,
        // a world change or a vanish (dropHandover), a reload (clear)
        boolean ends = true;
        for (dev.prisma.ac.esp.LocatorBarDirection.Op op : new dev.prisma.ac.esp.LocatorBarDirection.Op[]{
                dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK, dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK,
                dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE}) {
            f3.release(viewer, target);
            f3.onServer(viewer, target, op);
            ends &= !f3.inHandover(viewer, target);
        }
        f3.release(viewer, target);
        f3.hide(viewer, target);
        ends &= !f3.inHandover(viewer, target);
        f3.release(viewer, target);
        f3.forget(target);
        ends &= !f3.inHandover(viewer, target);
        f3.release(viewer, target);
        f3.clear();
        ends &= !f3.inHandover(viewer, target) && !f3.anyHandover();
        List<String> sent = new ArrayList<>();
        dev.prisma.ac.esp.LocatorBarDirection.Client record = new dev.prisma.ac.esp.LocatorBarDirection.Client() {
            @Override
            public void hideEntity() {
            }

            @Override
            public void send(dev.prisma.ac.esp.LocatorBarDirection.Op op, float angle) {
                sent.add(op.name());
            }
        };
        dev.prisma.ac.esp.LocatorBarDirection.Pair p3 = new dev.prisma.ac.esp.LocatorBarDirection.Pair(new java.util.Random(3)::nextDouble);
        dev.prisma.ac.esp.LocatorBarDirection.hide(f3, p3, viewer, target, record, true, 0.3f, step);
        dev.prisma.ac.esp.LocatorBarDirection.release(f3, p3, viewer, target, record, false);
        dev.prisma.ac.esp.LocatorBarDirection.dropHandover(f3, p3, viewer, target, record); // world change, vanish
        dev.prisma.ac.esp.LocatorBarDirection.dropHandover(f3, p3, viewer, target, record); // nothing left
        ends &= !f3.inHandover(viewer, target) && !p3.handover();
        dev.prisma.ac.esp.LocatorBarDirection.hide(f3, p3, viewer, target, record, true, 0.3f, step);
        dev.prisma.ac.esp.LocatorBarDirection.release(f3, p3, viewer, target, record, false);
        f3.onServer(viewer, target, dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK); // the server took over
        dev.prisma.ac.esp.LocatorBarDirection.checkHandover(f3, p3, viewer, target, record, false);
        dev.prisma.ac.esp.LocatorBarDirection.hide(f3, p3, viewer, target, record, true, 0.3f, step);
        dev.prisma.ac.esp.LocatorBarDirection.release(f3, p3, viewer, target, record, false);
        dev.prisma.ac.esp.LocatorBarDirection.checkHandover(f3, p3, viewer, target, record, true); // nobody moves
        dev.prisma.ac.esp.LocatorBarDirection.checkHandover(f3, p3, viewer, target, record, false); // crouches
        expect2("locator bar: the handover ends at every event; our direction removed only while still there "
                + sent, ends && sent.equals(List.of("TRACK", "UNTRACK", "TRACK", "TRACK", "UNTRACK"))
                && !p3.handover() && !f3.inHandover(viewer, target));

        // the update turned into a track is the same packet: same id, icon, kind and data, only the operation changes
        if (com.github.retrooper.packetevents.PacketEvents.getAPI() == null) {
            PeStub.install();
        }
        com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon icon =
                new com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon(
                        com.github.retrooper.packetevents.protocol.world.waypoint.WaypointIcon.ICON_STYLE_BOWTIE,
                        new com.github.retrooper.packetevents.protocol.color.Color(255, 0, 0));
        com.github.retrooper.packetevents.protocol.world.waypoint.Vec3iWaypointInfo block =
                new com.github.retrooper.packetevents.protocol.world.waypoint.Vec3iWaypointInfo(
                        new com.github.retrooper.packetevents.util.Vector3i(10, 64, -20));
        com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint point =
                new com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint(
                        com.github.retrooper.packetevents.util.Either.<UUID, String>createLeft(target), icon, block);
        com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint w =
                new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint(
                        com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.UPDATE,
                        point);
        dev.prisma.ac.esp.LocatorBarDirection.Filter f4 = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        f4.hide(viewer, target);
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict dropped = dev.prisma.ac.esp.EspPacketListener.waypoint(
                w, viewer, f4);
        boolean droppedSame = w.getOperation()
                == com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.UPDATE;
        f4.release(viewer, target);
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict turned = dev.prisma.ac.esp.EspPacketListener.waypoint(
                w, viewer, f4);
        com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint out = w.getWaypoint();
        boolean same = out == point && out.getIdentifier().getLeft().equals(target) && out.getIcon() == icon
                && out.getInfo() == block && block.getPosition().getX() == 10 && block.getPosition().getY() == 64
                && block.getPosition().getZ() == -20;
        expect2("locator bar: listener, a hidden pair's block update dropped (" + dropped + "), shown again it goes out "
                        + "as a track (" + turned + ", " + w.getOperation() + ") with the same id, icon, kind and data",
                dropped == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.DROP && droppedSame
                        && turned == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.AS_TRACK
                        && w.getOperation()
                        == com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint.Operation.TRACK
                        && same && f4.icon(target) == icon);

        // a random run: hides, turns, shows, drops, moves, quits, and block/chunk waypoints from a server without
        // the canSee check while hidden
        LocatorBarModel run = new LocatorBarModel(new dev.prisma.ac.esp.LocatorBarDirection.Filter(), viewer, target);
        java.util.Random r = new java.util.Random(2301);
        for (int i = 0; i < 50000; i++) {
            int e = r.nextInt(10);
            if (e == 0 && !run.hidden) {
                run.hide(r.nextInt(4) != 0, (float) (r.nextDouble() * 6.28 - 3.14));
            } else if (e == 1 && run.hidden) {
                run.turn(r.nextInt(4) != 0, (float) (r.nextDouble() * 6.28 - 3.14));
            } else if (e == 2 && run.hidden) {
                run.show();
            } else if (e == 3 && run.hidden) {
                run.drop();
            } else if (e <= 6) {
                run.serverMove();
            } else if (e == 7 && run.hidden) {
                run.rogue(r.nextBoolean() ? "block" : "chunk", r.nextBoolean());
            } else if (e == 8 && r.nextInt(50) == 0) {
                run.quit();
            } else if (e == 9 && !run.hidden) {
                if (r.nextBoolean()) {
                    run.leave(); // world change or vanish while in a handover
                } else {
                    run.crouch();
                }
            }
        }
        expect2("locator bar: random run, a hidden player's block or chunk reached the client " + run.leaks
                + " times (" + run.dropped + " server packets dropped)", run.leaks == 0 && run.dropped > 0);
        expect2("locator bar: ... shown again, the client out of step with the server " + run.desync + " times ("
                + run.synced + " checks)", run.desync == 0 && run.synced > 0);
        expect2("locator bar: ... order broken " + run.disorder + " times", run.disorder == 0);
    }

    /**
     * one viewer and one player on the locator bar. The server as Paper behaves (canSee: while hidden its
     * connection breaks at the next move with an UNTRACK, no new one), the client as vanilla's (TRACK puts, UPDATE
     * changes only an entry of the same kind, UNTRACK removes), the plugin through LocatorBarDirection.
     */
    private static final class LocatorBarModel implements dev.prisma.ac.esp.LocatorBarDirection.Client {
        final dev.prisma.ac.esp.LocatorBarDirection.Filter filter;
        final UUID viewer;
        final UUID target;
        final java.util.Random shares = new java.util.Random(11);
        dev.prisma.ac.esp.LocatorBarDirection.Pair pair = new dev.prisma.ac.esp.LocatorBarDirection.Pair(shares::nextDouble);
        final java.util.Random kinds = new java.util.Random(7);
        boolean hidden;
        /** the kind of the server's connection (block, chunk, direction) or null */
        String server;
        /** the kind of the client's entry, or null */
        String client;
        /** a vanilla packet has reached the client since the last show: from then on it must follow the server */
        boolean following = true;
        int leaks;
        int dropped;
        int desync;
        int synced;
        int disorder;

        LocatorBarModel(dev.prisma.ac.esp.LocatorBarDirection.Filter filter, UUID viewer, UUID target) {
            this.filter = filter;
            this.viewer = viewer;
            this.target = target;
        }

        void hide(boolean shows, float angle) {
            dev.prisma.ac.esp.LocatorBarDirection.hide(filter, pair, viewer, target, this, shows, angle, 5.0);
        }

        void turn(boolean shows, float angle) {
            send(pair.next(shows, angle, 5.0), pair.angle());
        }

        void show() {
            dev.prisma.ac.esp.LocatorBarDirection.release(filter, pair, viewer, target, this, false);
            hidden = false;
            following = false;
        }

        /** The player left the world while hidden: our direction removed, the server's connection (if any) too. */
        void drop() {
            dev.prisma.ac.esp.LocatorBarDirection.release(filter, pair, viewer, target, this, true);
            hidden = false;
            following = false;
            if (server != null) {
                server = null;
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK, null);
            }
        }

        /** Shown again, then the player changes world or goes into vanish: the server's connection ends too. */
        void leave() {
            dev.prisma.ac.esp.LocatorBarDirection.dropHandover(filter, pair, viewer, target, this);
            if (server != null) {
                server = null;
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK, null);
            }
        }

        /** Shown again, the player crouches: vanilla removes the waypoint, and our direction if it is still there. */
        void crouch() {
            dev.prisma.ac.esp.LocatorBarDirection.checkHandover(filter, pair, viewer, target, this, false);
            if (server != null) {
                server = null;
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK, null);
            }
        }

        void quit() {
            filter.forget(target);
            pair = new dev.prisma.ac.esp.LocatorBarDirection.Pair(shares::nextDouble);
            hidden = false;
            server = null;
            client = null;
            following = true;
        }

        /** A block change of either player: Paper's ServerWaypointManager. */
        void serverMove() {
            if (hidden) {
                if (server != null) {
                    server = null; // canSee false: the connection breaks, the removal goes out
                    vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK, null);
                }
                return;
            }
            if (server == null) {
                server = new String[]{"block", "chunk", "direction"}[kinds.nextInt(3)];
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK, server);
            } else if (kinds.nextInt(5) == 0) {
                server = null;
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK, null);
            } else {
                vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE, server);
            }
        }

        /** A server without the canSee check sends the hidden player's block or chunk. */
        void rogue(String kind, boolean track) {
            vanilla(track ? dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK : dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE,
                    kind);
        }

        private void vanilla(dev.prisma.ac.esp.LocatorBarDirection.Op op, String kind) {
            dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict v = filter.onServer(viewer, target, op);
            if (v == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.DROP) {
                dropped++;
                return;
            }
            if (v == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.AS_TRACK) {
                op = dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK;
            }
            if (hidden && ("block".equals(kind) || "chunk".equals(kind))) {
                leaks++;
            }
            apply(op, kind);
            if (!hidden) {
                following = true;
            }
            if (!hidden && following) {
                synced++;
                if (!java.util.Objects.equals(client, server)) {
                    desync++;
                }
            }
        }

        private void apply(dev.prisma.ac.esp.LocatorBarDirection.Op op, String kind) {
            switch (op) {
                case TRACK:
                    client = kind;
                    break;
                case UPDATE:
                    // vanilla's client: an update for a missing entry or of another kind changes nothing
                    break;
                case UNTRACK:
                    client = null;
                    break;
                default:
                    break;
            }
        }

        @Override
        public void hideEntity() {
            if (!filter.isHidden(viewer, target)) {
                disorder++;
            }
            hidden = true;
        }

        @Override
        public void send(dev.prisma.ac.esp.LocatorBarDirection.Op op, float angle) {
            if (op == dev.prisma.ac.esp.LocatorBarDirection.Op.NONE) {
                return;
            }
            if (op != dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK && !hidden) {
                disorder++; // our direction only for a hidden player
            }
            apply(op, op == dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK ? null : "ours");
        }
    }

    /**
     * the locator bar on Fabric. The decision the ServerWaypointManager mixin makes (which source is left
     * out, for which receiver), the net on the way out (Filter.onServer with the vanish), and the order of hide, show
     * and vanish, on a model of the Fabric server.
     */
    private static void locatorBarFabric() {
        dev.prisma.ac.esp.LocatorBarDirection.Op track = dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK;
        dev.prisma.ac.esp.LocatorBarDirection.Op untrack = dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK;
        dev.prisma.ac.esp.LocatorBarDirection.Op[] ops = {track, dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE, untrack};
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict pass = dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.PASS;
        dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict drop = dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.DROP;

        // the decision: left out when the source is in vanish for the receiver (V) or hidden from them (H), asked for
        // (receiver, source) and never the reverse
        FabricBarModel table = FabricBarModel.started(3, 1);
        boolean decided = true;
        StringBuilder rows = new StringBuilder();
        for (int v = 0; v < 2; v++) {
            for (int h = 0; h < 2; h++) {
                table.vanished.clear();
                if (v == 1) {
                    table.vanished.add(1);
                }
                table.hidden[0][1] = h == 1;
                boolean out = table.ignores(0, 1);
                decided &= out == (v == 1 || h == 1) && !table.ignores(1, 0);
                rows.append(v == 1 ? 'V' : '-').append(h == 1 ? 'H' : '-').append(out ? "=out " : "=in ");
            }
        }
        table.hidden[0][1] = false;
        table.seers.add(0);
        decided &= !table.ignores(0, 1) && table.ignores(2, 1); // vanished: a staffer with see keeps the dot
        expect2("locator bar, Fabric: the mixin's decision " + rows.toString().trim()
                + "; the reverse pair never, a staffer with see keeps the dot", decided);

        // the net on the way out: of a vanished player only a removal, of a hidden one nothing, the reverse untouched
        dev.prisma.ac.esp.LocatorBarDirection.Filter net = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        UUID a = new UUID(1, 232);
        UUID b = new UUID(2, 232);
        boolean nets = true;
        for (dev.prisma.ac.esp.LocatorBarDirection.Op op : ops) {
            nets &= net.onServer(a, b, op, true) == (op == untrack ? pass : drop);
            nets &= net.onServer(a, b, op, false) == pass;
        }
        net.hide(a, b);
        for (dev.prisma.ac.esp.LocatorBarDirection.Op op : ops) {
            nets &= net.onServer(a, b, op, true) == (op == untrack ? pass : drop);
            nets &= net.onServer(a, b, op, false) == drop;
            nets &= net.onServer(b, a, op, false) == pass;
        }
        expect2("locator bar, Fabric: the net, vanished = only the removal, hidden = nothing, the reverse passes", nets);

        // both directions (A does not see B, B sees A, and the reverse): hidden by the anti-ESP, then in vanish
        String[] names = {"A", "B"};
        StringBuilder ways = new StringBuilder();
        boolean directions = true;
        for (int way = 0; way < 4; way++) {
            boolean vanish = way >= 2;
            int looking = way % 2;
            int shown = 1 - looking;
            FabricBarModel m = FabricBarModel.started(3, 232 + way); // player 2: a staffer with see
            m.seers.add(2);
            if (vanish) {
                m.vanish(shown);
            } else {
                m.hide(looking, shown, 0.7f);
            }
            for (int i = 0; i < 30; i++) {
                m.move(i % 3);
                m.turn(looking);
            }
            boolean ok = (vanish ? m.client[looking][shown] == null
                    : FabricBarModel.OURS.equals(m.client[looking][shown]))
                    && m.server[looking][shown] == null
                    && m.client[shown][looking] != null && m.client[shown][looking].equals(m.server[shown][looking])
                    && m.client[2][shown] != null && m.client[2][shown].equals(m.server[2][shown])
                    && m.ignores(looking, shown) && !m.ignores(shown, looking) && !m.ignores(2, shown)
                    && m.leaks == 0 && m.vanishedDots == 0;
            if (vanish) {
                m.unvanish(shown);
            } else {
                m.show(looking, shown);
            }
            ok &= m.client[looking][shown] != null && m.client[looking][shown].equals(m.server[looking][shown]);
            directions &= ok;
            ways.append(names[shown]).append(vanish ? " vanished for " : " hidden from ").append(names[looking])
                    .append(ok ? "" : " WRONG").append(", ");
        }
        expect2("locator bar, Fabric: " + ways + "each way: the one looking has only the direction (hidden) or "
                + "nothing (vanish), the other and a staffer with see keep the dot, shown again the dot is back",
                directions);

        // show: the server decides within the call; if it sends nothing our direction leaves in that same call
        List<String> sent = new ArrayList<>();
        dev.prisma.ac.esp.LocatorBarDirection.Filter f = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        dev.prisma.ac.esp.LocatorBarDirection.Client record = new dev.prisma.ac.esp.LocatorBarDirection.Client() {
            @Override
            public void hideEntity() {
            }

            @Override
            public void send(dev.prisma.ac.esp.LocatorBarDirection.Op op, float angle) {
                sent.add(op.name());
            }
        };
        dev.prisma.ac.esp.LocatorBarDirection.Pair pair =
                new dev.prisma.ac.esp.LocatorBarDirection.Pair(new java.util.Random(232)::nextDouble);
        dev.prisma.ac.esp.LocatorBarDirection.hide(f, pair, a, b, record, true, 0.4f, 5.0);
        sent.clear();
        dev.prisma.ac.esp.LocatorBarDirection.showNow(f, pair, a, b, record, () -> sent.add("server: nothing"));
        List<String> silent = new ArrayList<>(sent);
        boolean closed = !f.inHandover(a, b) && !pair.handover() && !f.isHidden(a, b);
        dev.prisma.ac.esp.LocatorBarDirection.hide(f, pair, a, b, record, true, 0.4f, 5.0);
        sent.clear();
        dev.prisma.ac.esp.LocatorBarDirection.showNow(f, pair, a, b, record,
                () -> sent.add("server: TRACK " + f.onServer(a, b, track, false)));
        List<String> answered = new ArrayList<>(sent);
        closed &= !f.inHandover(a, b) && !pair.handover() && !f.anyHandover();
        expect2("locator bar, Fabric: shown again, the server sends nothing " + silent + ", it sends its dot "
                        + answered, silent.equals(List.of("server: nothing", "UNTRACK"))
                        && answered.equals(List.of("server: TRACK PASS")) && closed);

        // the same on the model: crouching or a carved pumpkin (transmit range 0), the gamerule off, visible
        StringBuilder shows = new StringBuilder();
        boolean sameCall = true;
        String[] reasons = {"crouching", "gamerule off", "visible"};
        for (int reason = 0; reason < 3; reason++) {
            FabricBarModel m = FabricBarModel.started(2, 2320 + reason);
            m.hide(0, 1, 1.1f);
            boolean had = FabricBarModel.OURS.equals(m.client[0][1]);
            if (reason == 0) {
                m.crouch(1, true);
            } else if (reason == 1) {
                m.gamerule(false);
            }
            m.log.clear();
            m.show(0, 1); // no turn of the anti-ESP in between
            String expected = reason == 2 ? "TRACK " + m.server[0][1] : "UNTRACK " + FabricBarModel.OURS;
            boolean ok = had && m.log.equals(List.of(expected))
                    && java.util.Objects.equals(m.client[0][1], m.server[0][1]) && !m.filter.anyHandover();
            sameCall &= ok;
            shows.append(reasons[reason]).append(' ').append(m.log).append(ok ? "" : " WRONG").append(", ");
        }
        expect2("locator bar, Fabric: shown again, within the call: " + shows + "no handover left open", sameCall);

        // a random run: three players, two worlds, every event the plugin and the server have
        FabricBarModel run = FabricBarModel.started(3, 2321);
        java.util.Random r = new java.util.Random(2322);
        int shownAgain = 0;
        for (int i = 0; i < 60000; i++) {
            int e = r.nextInt(20);
            int x = r.nextInt(3);
            int y = (x + 1 + r.nextInt(2)) % 3;
            if (e < 3) {
                run.hide(x, y, (float) (r.nextDouble() * 6.28 - 3.14));
            } else if (e < 5) {
                if (run.hidden[x][y]) {
                    shownAgain++;
                }
                run.show(x, y);
            } else if (e < 9) {
                run.turn(x);
            } else if (e < 13) {
                run.move(x);
            } else if (e == 13) {
                run.crouch(x, !run.crouch[x]);
            } else if (e == 14) {
                if (run.vanished.contains(x)) {
                    run.unvanish(x);
                } else {
                    run.vanish(x);
                }
            } else if (e == 15) {
                run.seer(x, !run.seers.contains(x));
            } else if (e == 16 && r.nextInt(5) == 0) {
                run.gamerule(!run.gamerule);
            } else if (e == 17 && r.nextInt(3) == 0) {
                if (run.online[x]) {
                    run.quit(x);
                } else {
                    run.join(x);
                }
            } else if (e == 18 && r.nextInt(3) == 0) {
                run.changeWorld(x);
            }
            run.check();
        }
        expect2("locator bar, Fabric: random run, a hidden or vanished player's dot reached the client " + run.leaks
                + " times (" + run.dropped + " server packets dropped)", run.leaks == 0 && run.dropped > 0);
        expect2("locator bar, Fabric: ... a vanished player on a bar without see " + run.vanishedDots + " times",
                run.vanishedDots == 0);
        expect2("locator bar, Fabric: ... visible, the client out of step with the server " + run.desync + " times ("
                + run.checks + " checks, " + shownAgain + " shown again, " + run.sameCallUntrack
                + " directions removed in the call)", run.desync == 0 && run.checks > 0 && run.sameCallUntrack > 0);
        expect2("locator bar, Fabric: ... hidden, the direction on the bar exactly when vanilla shows the player, "
                + "wrong " + run.turnWrong + " times (" + run.turnChecks + " turns)", run.turnWrong == 0
                && run.turnChecks > 0);
        expect2("locator bar, Fabric: ... a connection kept for a pair left out " + run.kept + ", updates turned into "
                + "tracks " + run.asTrack + ", handovers left open " + run.openHandover + ", order broken "
                + run.disorder, run.kept == 0 && run.asTrack == 0 && run.openHandover == 0 && run.disorder == 0);
    }

    /**
     * players on a Fabric server and their locator bars. The server as vanilla's ServerWaypointManager with
     * the mixin (connections made in createConnection, kept, remade or closed in updateConnection, the decision
     * through LocatorBarDirection.ignores), the net as FabricWaypoints.outgoing, the plugin as FabricVisibility and
     * FabricVanish, the clients as vanilla's (TRACK puts, UPDATE changes nothing here, UNTRACK removes). Arrays are
     * [receiver][source]: what the receiver's locator bar has of the source.
     */
    private static final class FabricBarModel {
        static final String OURS = "ours";
        static final dev.prisma.ac.esp.LocatorBarDirection.Op TRACK = dev.prisma.ac.esp.LocatorBarDirection.Op.TRACK;
        static final dev.prisma.ac.esp.LocatorBarDirection.Op UPDATE = dev.prisma.ac.esp.LocatorBarDirection.Op.UPDATE;
        static final dev.prisma.ac.esp.LocatorBarDirection.Op UNTRACK = dev.prisma.ac.esp.LocatorBarDirection.Op.UNTRACK;
        static final double STEP = 5.0;

        final int n;
        final UUID[] ids;
        final boolean[] online;
        final int[] world;
        final boolean[] crouch;
        boolean gamerule = true;
        final java.util.Set<Integer> vanished = new java.util.HashSet<>();
        final java.util.Set<Integer> seers = new java.util.HashSet<>();
        /** the anti-ESP hides the source from the receiver (FabricVisibility's track) */
        final boolean[][] hidden;
        /** the server's connection: its kind, or null */
        final String[][] server;
        /** the receiver's locator bar: a vanilla kind, ours, or null */
        final String[][] client;
        final dev.prisma.ac.esp.LocatorBarDirection.Pair[][] pairs;
        final dev.prisma.ac.esp.LocatorBarDirection.Filter filter = new dev.prisma.ac.esp.LocatorBarDirection.Filter();
        final java.util.Random kinds;
        final java.util.Random shares;
        final java.util.Random angles;
        final List<String> log = new ArrayList<>();
        int leaks;
        int vanishedDots;
        int dropped;
        int asTrack;
        int disorder;
        int desync;
        int checks;
        int kept;
        int openHandover;
        int turnWrong;
        int turnChecks;
        int sameCallUntrack;

        /** What the mixin asks, for (receiver, source): the vanished set and the receiver's tracks. */
        final dev.prisma.ac.esp.LocatorBarDirection.Sight<Integer, Integer> sight =
                new dev.prisma.ac.esp.LocatorBarDirection.Sight<>() {
                    @Override
                    public boolean vanished(Integer receiver, Integer source) {
                        return vanishedFor(receiver, source);
                    }

                    @Override
                    public boolean hidden(Integer receiver, Integer source) {
                        return hidden[receiver][source];
                    }
                };

        FabricBarModel(int n, long seed) {
            this.n = n;
            ids = new UUID[n];
            for (int i = 0; i < n; i++) {
                ids[i] = new UUID(100 + i, 232);
            }
            online = new boolean[n];
            world = new int[n];
            crouch = new boolean[n];
            hidden = new boolean[n][n];
            server = new String[n][n];
            client = new String[n][n];
            pairs = new dev.prisma.ac.esp.LocatorBarDirection.Pair[n][n];
            kinds = new java.util.Random(seed);
            shares = new java.util.Random(seed + 1);
            angles = new java.util.Random(seed + 2);
        }

        /** n players in one world, all online: every dot on every bar. */
        static FabricBarModel started(int n, long seed) {
            FabricBarModel m = new FabricBarModel(n, seed);
            for (int i = 0; i < n; i++) {
                m.join(i);
            }
            return m;
        }

        boolean vanishedFor(int receiver, int source) {
            return receiver != source && vanished.contains(source) && !seers.contains(receiver);
        }

        boolean together(int receiver, int source) {
            return receiver != source && online[receiver] && online[source] && world[receiver] == world[source];
        }

        boolean transmitting(int source) {
            return online[source] && !crouch[source];
        }

        /** The ServerWaypointManager mixin's question. */
        boolean ignores(int receiver, int source) {
            return dev.prisma.ac.esp.LocatorBarDirection.ignores(receiver, source, sight);
        }

        /** FabricVisibility.waypointShows: vanilla's rules, and no vanish. */
        boolean waypointShows(int receiver, int source) {
            return !vanishedFor(receiver, source) && together(receiver, source) && gamerule && transmitting(source);
        }

        /** makeWaypointConnectionWith through the mixin: the kind of connection, or null. */
        private String make(int receiver, int source) {
            if (ignores(receiver, source) || !together(receiver, source) || !transmitting(source)) {
                return null;
            }
            return new String[]{"block", "chunk", "azimuth"}[kinds.nextInt(3)];
        }

        void createConnection(int receiver, int source) {
            if (receiver == source || !gamerule) {
                return;
            }
            String kind = make(receiver, source);
            if (kind != null) {
                server[receiver][source] = kind;
                net(receiver, source, TRACK, kind);
            } else {
                close(receiver, source);
            }
        }

        /** updateConnection: the mixin's isBroken first, then vanilla's (the kind changes now and then). */
        void updateConnection(int receiver, int source) {
            if (receiver == source || !gamerule) {
                return;
            }
            if (!ignores(receiver, source) && kinds.nextInt(5) != 0) {
                net(receiver, source, UPDATE, server[receiver][source]);
                return;
            }
            String kind = make(receiver, source);
            server[receiver][source] = kind;
            net(receiver, source, kind != null ? TRACK : UNTRACK, kind);
        }

        private void close(int receiver, int source) {
            if (server[receiver][source] != null) {
                server[receiver][source] = null;
                net(receiver, source, UNTRACK, null);
            }
        }

        /** updatePlayer: the receiver's connections checked, the missing ones made. */
        void updatePlayer(int receiver) {
            for (int s = 0; s < n; s++) {
                if (together(receiver, s) && transmitting(s)) {
                    if (server[receiver][s] != null) {
                        updateConnection(receiver, s);
                    } else {
                        createConnection(receiver, s);
                    }
                }
            }
        }

        /** updateWaypoint: the source's connections checked, the missing ones made (FabricWaypoints.decideAll). */
        void updateWaypoint(int source) {
            if (!transmitting(source)) {
                return;
            }
            for (int r = 0; r < n; r++) {
                if (together(r, source)) {
                    if (server[r][source] != null) {
                        updateConnection(r, source);
                    } else {
                        createConnection(r, source);
                    }
                }
            }
        }

        /** FabricWaypoints.decide: the server's decision for the pair now, if the source is a transmitter. */
        void decide(int receiver, int source) {
            if (together(receiver, source) && transmitting(source)) {
                createConnection(receiver, source);
            }
        }

        /** A block change: the server checks the player's connections both ways. */
        void move(int p) {
            if (online[p]) {
                updatePlayer(p);
                updateWaypoint(p);
            }
        }

        /** Crouching or a carved pumpkin: transmit range 0, the server stops tracking the player as a waypoint. */
        void crouch(int p, boolean on) {
            if (!online[p] || crouch[p] == on) {
                return;
            }
            crouch[p] = on;
            for (int r = 0; r < n; r++) {
                if (on) {
                    close(r, p);
                } else if (together(r, p)) {
                    createConnection(r, p);
                }
            }
        }

        void gamerule(boolean on) {
            gamerule = on;
            for (int x = 0; x < n; x++) {
                if (on) {
                    if (online[x]) {
                        updatePlayer(x);
                    }
                } else {
                    for (int s = 0; s < n; s++) {
                        close(x, s);
                    }
                }
            }
        }

        /** The server's packet through the net (FabricWaypoints.outgoing), then the client. */
        private void net(int receiver, int source, dev.prisma.ac.esp.LocatorBarDirection.Op op, String kind) {
            dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict v = filter.onServer(ids[receiver], ids[source], op,
                    vanishedFor(receiver, source));
            if (v == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.DROP) {
                dropped++;
                return;
            }
            if (v == dev.prisma.ac.esp.LocatorBarDirection.Filter.Verdict.AS_TRACK) {
                asTrack++;
                op = TRACK;
            }
            if (op != UNTRACK && (hidden[receiver][source] || vanishedFor(receiver, source))) {
                leaks++;
            }
            log.add(op + " " + kind);
            apply(receiver, source, op, kind);
        }

        /** Our packet (FabricWaypoints.send): the net lets it through as it is. */
        private void ours(int receiver, int source, dev.prisma.ac.esp.LocatorBarDirection.Op op) {
            if (op == dev.prisma.ac.esp.LocatorBarDirection.Op.NONE) {
                return;
            }
            if (op != UNTRACK) {
                if (vanishedFor(receiver, source)) {
                    vanishedDots++;
                }
                if (!hidden[receiver][source]) {
                    disorder++;
                }
            }
            log.add(op + " " + OURS);
            apply(receiver, source, op, op == UNTRACK ? null : OURS);
        }

        private void apply(int receiver, int source, dev.prisma.ac.esp.LocatorBarDirection.Op op, String kind) {
            if (!online[receiver]) {
                return;
            }
            if (op == TRACK) {
                client[receiver][source] = kind;
            } else if (op == UNTRACK) {
                client[receiver][source] = null;
            }
        }

        /** FabricVisibility.client: the tracker and the server's connection, our packet. */
        private dev.prisma.ac.esp.LocatorBarDirection.Client side(int receiver, int source) {
            return new dev.prisma.ac.esp.LocatorBarDirection.Client() {
                @Override
                public void hideEntity() {
                    if (!filter.isHidden(ids[receiver], ids[source])) {
                        disorder++;
                    }
                    decide(receiver, source);
                }

                @Override
                public void send(dev.prisma.ac.esp.LocatorBarDirection.Op op, float angle) {
                    ours(receiver, source, op);
                }
            };
        }

        /** FabricVisibility.hide: the anti-ESP hides the source from the receiver. */
        void hide(int receiver, int source, float angle) {
            if (hidden[receiver][source] || !together(receiver, source)) {
                return;
            }
            hidden[receiver][source] = true;
            if (pairs[receiver][source] == null) {
                pairs[receiver][source] = new dev.prisma.ac.esp.LocatorBarDirection.Pair(shares::nextDouble);
            }
            dev.prisma.ac.esp.LocatorBarDirection.hide(filter, pairs[receiver][source], ids[receiver], ids[source],
                    side(receiver, source), waypointShows(receiver, source), angle, STEP);
        }

        /** FabricVisibility.show. */
        void show(int receiver, int source) {
            if (!hidden[receiver][source]) {
                return;
            }
            hidden[receiver][source] = false;
            dev.prisma.ac.esp.LocatorBarDirection.Pair pair = pairs[receiver][source];
            if (pair != null) {
                if (!together(receiver, source) || vanishedFor(receiver, source)) {
                    dev.prisma.ac.esp.LocatorBarDirection.release(filter, pair, ids[receiver], ids[source],
                            side(receiver, source), true);
                } else {
                    boolean had = pair.sent();
                    int before = log.size();
                    dev.prisma.ac.esp.LocatorBarDirection.showNow(filter, pair, ids[receiver], ids[source],
                            side(receiver, source), () -> decide(receiver, source));
                    if (had && log.subList(before, log.size()).contains("UNTRACK " + OURS)) {
                        sameCallUntrack++;
                    }
                    return;
                }
            }
            if (online[source]) {
                decide(receiver, source);
            }
        }

        /** FabricVisibility.updateWaypoints: the receiver's turn, then what its bar must have. */
        void turn(int receiver) {
            if (!online[receiver]) {
                return;
            }
            for (int s = 0; s < n; s++) {
                if (hidden[receiver][s] && pairs[receiver][s] != null) {
                    float angle = (float) (angles.nextDouble() * 6.28 - 3.14);
                    ours(receiver, s, pairs[receiver][s].next(waypointShows(receiver, s), angle, STEP));
                    turnChecks++;
                    if (OURS.equals(client[receiver][s]) != waypointShows(receiver, s)) {
                        turnWrong++;
                    }
                }
            }
        }

        /** FabricVanish.vanish: out of every bar without see, the server's connections closed. */
        void vanish(int source) {
            if (!online[source] || !vanished.add(source)) {
                return;
            }
            applyVanish(source);
        }

        private void applyVanish(int source) {
            for (int r = 0; r < n; r++) {
                if (r != source && online[r] && !seers.contains(r)) {
                    vanishedHook(r, source);
                }
            }
            updateWaypoint(source);
        }

        /** FabricVisibility.vanished: the anti-ESP's direction leaves too. */
        private void vanishedHook(int receiver, int source) {
            if (hidden[receiver][source] && pairs[receiver][source] != null) {
                ours(receiver, source, pairs[receiver][source].release(true));
            }
        }

        void unvanish(int source) {
            if (!online[source] || !vanished.remove(source)) {
                return;
            }
            updateWaypoint(source);
        }

        /** FabricVanish.refreshSeers: the receiver gains or loses prisma.vanish.see. */
        void seer(int receiver, boolean see) {
            if (!online[receiver] || (see ? !seers.add(receiver) : !seers.remove(receiver))) {
                return;
            }
            for (int s = 0; s < n; s++) {
                if (s == receiver || !online[s] || !vanished.contains(s)) {
                    continue;
                }
                if (!see) {
                    vanishedHook(receiver, s);
                }
                decide(receiver, s);
            }
        }

        /** FabricVisibility.onQuit (our directions of the player leave) and forget, then vanilla's removal. */
        void quit(int p) {
            if (!online[p]) {
                return;
            }
            for (int r = 0; r < n; r++) {
                if (r != p && hidden[r][p]) {
                    hidden[r][p] = false;
                    if (pairs[r][p] != null) {
                        dev.prisma.ac.esp.LocatorBarDirection.release(filter, pairs[r][p], ids[r], ids[p], side(r, p),
                                true);
                    }
                }
            }
            filter.forget(ids[p]);
            for (int x = 0; x < n; x++) {
                hidden[p][x] = false;
                pairs[p][x] = null;
                pairs[x][p] = null; // a new entity at the next join, a new track
                close(x, p);
                server[p][x] = null;
                client[p][x] = null;
            }
            online[p] = false;
            crouch[p] = false;
        }

        /** Vanilla's join (connections both ways), then FabricVanish's (a vanished staffer hidden again). */
        void join(int p) {
            if (online[p]) {
                return;
            }
            online[p] = true;
            updatePlayer(p);
            updateWaypoint(p);
            if (vanished.contains(p)) {
                applyVanish(p);
            }
        }

        /** Vanilla's world change (out of the old world's manager, into the new one's), then onWorldChange. */
        void changeWorld(int p) {
            if (!online[p]) {
                return;
            }
            for (int x = 0; x < n; x++) {
                close(x, p);
                close(p, x);
            }
            world[p] = 1 - world[p];
            updatePlayer(p);
            updateWaypoint(p);
            for (int r = 0; r < n; r++) {
                if (r != p && hidden[r][p]) {
                    show(r, p);
                }
            }
            for (int s = 0; s < n; s++) {
                if (s != p && hidden[p][s]) {
                    show(p, s);
                }
            }
        }

        /** After every event: what each bar must have. */
        void check() {
            if (filter.anyHandover()) {
                openHandover++;
            }
            for (int r = 0; r < n; r++) {
                for (int s = 0; s < n; s++) {
                    if (r == s || !online[r] || !online[s]) {
                        continue;
                    }
                    if (ignores(r, s) && server[r][s] != null) {
                        kept++;
                    }
                    if (vanishedFor(r, s)) {
                        if (client[r][s] != null) {
                            vanishedDots++;
                        }
                    } else if (hidden[r][s]) {
                        if (client[r][s] != null && !OURS.equals(client[r][s])) {
                            leaks++;
                        }
                    } else {
                        checks++;
                        if (!java.util.Objects.equals(client[r][s], server[r][s])) {
                            desync++;
                        }
                    }
                }
            }
        }
    }
}
