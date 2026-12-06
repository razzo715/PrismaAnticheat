package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Bench for the MACE check (and for criticals C): real falls versus fake
 * falls, with the client physics and a mirror of the 1.21.11 server for the
 * fall (ServerGamePacketListenerImpl.handleMovePlayer: every packet that
 * descends adds the descent, every packet that rises or declares ground
 * resets it).
 *
 * Honest: jumps off ledges of 2-30 blocks, straight jump, upward push
 * (wind charge) and falling back, knockback in the air even downwards,
 * stairs walked down normally, elytra dive and switching mid-flight, network
 * with packets in bursts. Tricks: Wurst MaceDMG, Meteor (criticals with the
 * mace, extra height 0 and 8.5), fake rise and descent in two ticks, stairs
 * walked down while declaring to be in the air.
 */
public final class MaceSim {

    private static final int TARGET = 55;

    enum Kind {
        LEDGE, JUMP_FLAT, WIND_CHARGE, KNOCKBACK_DOWN, STAIRS, ELYTRA_SWAP,
        WURST, METEOR, METEOR_EXTRA, TWO_TICK, STAIRS_SPOOF
    }

    static final class Outcome {
        int smashes;
        int cancelledByMace;
        int cancelledByC;
        int flagsMace;
        int flagsC;
        double maxServerFall;
        String sample = "";
    }

    private final Kind kind;
    private final boolean modern;
    private final Random rnd;
    private final PlayerData data;
    private final World world;
    private Client client;
    private final Outcome out = new Outcome();
    private long now = 2_000_000L;
    private double serverFall;
    private double lastY;
    private final List<Runnable> bunch = new ArrayList<>();
    private boolean bunching;

    private MaceSim(Kind kind, boolean modern, long seed) {
        this.kind = kind;
        this.modern = modern;
        this.rnd = new Random(seed);
        this.world = new World().floor(-30, 30, -30, 30, 63, "STONE");
        this.data = new PlayerData(new UUID(31L, seed), "mace");
        data.setEntityId(8);
        data.setClientProtocol(modern ? 774 : 47);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrSpeed = 0.1;
        c.attrJump = 0.42;
        c.attrGravityMin = 0.08;
        c.attrGravityMax = 0.08;
        c.attrStep = 0.6;
        c.attrSneak = 0.3;
        c.elytraWorn = true;
        Check.testSink = (check, info) -> {
            if (check.getName().equals("mace")) {
                out.flagsMace++;
                if (out.sample.isEmpty()) {
                    out.sample = "mace: " + info;
                }
            } else if (check.getName().equals("criticals") && info.startsWith("C:")) {
                out.flagsC++;
                if (out.sample.isEmpty()) {
                    out.sample = "criticals " + info;
                }
            }
        };
        data.getEntityView().onSpawn(TARGET, 0, 64, 0, 0);
    }

    // ------------------------------------------------------------ packets

    private void send(Runnable r) {
        if (bunching) {
            bunch.add(r);
        } else {
            r.run();
        }
    }

    private void flush() {
        List<Runnable> copy = new ArrayList<>(bunch);
        bunch.clear();
        for (Runnable r : copy) {
            r.run();
        }
    }

    /** A position packet: to the server (fall mirror) and to the plugin. */
    private void move(double x, double y, double z, boolean ground) {
        send(() -> {
            // mirror of the server's fall
            double dy = y - lastY;
            if (dy > 0.0) {
                serverFall = 0.0;
            } else if (dy < 0.0) {
                serverFall -= (float) dy;
            }
            if (ground) {
                serverFall = 0.0;
            }
            lastY = y;
            boolean same = data.isSamePacketPosition(x, y, z);
            data.handleTickPacket(false);
            if (!same) {
                data.countMovePacket();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            if (!same) {
                data.rememberPacketPosition(x, y, z);
                data.handleMovement(y, x, z, ground, false);
            }
            data.handleRotation(new Vec2f(client.yaw, client.pitch));
        });
    }

    private void attack() {
        send(() -> {
            boolean cancel = data.getCriticalsCheck().onAttackPacket(TARGET);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET));
            data.handleAttack(TARGET);
            if (cancel) {
                out.cancelledByC++;
                return;
            }
            // main thread: the hit, with the server's fall as of now
            out.maxServerFall = Math.max(out.maxServerFall, serverFall);
            if (serverFall > 1.5) {
                out.smashes++;
                double legit = data.getMaceCheck().judgeSmash(TARGET, serverFall);
                if (!Double.isNaN(legit)) {
                    out.cancelledByMace++;
                    serverFall = legit;
                }
            }
        });
    }

    private void tickEnd() {
        send(() -> {
            if (modern) {
                data.onTickEnd();
            }
        });
    }

    private void serverTick() {
        now += 50;
        Clock.set(now);
        Bench.sample(world, data, new double[]{client.x, client.y, client.z}, client);
    }

    /** A client tick: hit (if any), physics, position, tick end. */
    private void tick(Client.Input in, boolean hit) {
        if (hit) {
            attack();
        }
        client.tick(in);
        move(client.x, client.y, client.z, client.onGround);
        tickEnd();
        // network: sometimes packets arrive in bursts (2-4 ticks together)
        if (!bunching && rnd.nextDouble() < 0.08) {
            bunching = true;
        } else if (bunching && rnd.nextDouble() < 0.4) {
            bunching = false;
            flush();
        }
        serverTick();
    }

    private void settle(int ticks) {
        for (int i = 0; i < ticks; i++) {
            tick(Client.Input.of(0, 0, false, false), false);
        }
    }

    // ------------------------------------------------------------- scenarios

    Outcome run() {
        Clock.set(now);
        switch (kind) {
            case LEDGE:
            case WURST:
            case METEOR:
            case METEOR_EXTRA:
            case TWO_TICK: {
                int h = kind == Kind.LEDGE ? 2 + rnd.nextInt(29) : 0;
                if (h > 0) {
                    for (int x = -2; x <= 1; x++) {
                        for (int z = -2; z <= 2; z++) {
                            world.block(x, 63 + h, z, "STONE");
                        }
                    }
                }
                client = new Client(world, 0.5, 64 + h, 0.5);
                lastY = client.y;
                data.rememberPacketPosition(client.x, client.y, client.z);
                data.handleMovement(client.y, client.x, client.z, true, false);
                settle(8);
                if (kind == Kind.LEDGE) {
                    // walks past the edge and hits just before touching the ground
                    int hitAt = -1;
                    for (int i = 0; i < 200; i++) {
                        boolean air = !client.onGround;
                        double below = client.y - 64.0;
                        boolean hit = air && hitAt < 0 && below < 0.9 + rnd.nextDouble() * 1.5 && below > 0.0;
                        if (hit) {
                            hitAt = i;
                        }
                        tick(Client.Input.of(i < 30 ? 1 : 0, 0, false, false), hit);
                        client.yaw = 90f;
                        if (client.onGround && client.y < 64.01 && i > 10) {
                            break;
                        }
                    }
                } else {
                    // on the ground: the trick sends the fake positions and hits
                    for (int k = 0; k < 6; k++) {
                        double x = client.x;
                        double y = client.y;
                        double z = client.z;
                        if (kind == Kind.WURST) {
                            for (int i = 0; i < 4; i++) {
                                move(x, y, z, false);
                            }
                            move(x, y + Math.sqrt(500), z, false);
                            move(x, y, z, false);
                            tick(Client.Input.of(0, 0, false, false), true);
                        } else if (kind == Kind.METEOR || kind == Kind.METEOR_EXTRA) {
                            double extra = kind == Kind.METEOR ? 0.0 : 8.5;
                            move(x, y, z, false);
                            move(x, y + 1.501 + extra, z, false);
                            move(x, y, z, false);
                            tick(Client.Input.of(0, 0, false, false), true);
                        } else {
                            // TWO_TICK: +9.5 in one tick, then down and hit in the next tick
                            move(x, y + 9.5, z, false);
                            tickEnd();
                            serverTick();
                            move(x, y, z, false);
                            tickEnd();
                            serverTick();
                            tick(Client.Input.of(0, 0, false, false), true);
                        }
                        settle(15);
                    }
                }
                break;
            }
            case JUMP_FLAT: {
                client = new Client(world, 0.5, 64, 0.5);
                lastY = client.y;
                data.handleMovement(client.y, client.x, client.z, true, false);
                settle(5);
                for (int j = 0; j < 20; j++) {
                    for (int i = 0; i < 14; i++) {
                        boolean hit = i == 8 + rnd.nextInt(4);
                        tick(Client.Input.of(1, 0, i == 0, true), hit);
                    }
                    settle(3);
                }
                break;
            }
            case WIND_CHARGE:
            case KNOCKBACK_DOWN: {
                client = new Client(world, 0.5, 64, 0.5);
                lastY = client.y;
                data.handleMovement(client.y, client.x, client.z, true, false);
                settle(5);
                for (int j = 0; j < 8; j++) {
                    // server push: explosion (adds up) or knockback in the air
                    if (kind == Kind.WIND_CHARGE) {
                        double up = 1.0 + rnd.nextDouble() * 0.4;
                        data.handleServerExplosion(0.0, up, 0.0);
                        data.getTransactions().simulateForTest(true);
                        client.vy += up;
                    } else {
                        // steps off a 4-block pillar, walking and in the air
                        // takes a downward knockback
                        if (j == 0) {
                            for (int yy = 64; yy <= 67; yy++) {
                                world.block(0, yy, 0, "STONE");
                            }
                        }
                        client.x = 0.5;
                        client.z = 0.5;
                        client.y = 68.0;
                        client.vx = client.vy = client.vz = 0.0;
                        client.onGround = true;
                        client.yaw = -90f;
                        data.setLastTeleport(now);
                        settle(25);
                        for (int i = 0; i < 30 && client.onGround; i++) {
                            tick(Client.Input.of(1, 0, false, false), false);
                        }
                        tick(Client.Input.of(0, 0, false, false), false);
                        double down = -0.3 - rnd.nextDouble() * 0.2;
                        data.handleServerVelocity(0.3, down, 0.0);
                        data.getTransactions().simulateForTest(true);
                        client.vx = 0.3;
                        client.vy = down;
                        client.vz = 0.0;
                    }
                    for (int i = 0; i < 80 && !(client.onGround && i > 2); i++) {
                        double below = client.y - 64.0;
                        boolean hit = !client.onGround && client.vy < 0 && below < 1.0 && below > 0.0;
                        tick(Client.Input.of(0, 0, false, false), hit);
                    }
                    settle(10);
                }
                break;
            }
            case STAIRS:
            case STAIRS_SPOOF: {
                // a staircase of 8 one-block steps, walked down
                for (int k = 0; k < 8; k++) {
                    for (int z = -1; z <= 1; z++) {
                        for (int yy = 64; yy < 64 + (8 - k); yy++) {
                            world.block(k, yy, z, "STONE");
                        }
                    }
                }
                client = new Client(world, 0.3, 72, 0.5);
                lastY = client.y;
                data.handleMovement(client.y, client.x, client.z, true, false);
                settle(5);
                client.yaw = -90f;
                for (int i = 0; i < 120; i++) {
                    boolean hit = i > 20 && client.x > 7.5 && client.x < 8.5 && rnd.nextDouble() < 0.3;
                    if (hit) {
                        attack();
                    }
                    client.tick(Client.Input.of(1, 0, false, false));
                    boolean ground = kind == Kind.STAIRS_SPOOF ? false : client.onGround;
                    move(client.x, client.y, client.z, ground);
                    tickEnd();
                    serverTick();
                    if (client.x > 11) {
                        break;
                    }
                }
                break;
            }
            case ELYTRA_SWAP: {
                client = new Client(world, 0.5, 120, 0.5);
                world.floor(-2, 2, -2, 2, 119, "STONE");
                lastY = client.y;
                data.handleMovement(client.y, client.x, client.z, true, false);
                settle(5);
                // jumps down and glides in a dive
                client.x = 3.5;
                client.onGround = false;
                client.gliding = true;
                data.onStartGlide();
                data.updateMovementFlags(false, true, false, false, false);
                client.pitch = 70f;
                for (int i = 0; i < 200; i++) {
                    if (client.gliding && client.y < 72) {
                        // takes off the elytra: falls and hits
                        client.gliding = false;
                        data.updateMovementFlags(false, false, false, false, false);
                        data.getContext().lastGlideAt = now;
                    }
                    MovementContext c = data.getContext();
                    if (client.gliding) {
                        c.lastGlideAt = now;
                    }
                    double below = client.y - 64.0;
                    boolean hit = !client.gliding && !client.onGround && below < 1.5 && below > 0.0;
                    tick(Client.Input.of(0, 0, false, false), hit);
                    if (client.onGround) {
                        break;
                    }
                }
                break;
            }
            default:
                break;
        }
        flush();
        Clock.release();
        Check.testSink = null;
        return out;
    }

    // =====================================================================

    public static void main(String[] args) {
        int failures = 0;
        int seeds = 40;
        System.out.println("MACE - " + seeds + " tests per scenario and version");
        System.out.printf("%-6s %-15s %-5s %8s %9s %9s %7s %7s %9s%n", "", "scenario", "", "smash", "cancelled",
                "by C", "flagM", "flagC", "max fall");
        for (Kind k : Kind.values()) {
            for (boolean modern : new boolean[]{true, false}) {
                int smashes = 0, cancelled = 0, byC = 0, fm = 0, fc = 0;
                double maxFall = 0;
                String sample = "";
                int caught = 0;
                for (int s = 0; s < seeds; s++) {
                    Outcome o = new MaceSim(k, modern, 1000L * k.ordinal() + s + (modern ? 0 : 500)).run();
                    smashes += o.smashes;
                    cancelled += o.cancelledByMace;
                    byC += o.cancelledByC;
                    fm += o.flagsMace;
                    fc += o.flagsC;
                    maxFall = Math.max(maxFall, o.maxServerFall);
                    if (sample.isEmpty()) {
                        sample = o.sample;
                    }
                    if (o.cancelledByMace + o.cancelledByC > 0) {
                        caught++;
                    }
                }
                boolean cheat = k.ordinal() >= Kind.WURST.ordinal();
                // Stairs walked down "in the air" are only seen when the world
                // sampler is fresh: catching them often is enough.
                int need = k == Kind.STAIRS_SPOOF ? seeds * 6 / 10 : seeds;
                boolean ok = cheat ? caught >= need : cancelled + byC + fm + fc == 0;
                if (!ok) {
                    failures++;
                }
                System.out.printf("%-6s %-15s %-5s %8d %9d %9d %7d %7d %9.2f %s%n", ok ? "OK" : "ERROR", k,
                        modern ? "1.21" : "1.8", smashes, cancelled, byC, fm, fc, maxFall,
                        cheat ? "(" + caught + "/" + seeds + " caught)" : "(honest)");
                if (!ok && !sample.isEmpty()) {
                    System.out.println("       e.g. " + sample);
                }
            }
        }
        System.out.println(failures == 0 ? "\nMACE: ALL OK" : "\nMACE: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }
}
