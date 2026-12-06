package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

/**
 * Bench of the checks against LiquidBounce 0.40 that are not in the
 * killaura bench ({@code bancoAura}, LB_* profiles):
 * <ul>
 *   <li><b>multirotation</b>: targeted tests. Vanilla (one rotation per tick,
 *       duplicate of the in-air item use with the same rotation, teleport,
 *       vehicle) against the "OnTick" packets (fake rotation, action,
 *       real rotation in the same tick);</li>
 *   <li><b>godbridge</b>: simulated god bridge sessions. LiquidBounce
 *       (ScaffoldGodBridgeTechnique: yaw = direction rounded to 45 degrees
 *       +-45, pitch 75.7, rounded to the quantum from the previous rotation)
 *       against humans who god bridge by hand, with the mouse still, or from
 *       spawn without ever turning.</li>
 *   <li><b>superknockback</b> (0.12): sessions of sprint hits.
 *       LiquidBounce Packet (STOP START STOP START before the hit),
 *       SprintTap (sprint key released in the tick of the hit) and WTap (not
 *       visible, included to show it) against humans who hold it down, W-tap
 *       or reset with the sprint key (even very fast ones).</li>
 * </ul>
 *   ./gradlew bancoLiquid
 */
public final class LiquidSim {

    private static final List<String> flags = new ArrayList<>();
    private static int failures;
    private static long now = 1_000_000L;

    private static PlayerData fresh(long seed) {
        flags.clear();
        Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
        PlayerData data = new PlayerData(new UUID(0x1BL, seed), "liquid");
        data.setEntityId(10);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrBlockRange = 4.5;
        return data;
    }

    private static int count(String check) {
        int n = 0;
        for (String f : flags) {
            if (f.startsWith(check + ":")) {
                n++;
            }
        }
        return n;
    }

    private static void expect(String name, String check, boolean shouldFlag) {
        int n = count(check);
        boolean ok = (n > 0) == shouldFlag;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-70s %s%n", ok ? "OK" : "ERROR", name, n == 0 ? "(no flag)" : n + " flag");
    }

    private static void tick(PlayerData d) {
        now += 50L;
        Clock.set(now);
        d.onTickEnd();
    }

    // =====================================================================
    //  multirotation
    // =====================================================================

    static void multirotation() {
        System.out.println("---------------- MULTIROTATION ----------------");
        Random r = new Random(11L);
        PlayerData d = fresh(1L);
        float yaw = 10f;
        float pitch = 5f;
        double z = 0.0;
        tick(d);
        // vanilla: each tick at most one new rotation; every 20 ticks the use
        // of an item in the air first sends a duplicate with the SAME rotation
        for (int t = 0; t < 400; t++) {
            yaw += (r.nextInt(5) - 2) * 0.15f;
            pitch += (r.nextInt(3) - 1) * 0.15f;
            if (t % 20 == 10) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleRotation(new Vec2f(yaw, pitch));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
            }
            z += 0.2;
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, z, true);
            d.handleRotation(new Vec2f(yaw, pitch));
            tick(d);
        }
        expect("vanilla: one rotation per tick, duplicate of the in-air use identical", "multirotation", false);

        // teleport: response with the received rotation and then the tick's own
        d = fresh(2L);
        tick(d);
        for (int t = 0; t < 40; t++) {
            if (t % 8 == 0) {
                d.setLastTeleport(Clock.millis());
                d.handleRotation(new Vec2f(90f, 0f));
            }
            d.handleRotation(new Vec2f(90f + t * 0.3f, 1f + t * 0.15f));
            tick(d);
        }
        expect("teleports: two rotations in the tick of the response (legit)", "multirotation", false);

        // vehicle
        d = fresh(3L);
        d.setInVehicle(true);
        tick(d);
        for (int t = 0; t < 40; t++) {
            d.handleRotation(new Vec2f(t * 1.5f, 2f));
            d.handleRotation(new Vec2f(t * 1.5f + 0.6f, 2.15f));
            tick(d);
        }
        expect("vehicle: double rotations in the tick (legit, not judged)", "multirotation", false);

        // LiquidBounce OnTick (killaura): fake PosRot, hit, real PosRot
        d = fresh(4L);
        tick(d);
        yaw = 0f;
        for (int t = 0; t < 60; t++) {
            yaw += 0.15f;
            if (t % 13 == 5) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleRotation(new Vec2f(yaw + 37.5f, -4.05f));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 42));
                d.handleAttack(42);
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleRotation(new Vec2f(yaw, 5f));
            }
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, t * 0.2, true);
            d.handleRotation(new Vec2f(yaw, 5f));
            tick(d);
        }
        expect("LiquidBounce OnTick: fake rotation, hit, real rotation in the same tick", "multirotation", true);

        // LiquidBounce OnTick (scaffold): fake PosRot, placement, real PosRot
        d = fresh(5L);
        tick(d);
        for (int t = 0; t < 40; t++) {
            if (t % 4 == 1) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleRotation(new Vec2f(45f, 75.75f));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.handleRotation(new Vec2f(12f + t * 0.15f, 20f));
            }
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, t * 0.2, true);
            d.handleRotation(new Vec2f(12f + t * 0.15f, 20f));
            tick(d);
        }
        expect("LiquidBounce scaffold OnTick: fake rotation, placement, real rotation", "multirotation", true);

        // Bedrock: excluded
        flags.clear();
        Check.testSink = (check, info) -> flags.add(check.getName() + ": " + info);
        d = new PlayerData(new UUID(0L, 77L), "bedrock");
        d.setEntityId(10);
        tick(d);
        for (int t = 0; t < 40; t++) {
            d.handleRotation(new Vec2f(t * 1.5f, 2f));
            d.handleRotation(new Vec2f(t * 1.5f + 0.6f, 2.15f));
            tick(d);
        }
        expect("Bedrock (Floodgate): excluded", "multirotation", false);
    }

    // =====================================================================
    //  superknockback (0.12)
    // =====================================================================

    /**
     * The 1.21 client for sprinting: hits (handleKeybinds), keys
     * (PLAYER_INPUT if they change), aiStep (sprint turns off without the forward
     * key, turns back on with forward + sprint key), the sprint state
     * if it changed (sendIsSprintingIfNeeded), the movement, the tick
     * end.
     */
    static final class SprintClient {
        final PlayerData d;
        boolean sprinting;
        boolean wasSprinting;
        private boolean lastFwd;
        private boolean lastKey;
        private boolean inputSent;

        SprintClient(PlayerData d) {
            this.d = d;
        }

        /** @param pre sprint commands sent manually before the hit (LiquidBounce Packet), or null */
        void tick(boolean attack, boolean[] pre, boolean fwd, boolean key, boolean moving) {
            MovementContext c = d.getContext();
            if (pre != null) {
                for (boolean s : pre) {
                    command(s);
                }
                // LiquidBounce: player.isSprinting = true; player.wasSprinting = true
                sprinting = true;
                wasSprinting = true;
            }
            if (attack) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 42));
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                // the sprint hit turns the sprint off on the client too
                sprinting = false;
            }
            if (!inputSent || fwd != lastFwd || key != lastKey) {
                c.inputForward = fwd ? 1f : 0f;
                c.inputSideways = 0f;
                c.inputSprint = key;
                c.inputKnown = true;
                d.getSuperKnockbackCheck().onInput(c.inputForward, key);
                lastFwd = fwd;
                lastKey = key;
                inputSent = true;
            }
            if (sprinting && !fwd) {
                sprinting = false;
            } else if (!sprinting && fwd && key) {
                sprinting = true;
            }
            if (sprinting != wasSprinting) {
                command(sprinting);
                wasSprinting = sprinting;
            }
            if (moving) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            }
            LiquidSim.tick(d);
        }

        void command(boolean start) {
            d.getContext().packetSprinting = start;
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, start ? 1 : 0));
        }
    }

    enum Tapper {
        LB_PACKET("LiquidBounce SuperKnockback Packet (STOP START STOP START before the hit)", 2),
        LB_SPRINTTAP("LiquidBounce SprintTap (sprint removed in the tick of the hit, back after 1-2 ticks)", 1),
        LB_WTAP("LiquidBounce WTap (forward released 0-1 ticks after the hit, for 1-2 ticks)", 0),
        HUMAN_HOLD("human holding forward and sprint (no reset)", 0),
        HUMAN_WTAP("human doing W-tap (releases forward ~20 ms after the click, 50-200 ms)", 0),
        HUMAN_CTRL("human resetting with the sprint key (releases it ~15 ms before the click)", 0),
        HUMAN_CTRL_FAST("very fast human with the sprint key (error 15 ms, presses again after ~75 ms)", 0);

        final String label;
        /** 2 = A/B (deterministic), 1 = C (statistical), 0 = no flag. */
        final int expect;

        Tapper(String label, int expect) {
            this.label = label;
            this.expect = expect;
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** A session of sprint hits (sword cooldown: one every 12-16 ticks). {flag A/B, flag C}. */
    static int[] sprintSession(Tapper t, long seed, int hits, int[] stats) {
        PlayerData d = fresh(seed);
        Random r = new Random(seed);
        long[] hit = new long[hits];
        double[] relKey = new double[hits];
        double[] durKey = new double[hits];
        double[] relFwd = new double[hits];
        double[] durFwd = new double[hits];
        long[] keyFrom = new long[hits];
        long[] keyTo = new long[hits];
        long[] fwdFrom = new long[hits];
        long[] fwdTo = new long[hits];
        for (int i = 0; i < hits; i++) {
            hit[i] = i == 0 ? 20 : hit[i - 1] + 12 + r.nextInt(5);
            // the click: at a random instant before the tick that reads it
            double click = hit[i] * 50.0 - r.nextDouble() * 50.0;
            relKey[i] = Double.NaN;
            relFwd[i] = Double.NaN;
            keyFrom[i] = keyTo[i] = fwdFrom[i] = fwdTo[i] = -1;
            switch (t) {
                case HUMAN_WTAP:
                    relFwd[i] = click + 20 + r.nextGaussian() * 20;
                    durFwd[i] = clamp(90 + r.nextGaussian() * 25, 50, 200);
                    break;
                case HUMAN_CTRL:
                    relKey[i] = click - 15 + r.nextGaussian() * 25;
                    durKey[i] = clamp(100 + r.nextGaussian() * 30, 50, 220);
                    break;
                case HUMAN_CTRL_FAST:
                    relKey[i] = click - 5 + r.nextGaussian() * 15;
                    durKey[i] = clamp(75 + r.nextGaussian() * 20, 50, 150);
                    break;
                case LB_SPRINTTAP:
                    // released in the tick of the hit; tickUntil on the next tick, then ReSprint 0..1
                    keyFrom[i] = hit[i];
                    keyTo[i] = hit[i] + 1 + r.nextInt(2);
                    break;
                case LB_WTAP:
                    // UntilMovementBlock 0..1, one tick without forward, UntilAllowedMovement 0..1
                    fwdFrom[i] = hit[i] + r.nextInt(2);
                    fwdTo[i] = fwdFrom[i] + 1 + r.nextInt(2);
                    break;
                default:
                    break;
            }
        }
        SprintClient cl = new SprintClient(d);
        tick(d);
        int next = 0;
        long end = hit[hits - 1] + 20;
        for (long w = 1; w <= end; w++) {
            double tw = w * 50.0;
            boolean fwd = true;
            boolean key = true;
            for (int i = Math.max(0, next - 2); i < Math.min(hits, next + 2); i++) {
                if (!Double.isNaN(relKey[i]) && tw >= relKey[i] && tw < relKey[i] + durKey[i]) {
                    key = false;
                }
                if (!Double.isNaN(relFwd[i]) && tw >= relFwd[i] && tw < relFwd[i] + durFwd[i]) {
                    fwd = false;
                }
                if (w >= keyFrom[i] && w < keyTo[i]) {
                    key = false;
                }
                if (w >= fwdFrom[i] && w < fwdTo[i]) {
                    fwd = false;
                }
            }
            boolean attack = next < hits && w == hit[next];
            boolean[] pre = null;
            if (attack && t == Tapper.LB_PACKET) {
                pre = cl.sprinting ? new boolean[]{false, true, false, true} : new boolean[]{true, false, true};
            }
            cl.tick(attack, pre, fwd, key, true);
            if (attack) {
                next++;
            }
        }
        int ab = 0;
        int c = 0;
        for (String f : flags) {
            if (f.startsWith("superknockback: A") || f.startsWith("superknockback: B")) {
                ab++;
            } else if (f.startsWith("superknockback: C")) {
                c++;
            }
        }
        int[] st = d.getSuperKnockbackCheck().getStats();
        stats[0] += st[0];
        stats[1] += st[1];
        return new int[]{ab, c};
    }

    static void superknockback(int sessions) {
        System.out.println("---------------- SUPERKNOCKBACK ----------------");
        // targeted tests: vanilla with the tick without movement, old client, vehicle
        PlayerData d = fresh(21L);
        SprintClient cl = new SprintClient(d);
        tick(d);
        for (int t = 0; t < 200; t++) {
            // standing against a wall: the sprint changes in a tick without movement,
            // the hit arrives on the next tick
            boolean fwd = t % 7 != 3;
            cl.tick(t % 7 == 4, null, fwd, true, t % 7 != 3);
        }
        expect("vanilla: sprint in a tick without movement, hit on the next tick", "superknockback", false);

        d = fresh(22L);
        d.setClientProtocol(47);
        cl = new SprintClient(d);
        for (int t = 0; t < 60; t++) {
            cl.tick(t % 13 == 5, t % 13 == 5 ? new boolean[]{false, true, false, true} : null, true, true, true);
        }
        expect("client 1.8 (ViaVersion, no tick end): excluded", "superknockback", false);

        d = fresh(23L);
        d.setInVehicle(true);
        cl = new SprintClient(d);
        tick(d);
        for (int t = 0; t < 60; t++) {
            cl.tick(t % 13 == 5, t % 13 == 5 ? new boolean[]{false, true, false, true} : null, true, true, true);
        }
        expect("vehicle: excluded", "superknockback", false);

        d = fresh(24L);
        cl = new SprintClient(d);
        tick(d);
        for (int t = 0; t < 40; t++) {
            cl.tick(t % 13 == 5, t % 13 == 5 ? new boolean[]{false, true, false, true} : null, true, true, true);
        }
        expect("LiquidBounce Packet: 3 hits", "superknockback", true);

        int hits = 300;
        System.out.println("sessions: " + sessions + " of " + hits + " sprint hits (one every 12-16 ticks)");
        for (Tapper t : Tapper.values()) {
            int sessAb = 0;
            int sessC = 0;
            int[] stats = new int[2];
            for (int i = 0; i < sessions; i++) {
                int[] f = sprintSession(t, t.ordinal() * 104729L + i * 17L + 3L, hits, stats);
                if (f[0] > 0) {
                    sessAb++;
                }
                if (f[1] > 0) {
                    sessC++;
                }
            }
            boolean ok;
            switch (t.expect) {
                case 2:
                    ok = sessAb == sessions;
                    break;
                case 1:
                    ok = sessC >= sessions * 0.9 && sessAb == 0;
                    break;
                default:
                    ok = sessAb == 0 && sessC == 0;
                    break;
            }
            if (!ok) {
                failures++;
            }
            System.out.printf(Locale.ROOT, "%-6s %-8s %-84s A/B %3d%%  C %3d%%   robotic resets %d/%d%n",
                    ok ? "OK" : "ERROR", t.name().startsWith("LB") ? "[cheat]" : "[human]", t.label,
                    100 * sessAb / sessions, 100 * sessC / sessions, stats[1], stats[0]);
        }
    }

    // =====================================================================
    //  godbridge B: Telly's "Reverse" reset (0.12)
    // =====================================================================

    enum Telly {
        LB_REVERSE("LiquidBounce Normal + Telly Reverse (on the ground yaw = round(yaw/45)*45, pitch >= 45)", true, true),
        LB_RESET("LiquidBounce Normal + Telly Reset (on the ground back to the view: not visible, limit)", true, false),
        HUMAN("human doing telly bridge (snap back, click, return by hand)", false, false),
        HUMAN_ON_45("human at 50% with the view still at exactly 90.0 (grid on the multiples of 45)", false, false);

        final String label;
        final boolean cheat;
        final boolean expectFlag;

        Telly(String label, boolean cheat, boolean expectFlag) {
            this.label = label;
            this.cheat = cheat;
            this.expectFlag = expectFlag;
        }
    }

    /** Like the client: the float rotation adds up whole steps of the quantum. */
    private static float turnBy(float current, long counts, double mouseF) {
        return current + (float) (counts * mouseF) * 0.15F;
    }

    /** Rotation.normalize: towards {@code to} in whole steps of the quantum from the sent rotation. */
    private static float lbTo(float from, double to, double q, boolean yaw) {
        double diff = yaw ? wrap(to - from) : to - from;
        float out = from + (float) (Math.round(diff / q) * q);
        return yaw ? out : Math.max(-90f, Math.min(90f, out));
    }

    /**
     * A telly bridge session along -z: a jump every 14 ticks, click
     * on the block behind in the first ticks in the air. Returns the godbridge flags.
     */
    static int tellySession(Telly t, long seed) {
        Random r = new Random(seed);
        PlayerData d = fresh(seed);
        double slider = t == Telly.HUMAN_ON_45 ? 0.5 : (r.nextDouble() < 0.33 ? 0.5 : (10 + r.nextInt(123)) / 142.0);
        double f = slider * 0.6F + 0.2F;
        double mouseF = f * f * f * 8.0;
        double q = (float) mouseF * 0.15F;
        // the server sets yaw 0 at spawn; the view then turns
        float camYaw = 0f;
        float camPitch = 0f;
        tick(d);
        d.handleRotation(new Vec2f(camYaw, camPitch));
        for (int i = 0; i < 45; i++) {
            tick(d);
        }
        // the "forward" view of the bridge (towards -z: yaw 180) or, for the human
        // on the grid, exactly 90.0 (600 steps of 0.15)
        if (t == Telly.HUMAN_ON_45) {
            camYaw = turnBy(camYaw, 600, mouseF);
        } else {
            camYaw = turnBy(camYaw, Math.round((160 + r.nextDouble() * 40) / q), mouseF);
        }
        camPitch = turnBy(camPitch, Math.round((8 + r.nextDouble() * 12) / q), mouseF);
        float sentYaw = camYaw;
        float sentPitch = camPitch;
        d.handleRotation(new Vec2f(sentYaw, sentPitch));
        tick(d);
        double z = 0.5;
        double y = 64.0;
        double vy = 0.0;
        boolean ground = true;
        int air = 0;
        int idle = 0;
        int frontier = 0;
        long backCounts = 0;
        for (int tk = 0; tk < 600; tk++) {
            // the human's mouse: jitter
            if (r.nextDouble() < 0.5) {
                camYaw = turnBy(camYaw, r.nextInt(3) - 1, mouseF);
                camPitch = Math.max(-90f, Math.min(90f, turnBy(camPitch, r.nextInt(3) - 1, mouseF)));
            }
            boolean click = false;
            if (t.cheat) {
                if (ground) {
                    if (t == Telly.LB_REVERSE) {
                        sentYaw = lbTo(sentYaw, Math.round(camYaw / 45f) * 45.0, q, true);
                        sentPitch = lbTo(sentPitch, Math.max(45.0, camPitch), q, false);
                    } else if (++idle > 5) {
                        sentYaw = camYaw;
                        sentPitch = camPitch;
                    }
                } else {
                    // in the air: aim at the point on the back face (Stabilized), click as soon as the ray fits
                    idle = 0;
                    double aimYaw = camYaw + 180.0 + (air == 1 ? r.nextGaussian() * 25.0 : 0.0);
                    double aimPitch = 74 + r.nextDouble() * 12;
                    sentYaw = lbTo(sentYaw, aimYaw, q, true);
                    sentPitch = lbTo(sentPitch, aimPitch, q, false);
                    click = air == 1 || air == 5;
                }
            } else {
                // the human: in the air snaps back (whole steps), clicks, turns back
                if (!ground && air == 2) {
                    backCounts = Math.round((175 + r.nextGaussian() * 6) / q);
                    camYaw = turnBy(camYaw, backCounts, mouseF);
                    camPitch = turnBy(camPitch, Math.round((70 + r.nextGaussian() * 4) / q), mouseF);
                } else if (!ground && air == 3) {
                    click = true;
                } else if (!ground && air == 5) {
                    // the way back: the same number of steps, with the hand's error
                    long err = Math.round(r.nextGaussian() * 10.0);
                    camYaw = turnBy(camYaw, -backCounts + err, mouseF);
                    camPitch = turnBy(camPitch, -Math.round((70 + r.nextGaussian() * 4) / q), mouseF);
                }
                sentYaw = camYaw;
                sentPitch = camPitch;
            }
            // the jump (Telly: every time it touches the ground)
            if (ground) {
                ground = false;
                vy = 0.42;
                air = 0;
            } else {
                air++;
                y += vy;
                vy = (vy - 0.08) * 0.98;
                if (y <= 64.0) {
                    y = 64.0;
                    vy = 0.0;
                    ground = true;
                }
            }
            z -= 0.28;
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(y, 0.5, z, ground);
            d.handleRotation(new Vec2f(sentYaw, sentPitch));
            if (click) {
                int bz = (int) Math.floor(z);
                if (bz < frontier) {
                    frontier = bz;
                    d.getGodBridgeCheck().onBlockClick(0, 63, bz, 2);
                }
            }
            tick(d);
        }
        Check.testSink = null;
        return count("godbridge");
    }

    static void tellyReset(int sessions) {
        System.out.println("---------------- GODBRIDGE B: TELLY RESET (" + sessions + " sessions of 30 s) ----------------");
        for (Telly t : Telly.values()) {
            int flagged = 0;
            for (int i = 0; i < sessions; i++) {
                if (tellySession(t, t.ordinal() * 6007L + i * 13L + 1L) > 0) {
                    flagged++;
                }
            }
            boolean ok = t.expectFlag ? flagged >= sessions * 0.9 : flagged == 0;
            if (!ok) {
                failures++;
            }
            System.out.printf(Locale.ROOT, "%-6s %-92s %3d%% of the sessions%n", ok ? "OK" : "ERROR",
                    (t.cheat ? "[cheat] " : "[human] ") + t.label, 100 * flagged / sessions);
        }
    }

    // =====================================================================
    //  autoclicker E: hits on the exact cooldown tick (0.12)
    // =====================================================================

    enum Clicks {
        LB_SWORD("LiquidBounce KillAura, sword: hit on the exact 13th tick (sometimes out of reach)", true),
        LB_AXE("LiquidBounce KillAura, axe: hit on the exact 25th tick", true),
        HUMAN_WAIT("human waiting for the charge (12-15 ticks, random)", false),
        HUMAN_RHYTHM("metronome human (650 ms +- 35 ms)", false),
        HUMAN_SPAM("human spamming the click (2-4 ticks)", false);

        final String label;
        final boolean cheat;

        Clicks(String label, boolean cheat) {
            this.label = label;
            this.cheat = cheat;
        }
    }

    /** 250 hits with the profile's intervals. Returns the autoclicker E flags. */
    static int clickSession(Clicks c, long seed) {
        Random r = new Random(seed);
        PlayerData d = fresh(seed);
        tick(d);
        double nextMs = 1000.0;
        long nextTick = 20;
        int hits = 0;
        for (long tk = 0; hits < 250; tk++) {
            if (tk == nextTick) {
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 42));
                d.handleAttack(42);
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                hits++;
                switch (c) {
                    case LB_SWORD:
                        nextTick = tk + 13 + (r.nextDouble() < 0.1 ? 1 + r.nextInt(6) : 0);
                        break;
                    case LB_AXE:
                        nextTick = tk + 25 + (r.nextDouble() < 0.1 ? 1 + r.nextInt(6) : 0);
                        break;
                    case HUMAN_WAIT:
                        nextTick = tk + 12 + Math.round(Math.abs(r.nextGaussian() * 1.3));
                        break;
                    case HUMAN_RHYTHM:
                        nextMs += 650 + r.nextGaussian() * 35;
                        nextTick = Math.max(tk + 1, Math.round(nextMs / 50.0));
                        break;
                    default:
                        nextTick = tk + 2 + r.nextInt(3);
                        break;
                }
            }
            tick(d);
        }
        Check.testSink = null;
        int n = 0;
        for (String fl : flags) {
            if (fl.startsWith("autoclicker: E")) {
                n++;
            }
        }
        return n;
    }

    static void cooldown(int sessions) {
        System.out.println("---------------- AUTOCLICKER E: EXACT COOLDOWN (" + sessions + " sessions of 250 hits) ----------------");
        for (Clicks c : Clicks.values()) {
            int flagged = 0;
            for (int i = 0; i < sessions; i++) {
                if (clickSession(c, c.ordinal() * 7919L + i * 17L + 3L) > 0) {
                    flagged++;
                }
            }
            boolean ok = c.cheat ? flagged >= sessions * 0.9 : flagged == 0;
            if (!ok) {
                failures++;
            }
            System.out.printf(Locale.ROOT, "%-6s %-84s %3d%% of the sessions%n", ok ? "OK" : "ERROR",
                    (c.cheat ? "[cheat] " : "[human] ") + c.label, 100 * flagged / sessions);
        }
    }

    // =====================================================================
    //  blink: Blink / FakeLag against real lag (0.12)
    // =====================================================================

    enum Lag {
        FAKELAG("LiquidBounce FakeLag (holds 300-600 ms, releases on the hit, recoil 250 ms)", 'A'),
        BLINK("LiquidBounce Blink (holds 2-4 s, released by hand)", 'B'),
        HONEST_CLEAN("honest: clean network, fighting", ' '),
        HONEST_LAG("honest: the network stalls 300-900 ms every 3-8 s (both directions), fighting", ' '),
        HONEST_UPLOAD("honest: only the upstream stalls 300-700 ms every 3-8 s (Wi-Fi), fighting", ' '),
        HONEST_FREEZE("honest: the game freezes 300-700 ms every 3-8 s (then catches up to 10 ticks)", ' ');

        final String label;
        /** the expected signal, or ' ' for none */
        final char expect;

        Lag(String label, char expect) {
            this.label = label;
            this.expect = expect;
        }
    }

    /** An upstream packet: type (0 tick end, 1 hit, 2 PONG), departure instant of the PING for the PONG. */
    private static final class Up {
        final int kind;
        final double pingSent;

        Up(int kind, double pingSent) {
            this.kind = kind;
            this.pingSent = pingSent;
        }
    }

    /**
     * 120 s of combat: the server sends a PING every tick, the client
     * replies in the tick in which it processes it, and hits when charged. The
     * time is in ms; packets released together arrive in the same ms.
     */
    static int[] lagSession(Lag p, long seed) {
        Random r = new Random(seed);
        PlayerData d = fresh(seed);
        double lat = 40 + r.nextInt(40);
        // ---- network ----
        java.util.ArrayDeque<double[]> down = new java.util.ArrayDeque<>();   // {arrival at the client, departure}
        java.util.ArrayDeque<Object[]> up = new java.util.ArrayDeque<>();     // {arrival at the server, Up}
        double lastUpArrival = 0;
        // ---- client ----
        java.util.ArrayDeque<Up> held = new java.util.ArrayDeque<>();
        boolean holding = false;
        double holdUntil = 0;
        double recoilUntil = 0;
        double nextTick = 100;
        int ticksSinceHit = 20;
        double stallFrom = -1;
        double stallTo = -1;
        double nextStall = 2000 + r.nextInt(3000);
        double nextBlink = 3000 + r.nextInt(3000);
        double blinkUntil = -1;
        java.util.ArrayDeque<double[]> pending = new java.util.ArrayDeque<>(); // PINGs received, to be processed at the tick
        double freezeUntil = -1;
        int missedTicks = 0;
        double lastFreeze = -1;
        for (int ms = 0; ms < 120_000; ms++) {
            double now = ms;
            // the server sends a PING every tick
            if (ms % 50 == 0) {
                double arrive = now + lat + r.nextInt(6);
                down.addLast(new double[]{arrive, now});
            }
            // network stalls / freezing
            if (p == Lag.HONEST_LAG || p == Lag.HONEST_UPLOAD) {
                if (stallTo < now && now >= nextStall) {
                    stallFrom = now;
                    stallTo = now + (p == Lag.HONEST_LAG ? 300 + r.nextInt(600) : 300 + r.nextInt(400));
                    nextStall = stallTo + 3000 + r.nextInt(5000);
                }
            } else if (p == Lag.HONEST_FREEZE && freezeUntil < now && now >= nextStall) {
                freezeUntil = now + 300 + r.nextInt(400);
                lastFreeze = now;
                nextStall = freezeUntil + 3000 + r.nextInt(5000);
            } else if (p == Lag.BLINK && !holding && now >= nextBlink) {
                holding = true;
                blinkUntil = now + 2000 + r.nextInt(2000);
            }
            boolean inStall = stallFrom <= now && now < stallTo;
            // the client receives (the downstream only stalls with real lag)
            while (!down.isEmpty() && down.peekFirst()[0] <= now) {
                double[] pk = down.pollFirst();
                if (p == Lag.HONEST_LAG && pk[0] >= stallFrom && pk[0] < stallTo) {
                    pk[0] = stallTo;
                    down.addFirst(pk);
                    break;
                }
                pending.addLast(pk);
            }
            // frozen: no tick, no processing
            boolean frozen = p == Lag.HONEST_FREEZE && now < freezeUntil;
            java.util.List<Up> out = new java.util.ArrayList<>(4);
            if (!frozen) {
                int ticksNow = 0;
                if (p == Lag.HONEST_FREEZE && lastFreeze >= 0 && now >= freezeUntil && missedTicks > 0) {
                    // just unfrozen: first the backlogged packets, then the catch-up
                    for (double[] pk : pending) {
                        out.add(new Up(2, pk[1]));
                    }
                    pending.clear();
                    ticksNow = Math.min(10, missedTicks);
                    missedTicks = 0;
                    nextTick = now + 50;
                } else if (now >= nextTick) {
                    ticksNow = 1;
                    nextTick += 50;
                }
                for (int k = 0; k < ticksNow; k++) {
                    for (double[] pk : pending) {
                        out.add(new Up(2, pk[1]));
                    }
                    pending.clear();
                    ticksSinceHit++;
                    boolean attack = ticksSinceHit >= 13 && r.nextDouble() < 0.5;
                    if (attack) {
                        ticksSinceHit = 0;
                        if (p == Lag.FAKELAG && holding) {
                            // FlushOn: the queue goes out, then the hit
                            for (Up h : held) {
                                out.add(h);
                            }
                            held.clear();
                            holding = false;
                            recoilUntil = now + 250;
                        }
                        out.add(new Up(1, 0));
                    }
                    out.add(new Up(0, 0));
                }
            } else if (now >= nextTick) {
                missedTicks++;
                nextTick += 50;
            }
            // FakeLag: starts holding back after the recoil, releases when it expires
            if (p == Lag.FAKELAG) {
                if (!holding && now >= recoilUntil) {
                    holding = true;
                    holdUntil = now + 300 + r.nextInt(300);
                } else if (holding && now >= holdUntil) {
                    // delay expired: the queue goes out (in order), then it starts holding back again
                    java.util.List<Up> all = new java.util.ArrayList<>(held);
                    all.addAll(out);
                    out = all;
                    held.clear();
                    holding = false;
                    recoilUntil = now;
                }
            } else if (p == Lag.BLINK && holding && now >= blinkUntil) {
                java.util.List<Up> all = new java.util.ArrayList<>(held);
                all.addAll(out);
                out = all;
                held.clear();
                holding = false;
                nextBlink = now + 3000 + r.nextInt(3000);
            }
            for (Up u : out) {
                if (holding) {
                    held.addLast(u);
                    continue;
                }
                double arrive = now + lat + r.nextInt(4);
                if (inStall) {
                    arrive = stallTo + lat; // the upstream is stopped
                }
                arrive = Math.max(arrive, lastUpArrival);
                lastUpArrival = arrive;
                up.addLast(new Object[]{arrive, u});
            }
            // the server (Netty) processes what arrives, in order
            while (!up.isEmpty() && (Double) up.peekFirst()[0] <= now) {
                Up u = (Up) up.pollFirst()[1];
                Clock.set(1_000_000L + ms);
                switch (u.kind) {
                    case 0:
                        d.onTickEnd();
                        break;
                    case 1:
                        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 42));
                        d.handleAttack(42);
                        break;
                    default:
                        d.getBlinkCheck().onPong((1_000_000L + (long) u.pingSent) * 1_000_000L);
                        break;
                }
            }
        }
        Check.testSink = null;
        int a = 0;
        int b = 0;
        for (String fl : flags) {
            if (fl.startsWith("blink: A")) {
                a++;
            } else if (fl.startsWith("blink: B")) {
                b++;
            }
        }
        int[] st = d.getBlinkCheck().getStats();
        return new int[]{a, b, st[0], st[1], st[2], st[3]};
    }

    static void blink(int sessions) {
        System.out.println("---------------- BLINK / FAKELAG (" + sessions + " sessions of 120 s) ----------------");
        for (Lag p : Lag.values()) {
            int flaggedA = 0;
            int flaggedB = 0;
            int holds = 0;
            int action = 0;
            int inter = 0;
            for (int i = 0; i < sessions; i++) {
                int[] res = lagSession(p, p.ordinal() * 4099L + i * 11L + 7L);
                if (res[0] > 0) {
                    flaggedA++;
                }
                if (res[1] > 0) {
                    flaggedB++;
                }
                holds += res[2];
                action += res[3];
                inter += res[4];
            }
            boolean ok;
            switch (p.expect) {
                case 'A':
                    ok = flaggedA >= sessions * 0.9;
                    break;
                case 'B':
                    ok = flaggedB >= sessions * 0.9;
                    break;
                default:
                    ok = flaggedA == 0 && flaggedB == 0;
                    break;
            }
            if (!ok) {
                failures++;
            }
            System.out.printf(Locale.ROOT, "%-6s %-90s A %3d%%  B %3d%%   bursts %d (with an action %d, responses in between %d)%n",
                    ok ? "OK" : "ERROR", (p.expect == ' ' ? "[human] " : "[cheat] ") + p.label,
                    100 * flaggedA / sessions, 100 * flaggedB / sessions, holds, action, inter);
        }
    }

    // =====================================================================
    //  godbridge
    // =====================================================================

    enum Bridger {
        LB("LiquidBounce GodBridge (yaw +-45 at 45 degrees, pitch 75.7)", true),
        LB_BREEZILY("LiquidBounce Breezily (yaw at 45 degrees, pitch 80)", true),
        HUMAN("human doing god bridge (yaw at about 45, pitch 76-81)", false),
        HUMAN_STILL("human with the mouse still (random yaw and pitch)", false),
        HUMAN_SPAWN("human from spawn at yaw 0, only looks down to 75.0", false),
        HUMAN_WIGGLE("human from spawn: one snap right and one left, then 75.0", false);

        final String label;
        final boolean cheat;

        Bridger(String label, boolean cheat) {
            this.label = label;
            this.cheat = cheat;
        }
    }

    /** Like the client: the float rotation adds up whole steps of the quantum. */
    private static float turn(float current, long counts, double mouseF) {
        return current + (float) (counts * mouseF) * 0.15F;
    }

    static int bridge(Bridger b, long seed) {
        Random r = new Random(seed);
        PlayerData d = fresh(seed);
        double slider = r.nextDouble() < 0.33 ? 0.5 : (10 + r.nextInt(123)) / 142.0;
        double f = slider * 0.6F + 0.2F;
        double mouseF = f * f * f * 8.0;
        double q = (float) mouseF * 0.15F;
        float yaw;
        float pitch;
        boolean spawn = b == Bridger.HUMAN_SPAWN || b == Bridger.HUMAN_WIGGLE;
        if (spawn) {
            // the server set yaw 0 and pitch 0
            d.setLastTeleport(Clock.millis());
            yaw = 0f;
            pitch = 0f;
        } else {
            yaw = (float) (r.nextDouble() * 360.0 - 180.0);
            pitch = (float) (r.nextDouble() * 40.0 - 10.0);
        }
        tick(d);
        d.handleRotation(new Vec2f(yaw, pitch));
        tick(d);
        // 2 seconds: the teleport is over
        for (int i = 0; i < 40; i++) {
            tick(d);
        }
        // phase 1: the mouse is moved around (the resolver learns the quantum), except from spawn
        if (!spawn) {
            for (int t = 0; t < 60; t++) {
                yaw = turn(yaw, r.nextInt(9) - 4, mouseF);
                pitch = Math.max(-90f, Math.min(90f, turn(pitch, r.nextInt(7) - 3, mouseF)));
                d.handleRotation(new Vec2f(yaw, pitch));
                tick(d);
            }
        }
        // phase 2: the bridge, walking along +z at 0.2 per tick
        int[] dir = {0, 1};
        double x = 0.5;
        double z = 0.5;
        float lbYaw = 0f;
        float lbPitch = 0f;
        boolean lbSet = false;
        boolean right = r.nextBoolean();
        int nextClick = 3;
        float humanYawBase = 0f;
        if (b == Bridger.HUMAN) {
            // aim at about 45 degrees from the direction, as done by hand
            humanYawBase = (float) (180.0 + (right ? 45 : -45) + r.nextGaussian() * 3.0);
            yaw = humanYawBase;
            pitch = (float) (76 + r.nextDouble() * 5.0);
        } else if (b == Bridger.HUMAN_STILL) {
            pitch = (float) (74 + r.nextDouble() * 8.0);
        } else if (b == Bridger.HUMAN_SPAWN) {
            pitch = turn(0f, 500, mouseF); // 75.0 at 100%
        } else if (b == Bridger.HUMAN_WIGGLE) {
            yaw = turn(yaw, 1, mouseF);
            d.handleRotation(new Vec2f(yaw, pitch));
            tick(d);
            yaw = turn(yaw, -1, mouseF);
            pitch = turn(0f, 500, mouseF);
        }
        for (int t = 0; t < 400; t++) {
            // the human's mouse (for LiquidBounce it is the view, not sent)
            if (b == Bridger.HUMAN) {
                if (r.nextDouble() < 0.4) {
                    yaw = turn(yaw, r.nextInt(3) - 1, mouseF);
                    pitch = Math.max(-90f, Math.min(90f, turn(pitch, r.nextInt(3) - 1, mouseF)));
                }
                if (r.nextDouble() < 0.02) {
                    right = !right;
                    yaw = (float) (180.0 + (right ? 45 : -45) + r.nextGaussian() * 3.0);
                }
            }
            float sendYaw = yaw;
            float sendPitch = pitch;
            if (b.cheat) {
                // ScaffoldGodBridgeTechnique / ScaffoldBreezilyTechnique, then Rotation.normalize
                float target = 180f + (b == Bridger.LB ? (right ? 45f : -45f) : 0f);
                float targetPitch = b == Bridger.LB ? 75.7f : 80f;
                if (!lbSet) {
                    lbYaw = yaw;
                    lbPitch = pitch;
                    lbSet = true;
                }
                double gy = Math.round(wrap(target - lbYaw) / q) * q;
                double gp = Math.round((targetPitch - lbPitch) / q) * q;
                lbYaw = lbYaw + (float) gy;
                lbPitch = lbPitch + (float) gp;
                if (r.nextDouble() < 0.02) {
                    right = !right;
                }
                sendYaw = lbYaw;
                sendPitch = lbPitch;
            }
            z += dir[1] * 0.2;
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, x, z, true);
            d.handleRotation(new Vec2f(sendYaw, sendPitch));
            if (--nextClick <= 0) {
                nextClick = 3 + r.nextInt(3);
                int bx = (int) Math.floor(x);
                int bz = (int) Math.floor(z) - 1;
                d.getGodBridgeCheck().onBlockClick(bx, 63, bz, 3);
            }
            tick(d);
        }
        Check.testSink = null;
        return count("godbridge");
    }

    static double wrap(double deg) {
        deg %= 360.0;
        if (deg >= 180.0) {
            deg -= 360.0;
        }
        if (deg < -180.0) {
            deg += 360.0;
        }
        return deg;
    }

    static void godbridge(int sessions) {
        System.out.println("---------------- GODBRIDGE (" + sessions + " sessions per profile) ----------------");
        for (Bridger b : Bridger.values()) {
            int flagged = 0;
            for (int i = 0; i < sessions; i++) {
                if (bridge(b, b.ordinal() * 7919L + i * 31L + 5L) > 0) {
                    flagged++;
                }
            }
            boolean ok = b.cheat ? flagged >= sessions * 0.9 : flagged == 0;
            if (!ok) {
                failures++;
            }
            System.out.printf(Locale.ROOT, "%-6s %-62s %3d%% of the sessions%n", ok ? "OK" : "ERROR",
                    (b.cheat ? "[cheat] " : "[human] ") + b.label, 100 * flagged / sessions);
        }
    }

    public static void main(String[] args) {
        PeStub.install();
        Clock.set(now);
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 100;
        multirotation();
        godbridge(sessions);
        tellyReset(Math.max(20, sessions / 2));
        superknockback(Math.max(20, sessions / 2));
        cooldown(Math.max(20, sessions / 2));
        blink(Math.max(10, sessions / 5));
        Check.testSink = null;
        System.out.println();
        System.out.println(failures == 0 ? "LIQUIDBOUNCE: ALL OK" : "LIQUIDBOUNCE: " + failures + " ERRORS");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
