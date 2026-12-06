package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * an honest player hit by a zombie and pushed against a wall, for the velocity check.
 *
 * <p>Server, network and client as in {@link VelocitySim} (20 ticks per second, one PING per tick and one right
 * behind every knockback, latency and jitter both ways, client frames and ticks), but in front of a wall: a zombie
 * on the open side hits every second with the mob knockback (0.4 away from the zombie, vertical
 * {@code min(0.4, oldY/2 + 0.4)} on the ground). The main thread samples the walls like the plugin
 * ({@code PrismaPlugin.sampleWalls}: at the start of the tick, from the accepted position, only while a knockback
 * is pending, {@code Block.isPassable} on the cell).
 *
 * <p>Variants: the wall (full, one block, slab, stairs both ways, fence, cobblestone wall, glass pane), the angle
 * of the hit to the wall (head-on, 45 degrees, 75 degrees: under the 0.3 per axis), what the player does (still,
 * running into the wall, running along it, a jump in the knockback tick, sprint-jumping) and the network.
 * Honest players: 0 velocity flags expected. Control: the same zombie with no wall, and a client that takes none of
 * the horizontal knockback (antiknockback horizontal 0%, vertical 100%) must be flagged.
 *
 * <p>Arguments (optional): {@code DEBUG} prints every velocity flag with the wall sample it was judged with.
 */
public final class VelocityWallSim {

    enum Wall { NONE, FULL, LOW, SLAB, STAIR_UP, STAIR_WALL, FENCE, COBBLE_WALL, PANE }

    enum Move { STILL, RUN_IN, RUN_ALONG, JUMP_HIT, RUN_JUMP_HIT, BHOP }

    private static final double GROUND = 64.0;
    /** The cells of the wall start here (x = 1): the near face depends on the block. */
    private static final int WALL_X = 1;
    private static final Set<String> ONLY = new HashSet<>();
    /**
     * {@code prima} argument: the walls only at the start of the tick while a knockback is pending (before the wall fix).
     * Default: also when the server sends the knockback ({@code PlayerVelocityEvent}, main thread, right before the
     * velocity packet), as the plugin does now.
     */
    static boolean OLD = false;
    /** The gap between the player's box and the wall the player keeps (NaN: 0-0.3 at random). */
    static double fixedGap = Double.NaN;

    static final class Result {
        final Map<String, Integer> flags = new LinkedHashMap<>();
        int knockbacks;
        int judgedA;
        int failedA;
        double worstA;
        String sample = "";

        int flag(String part) {
            return flags.getOrDefault(part, 0);
        }
    }

    private static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    private final Wall wallKind;
    private final double angle;
    private final Move move;
    /** 0 honest, 1 antiknockback 0% (no velocity at all), 2 horizontal 0% (only the lift). */
    private final int cheat;
    private final int latency;
    private final int jitter;
    private final Random rnd;
    private final World world;
    private final Set<Long> solid = new HashSet<>();
    /** Cells whose collision stands above the cell (fences, walls, closed fence gates: 1.5 high). */
    private final Set<Long> tall = new HashSet<>();
    private final double face;
    private final PlayerData data;
    private final Client client;
    private final Result result = new Result();

    private long now;
    // server
    private final double[] serverPos = new double[3];
    private boolean serverGround = true;
    private int zombieCooldown;
    private double zSign = 1.0;
    // network
    private final ArrayDeque<Packet> down = new ArrayDeque<>();
    private final ArrayDeque<Packet> up = new ArrayDeque<>();
    private long lastDown;
    private long lastUp;
    // client
    private long nextTickAt;
    private boolean kbJustApplied;
    private int sinceKb = 100;
    private long jumpPressAt = -10_000;
    private float lastInF = 99;
    private float lastInS = 99;
    private boolean lastInJ;
    private boolean lastSentSprint;
    private int alongTicks;
    private float alongYaw = 0f;
    private double targetGap;
    /** DEBUG: the last movements as the server judged them (wall sample age and sides). */
    private final ArrayDeque<String> trace = new ArrayDeque<>();

    VelocityWallSim(Wall wallKind, double angle, Move move, int cheat, long seed, int latency, int jitter) {
        this.wallKind = wallKind;
        this.angle = angle;
        this.move = move;
        this.cheat = cheat;
        this.latency = latency;
        this.jitter = jitter;
        this.rnd = new Random(seed);
        this.world = new World();
        for (int x = -20; x <= 20; x++) {
            for (int z = -40; z <= 40; z++) {
                add(new World.Box(x, GROUND - 1, z, x + 1, GROUND, z + 1, "STONE"));
            }
        }
        this.face = buildWall();
        this.targetGap = Double.isNaN(fixedGap) ? rnd.nextDouble() * 0.3 : fixedGap;
        double x0 = face - 0.3 - targetGap;
        this.client = new Client(world, x0, GROUND, 0.0);
        this.client.onGround = true;
        this.client.yaw = 90f;
        serverPos[0] = x0;
        serverPos[1] = GROUND;
        serverPos[2] = 0.0;
        this.data = new PlayerData(new UUID(205L, seed), "muro");
        data.setEntityId(9);
        data.setClientProtocol(774);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrSpeed = 0.1;
        c.attrJump = 0.42;
        c.attrGravityMin = 0.08;
        c.attrGravityMax = 0.08;
        c.attrStep = 0.6;
        c.attrSneak = 0.3;
        c.attrEntityRange = 3.0;
        c.attrAttackSpeed = 1.6;
        Check.testSink = (check, info) -> {
            if (check.getCategory().equals("Aim")) {
                return;
            }
            String key = check.getName();
            if (key.equals("velocity") && info.length() > 1 && info.charAt(1) == ':') {
                key = "velocity " + info.charAt(0);
            }
            result.flags.merge(key, 1, Integer::sum);
            if (key.startsWith("velocity")) {
                MovementContext mc = data.getContext();
                String walls = "walls " + (Clock.millis() - mc.blockedAt) + " ms ago"
                        + (mc.blockedPosX ? " +X" : "") + (mc.blockedNegX ? " -X" : "")
                        + (mc.blockedPosZ ? " +Z" : "") + (mc.blockedNegZ ? " -Z" : "")
                        + String.format(java.util.Locale.ROOT, ", x %.3f (face %.3f)", client.x, face);
                if (result.sample.isEmpty()) {
                    result.sample = key + ": " + info + " [" + walls + "]";
                }
                if (ONLY.contains("DEBUG")) {
                    System.out.println("   [" + wallKind + " " + (int) angle + " " + move + " " + latency + "ms] "
                            + key + ": " + info + " [" + walls + "]");
                    for (String t : trace) {
                        System.out.println("        " + t);
                    }
                }
            }
        };
    }

    private void add(World.Box b) {
        world.add(b);
        solid.add(key((int) Math.floor(b.minX), (int) Math.floor(b.minY), (int) Math.floor(b.minZ)));
        if (b.maxY > Math.floor(b.minY) + 1.0 + 1.0e-6) {
            tall.add(key((int) Math.floor(b.minX), (int) Math.floor(b.minY), (int) Math.floor(b.minZ)));
        }
    }

    private static long key(int x, int y, int z) {
        return (((long) x & 0x1FFFFF) << 42) | (((long) y & 0x1FFFFF) << 21) | ((long) z & 0x1FFFFF);
    }

    /** Builds the wall along z at x = 1 and returns the x of its face toward the player. */
    private double buildWall() {
        int y = (int) GROUND;
        for (int z = -40; z <= 40; z++) {
            switch (wallKind) {
                case FULL:
                    add(new World.Box(WALL_X, y, z, WALL_X + 1, y + 1, z + 1, "STONE"));
                    add(new World.Box(WALL_X, y + 1, z, WALL_X + 1, y + 2, z + 1, "STONE"));
                    break;
                case LOW:
                    add(new World.Box(WALL_X, y, z, WALL_X + 1, y + 1, z + 1, "STONE"));
                    break;
                case SLAB:
                    add(new World.Box(WALL_X, y, z, WALL_X + 1, y + 0.5, z + 1, "SLAB"));
                    break;
                case STAIR_UP:
                    // the low half toward the player: two half steps
                    add(new World.Box(WALL_X, y, z, WALL_X + 1, y + 0.5, z + 1, "STONE_STAIRS"));
                    add(new World.Box(WALL_X + 0.5, y + 0.5, z, WALL_X + 1, y + 1, z + 1, "STONE_STAIRS"));
                    break;
                case STAIR_WALL:
                    // the high half toward the player: a one-block riser
                    add(new World.Box(WALL_X, y, z, WALL_X + 1, y + 0.5, z + 1, "STONE_STAIRS"));
                    add(new World.Box(WALL_X, y + 0.5, z, WALL_X + 0.5, y + 1, z + 1, "STONE_STAIRS"));
                    break;
                case FENCE:
                    add(new World.Box(WALL_X + 0.375, y, z, WALL_X + 0.625, y + 1.5, z + 1, "OAK_FENCE"));
                    break;
                case COBBLE_WALL:
                    add(new World.Box(WALL_X + 0.3125, y, z, WALL_X + 0.6875, y + 1.5, z + 1, "COBBLESTONE_WALL"));
                    break;
                case PANE:
                    add(new World.Box(WALL_X + 0.4375, y, z, WALL_X + 0.5625, y + 1, z + 1, "GLASS_PANE"));
                    break;
                default:
                    break;
            }
        }
        switch (wallKind) {
            case FENCE:
                return WALL_X + 0.375;
            case COBBLE_WALL:
                return WALL_X + 0.3125;
            case PANE:
                return WALL_X + 0.4375;
            default:
                return WALL_X;
        }
    }

    // ================================================================ the plugin's wall sampling

    /** {@code PrismaPlugin.sampleWalls}, with the bench world. */
    private void sampleWalls(MovementContext context, double[] pending) {
        double x = serverPos[0];
        double y = serverPos[1];
        double z = serverPos[2];
        double reach = Math.min(2.0, Math.max(0.75, 0.35 + pending[0]));
        double lift = Math.min(1.5, Math.max(0.0, pending[1]));
        context.blockedPosX = wallAt(x, y, z, 1, 0, reach, lift);
        context.blockedNegX = wallAt(x, y, z, -1, 0, reach, lift);
        context.blockedPosZ = wallAt(x, y, z, 0, 1, reach, lift);
        context.blockedNegZ = wallAt(x, y, z, 0, -1, reach, lift);
        context.blockedAt = Clock.millis();
    }

    /** {@code PrismaPlugin.wallAt}: {@code isPassable} = no collision box belongs to the cell. */
    private boolean wallAt(double x, double y, double z, int dirX, int dirZ, double reach, double lift) {
        double[] sides = {-0.29, 0.29};
        for (double d = 0.35; d - 0.45 < reach; d += 0.45) {
            for (int level = 0; level < (lift > 0.3 ? 4 : 2); level++) {
                double h = level == 0 ? 0.1 : level == 1 ? 1.5 : level == 2 ? lift + 0.1 : lift + 1.5;
                for (double side : sides) {
                    double px = x + dirX * d + (dirX == 0 ? side : 0.0);
                    double pz = z + dirZ * d + (dirZ == 0 ? side : 0.0);
                    int fy = (int) Math.floor(y + h);
                    if (solid.contains(key((int) Math.floor(px), fy, (int) Math.floor(pz)))) {
                        return true;
                    }
                    // the top half of a fence or a wall below the point
                    if (!OLD && y + h - fy < 0.5
                            && tall.contains(key((int) Math.floor(px), fy - 1, (int) Math.floor(pz)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ================================================================ run

    private void toClient(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastDown);
        lastDown = arrival;
        down.addLast(new Packet(arrival, r));
    }

    private void toServer(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastUp);
        lastUp = arrival;
        up.addLast(new Packet(arrival, r));
    }

    Result run(int seconds) {
        now = 1_000_000L;
        Clock.set(now);
        long end = now + seconds * 1000L;
        long nextServer = now;
        long nextFrame = now + 3;
        nextTickAt = now + 7 + rnd.nextInt(40);
        zombieCooldown = 20 + rnd.nextInt(20);
        final double sx = serverPos[0];
        toServer(now, () -> {
            data.rememberPacketPosition(sx, GROUND, 0.0);
            data.handleMovement(GROUND, sx, 0.0, true);
        });
        while (now < end) {
            long next = Math.min(nextServer, nextFrame);
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().arrival);
            }
            now = next;
            Clock.set(now);
            while (!up.isEmpty() && up.peekFirst().arrival <= now) {
                up.pollFirst().action.run();
            }
            if (now == nextServer) {
                serverTick();
                nextServer += 50;
            }
            if (now == nextFrame) {
                frame();
                nextFrame = now + 7 + rnd.nextInt(10);
            }
        }
        Clock.release();
        Check.testSink = null;
        result.worstA = data.getVelocityCheck().getWorst()[0];
        result.judgedA = data.getVelocityCheck().getStats()[0];
        result.failedA = data.getVelocityCheck().getStats()[1];
        return result;
    }

    private void serverTick() {
        MovementContext c = data.getContext();
        // the main thread, at the start of the tick: the context from the accepted position (Bench.sample)
        // and, while a knockback is pending, the walls (PrismaPlugin.sampleWalls)
        Bench.sample(world, data, serverPos, client);
        if (c.velocityPending) {
            sampleWalls(c, data.getPendingVelocities().maxUngraded());
        }
        // the zombie: one hit per second (Mob attack interval), knockback away from it
        if (--zombieCooldown <= 0) {
            zombieCooldown = 20;
            double a = Math.toRadians(angle + rnd.nextGaussian() * 4.0);
            double ux = Math.cos(a);
            double uz = Math.sin(a) * zSign;
            // LivingEntity.knockback(0.4, zombie - player): old/2 - 0.4 * direction; the server's old horizontal
            // velocity of a player is near zero
            double vx = ux * 0.4 + (rnd.nextDouble() - 0.5) * 0.01;
            double vz = uz * 0.4 + (rnd.nextDouble() - 0.5) * 0.01;
            double vy = serverGround ? Math.min(0.4, -0.0784 / 2.0 + 0.4) : -0.25 + rnd.nextDouble() * 0.45;
            result.knockbacks++;
            if (!OLD) {
                // PrismaPlugin.onVelocity: the walls as far as this knockback reaches, before the packet leaves
                double[] pending = data.getPendingVelocities().maxUngraded();
                sampleWalls(c, new double[]{Math.max(pending[0], Math.hypot(vx, vz)), Math.max(pending[1], vy)});
            }
            data.handleServerVelocity(vx, vy, vz);
            toClient(now, () -> clientVelocity(vx, vy, vz));
            sendPing();
        }
        sendPing();
    }

    private void sendPing() {
        int id = data.getTransactions().createForTest();
        data.getTransactions().onPingSent(id);
        data.getBacktrackCheck().onPingSent(Clock.nanos());
        toClient(now, () -> toServer(now, () -> {
            long seq = data.getTransactions().onPong(id);
            if (seq >= 0) {
                data.recordPongTick(seq);
                data.getEntityView().onAck(seq);
                data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
            }
        }));
    }

    private void clientVelocity(double vx, double vy, double vz) {
        sinceKb = 0;
        if (cheat == 1) {
            return;
        }
        if (cheat == 2) {
            // Velocity "horizontal 0%, vertical 100%": only the lift (the vertical is judged with or without walls)
            client.vy = vy;
            kbJustApplied = true;
            return;
        }
        client.vx = vx;
        client.vy = vy;
        client.vz = vz;
        kbJustApplied = true;
        if (move == Move.JUMP_HIT || move == Move.RUN_JUMP_HIT) {
            // the human jump reset: the press anticipates the hit with a 40-90 ms error
            jumpPressAt = now + (long) (rnd.nextGaussian() * (40 + rnd.nextInt(50))) + 10;
        }
    }

    private void frame() {
        while (!down.isEmpty() && down.peekFirst().arrival <= now) {
            down.pollFirst().action.run();
        }
        while (nextTickAt <= now) {
            clientTick();
            nextTickAt += 50;
        }
    }

    private void clientTick() {
        long tickTime = nextTickAt;
        boolean kbTick = kbJustApplied;
        kbJustApplied = false;
        sinceKb++;
        float forward = 0f;
        float strafe = 0f;
        boolean jump = false;
        boolean sprint = false;
        float yaw = 90f; // facing -x: the zombie, back to the wall
        double target = face - 0.3 - targetGap;
        switch (move) {
            case STILL:
            case JUMP_HIT:
                // back to the spot between the hits (the knockback may have moved them along the wall or onto it)
                if (sinceKb > 6) {
                    double err = client.x - target;
                    if (Math.abs(err) > 0.08) {
                        forward = err > 0 ? 1f : -1f;
                    }
                }
                break;
            case RUN_IN: case RUN_JUMP_HIT: {
                // facing the wall: steps back after the hit, then sprints into the wall until the next one
                yaw = -90f;
                if (sinceKb > 3 && sinceKb < 10) {
                    forward = -1f;
                } else if (sinceKb >= 10 || sinceKb < 1) {
                    forward = 1f;
                    sprint = true;
                }
                break;
            }
            case RUN_ALONG: {
                // sprinting along the wall, turning every 2-4 s, a hand on the strafe key toward the wall
                if (--alongTicks <= 0) {
                    alongTicks = 40 + rnd.nextInt(40);
                    alongYaw = Math.abs(client.z) > 15 ? (client.z > 0 ? 180f : 0f) : (rnd.nextBoolean() ? 0f : 180f);
                }
                yaw = alongYaw;
                forward = 1f;
                sprint = true;
                // yaw 0 = +z: the left hand (+1) is +x; yaw 180 = -z: the right hand (-1) is +x
                boolean wantIn = client.x < target - 0.05;
                strafe = wantIn ? (yaw == 0f ? 1f : -1f) : 0f;
                zSign = (yaw == 0f ? 1.0 : -1.0) * (rnd.nextBoolean() ? 1.0 : -1.0);
                break;
            }
            case BHOP: {
                // sprint-jumping into the wall and back
                yaw = -90f;
                if (sinceKb > 3 && sinceKb < 10) {
                    forward = -1f;
                } else {
                    forward = 1f;
                    sprint = true;
                    jump = true;
                }
                break;
            }
            default:
                break;
        }
        if ((move == Move.JUMP_HIT || move == Move.RUN_JUMP_HIT) && tickTime >= jumpPressAt
                && tickTime < jumpPressAt + 80) {
            jump = true;
        }
        client.yaw = (float) (Math.round((yaw + rnd.nextGaussian() * 2.0) / 0.15) * 0.15);
        client.pitch = 5f;
        Client.Input in = Client.Input.of(forward, strafe, jump, sprint);
        client.tick(in);

        final boolean sprintState = client.sprinting;
        final boolean sprintChanged = client.sprinting != lastSentSprint;
        lastSentSprint = client.sprinting;
        final float fIn = in.forward;
        final float sIn = in.strafe;
        final boolean jIn = in.jump;
        final boolean inputChanged = fIn != lastInF || sIn != lastInS || jIn != lastInJ;
        lastInF = fIn;
        lastInS = sIn;
        lastInJ = jIn;
        final double px = client.x;
        final double py = client.y;
        final double pz = client.z;
        final boolean ground = client.onGround;
        final boolean coll = client.horizontalCollision;
        final float sy = client.yaw;
        final float sp = client.pitch;
        toServer(tickTime, () -> {
            MovementContext c = data.getContext();
            if (inputChanged) {
                c.inputForward = fIn;
                c.inputSideways = sIn;
                c.inputJump = jIn;
                c.inputKnown = true;
                data.getSuperKnockbackCheck().onInput(fIn, fIn > 0f);
                data.getJumpResetCheck().onInput(jIn);
            }
            if (sprintChanged) {
                c.packetSprinting = sprintState;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, sprintState ? 1 : 0));
            }
            boolean same = data.isSamePacketPosition(px, py, pz);
            data.handleTickPacket(false);
            if (!same) {
                data.countMovePacket();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            c.yaw = sy;
            c.pitch = sp;
            c.yawKnown = true;
            if (!same) {
                if (ONLY.contains("DEBUG")) {
                    trace.addLast(String.format(java.util.Locale.ROOT,
                            "t=%d pos %.3f %.3f %.3f move dx %+.3f dy %+.3f dz %+.3f on ground %b coll %b"
                                    + " | pending %b, walls %d ms ago%s%s",
                            now - 1_000_000L, px, py, pz, px - serverPos[0], py - serverPos[1], pz - serverPos[2],
                            ground,
                            coll, c.velocityPending,
                            now - c.blockedAt, c.blockedPosX ? " +X" : "", c.blockedNegX ? " -X" : ""));
                    while (trace.size() > 5) {
                        trace.pollFirst();
                    }
                }
                data.rememberPacketPosition(px, py, pz);
                int failedBefore = data.getVelocityCheck().getStats()[1];
                data.handleMovement(py, px, pz, ground, coll);
                if (ONLY.contains("DEBUG") && data.getVelocityCheck().getStats()[1] > failedBefore) {
                    System.out.println("   [" + wallKind + " " + (int) angle + " " + move + " " + latency
                            + "ms] judgment A failed (below the buffer):");
                    for (String t : trace) {
                        System.out.println("        " + t);
                    }
                }
                serverPos[0] = px;
                serverPos[1] = py;
                serverPos[2] = pz;
                serverGround = ground;
            }
            data.handleRotation(new Vec2f(sy, sp));
            data.onTickEnd();
        });
    }

    // =====================================================================

    public static void main(String[] args) {
        for (String a : args) {
            ONLY.add(a.toUpperCase(java.util.Locale.ROOT));
        }
        OLD = ONLY.remove("PRIMA");
        int failures = verify();
        System.out.println(failures == 0 ? "\nVELOCITY AGAINST THE WALL: ALL OK"
                : "\nVELOCITY AGAINST THE WALL: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * A wall near the player but a hit almost along it: the wall stops only that axis's share, so a client that
     * takes no knockback must still be flagged (75 degrees). At 45 degrees with the wall within the sample the
     * whole push is exempt, as before (not required: an honest player against the wall looks the same).
     */
    static int verifyNearWall(int[][] nets) {
        int failures = 0;
        System.out.println("\nWALL CLOSE, HIT ALMOST PARALLEL: running along the full wall with a fixed gap"
                + " between the box and the"
                + " wall, 3 sessions of 60 s per network");
        System.out.println("antikb 0% = no velocity; horiz. 0% = only the vertical (the vertical is judged"
                + " also against the"
                + " wall); missing = the worst of each session, min-max");
        System.out.printf("%-6s %-6s %-4s %-10s %5s %5s %7s %15s  %s%n", "", "gap", "ang", "who", "kb", "A",
                "failed", "missing", "caught/flagged");
        for (double gap : new double[]{0.2, 0.5, 1.0, 1.5}) {
            for (double ang : new double[]{75.0, 45.0}) {
                for (int cheat : new int[]{1, 2, 0}) {
                    int kb = 0;
                    int a = 0;
                    int failed = 0;
                    int sessions = 0;
                    int flagged = 0;
                    double low = Double.MAX_VALUE;
                    double high = 0.0;
                    fixedGap = gap;
                    for (int[] net : nets) {
                        for (int s = 0; s < 3; s++) {
                            Result r = new VelocityWallSim(Wall.FULL, ang, Move.RUN_ALONG, cheat,
                                    500L + s * 17L + (long) (gap * 100) + (long) ang + net[0], net[0], net[1]).run(60);
                            sessions++;
                            kb += r.knockbacks;
                            a += r.flag("velocity A");
                            failed += r.failedA;
                            low = Math.min(low, r.worstA);
                            high = Math.max(high, r.worstA);
                            if (r.flag("velocity A") > 0) {
                                flagged++;
                            }
                        }
                    }
                    fixedGap = Double.NaN;
                    boolean ok;
                    String note;
                    if (cheat == 0) {
                        ok = a == 0;
                        note = "(honest: 0 expected)";
                    } else if (ang > 60.0 || gap > 0.75) {
                        ok = flagged == sessions;
                        note = "(to catch)";
                    } else {
                        ok = true;
                        note = cheat == 1 ? "(not required: caught by the vertical)"
                                : "(not required: wall in the direction of the hit, an honest player looks the same)";
                    }
                    if (!ok) {
                        failures++;
                    }
                    System.out.printf("%-6s %-6.1f %-4d %-10s %5d %5d %7d %15s  %d/%d %s%n", ok ? "OK" : "ERROR", gap,
                            (int) ang, cheat == 1 ? "antikb 0%" : cheat == 2 ? "horiz. 0%" : "honest", kb, a, failed,
                            String.format(java.util.Locale.ROOT, "%.3f-%.3f", low, high), flagged, sessions, note);
                }
            }
        }
        return failures;
    }

    static int verify() {
        int[][] nets = {{10, 4}, {21, 6}, {60, 25}};
        double[] angles = {0.0, 45.0, 75.0};
        int seeds = 3;
        int seconds = 120;
        int failures = 0;
        System.out.println("VELOCITY AGAINST THE WALL - a zombie pushing an honest player toward the wall, "
                + seeds + " sessions of " + seconds + " s per case");
        System.out.println(OLD ? "wall sampling: PRIMA (only at the start of the tick after the knockback)"
                : "wall sampling: also when the knockback is sent (PlayerVelocityEvent)");
        System.out.println("ang = angle between the hit and the perpendicular to the wall; net = network, one-way ms");
        System.out.println("NOTE = velocity D flags (automatic jump reset), shown and not counted: an honest player pushed"
                + " onto a slab"
                + " or a step 20 times out of 20, the step looks like a jump in the knockback tick"
                + " (outside the wall cases)");
        System.out.printf("%-6s %-11s %-4s %-12s %-6s %5s %5s %7s %5s %6s %8s %6s%n",
                "", "wall", "ang", "move", "net", "kb", "A", "failed", "B", "other", "worst", "NOTE");
        int totalA = 0;
        int totalFailed = 0;
        int totalKb = 0;
        int totalD = 0;
        for (Wall w : Wall.values()) {
            if (w == Wall.NONE) {
                continue;
            }
            if (!ONLY.isEmpty() && !ONLY.contains(w.name()) && !ONLY.contains("DEBUG")) {
                continue;
            }
            for (double ang : angles) {
                for (Move m : Move.values()) {
                    for (int[] net : nets) {
                        Result sum = new Result();
                        int kb = 0;
                        int failed = 0;
                        double worst = 0.0;
                        for (int s = 0; s < seeds; s++) {
                            Result r = new VelocityWallSim(w, ang, m, 0,
                                    31L * s + w.ordinal() * 1000L + (long) ang * 7L + m.ordinal() * 101L + net[0],
                                    net[0], net[1]).run(seconds);
                            kb += r.knockbacks;
                            failed += r.failedA;
                            worst = Math.max(worst, r.worstA);
                            for (Map.Entry<String, Integer> e : r.flags.entrySet()) {
                                sum.flags.merge(e.getKey(), e.getValue(), Integer::sum);
                            }
                            if (sum.sample.isEmpty()) {
                                sum.sample = r.sample;
                            }
                        }
                        int a = sum.flag("velocity A");
                        int b = sum.flag("velocity B");
                        int d = sum.flag("velocity D");
                        int other = 0;
                        for (Map.Entry<String, Integer> e : sum.flags.entrySet()) {
                            if (e.getKey().startsWith("velocity") && !e.getKey().equals("velocity A")
                                    && !e.getKey().equals("velocity B") && !e.getKey().equals("velocity D")) {
                                other += e.getValue();
                            }
                        }
                        totalD += d;
                        totalA += a;
                        totalFailed += failed;
                        totalKb += kb;
                        boolean ok = a + b + other == 0;
                        if (!ok) {
                            failures++;
                        }
                        System.out.printf("%-6s %-11s %-4d %-12s %-6s %5d %5d %7d %5d %6d %8.4f %6s%n",
                                ok ? "OK" : "ERROR", w, (int) ang, m, net[0] + "+-" + net[1], kb, a, failed, b, other,
                                worst,
                                d == 0 ? "" : "D " + d);
                        if (!ok && !sum.sample.isEmpty()) {
                            System.out.println("       e.g. " + sum.sample);
                        }
                    }
                }
            }
        }
        System.out.printf("honest players against the wall: %d velocity A flags (%d failed judgments) over %d knockbacks;"
                + " NOTE: %d D flags%n",
                totalA, totalFailed, totalKb, totalD);
        // control: no wall, the client that takes no knockback must be flagged
        int caught = 0;
        int runs = 0;
        // moving players here; the still one below
        for (Move m : new Move[]{Move.RUN_IN, Move.RUN_ALONG, Move.BHOP}) {
            for (int[] net : nets) {
                runs++;
                Result r = new VelocityWallSim(Wall.NONE, 0.0, m, 2, 77L + m.ordinal() + net[0], net[0], net[1])
                        .run(60);
                if (r.flag("velocity A") > 0) {
                    caught++;
                } else {
                    System.out.println("       no wall, antiknockback horizontal 0% NOT caught: " + m + " "
                            + net[0] + "ms (failed "
                            + r.failedA + " of " + r.knockbacks + " kb)");
                }
                Result h = new VelocityWallSim(Wall.NONE, 0.0, m, 0, 78L + m.ordinal() + net[0], net[0], net[1])
                        .run(60);
                if (h.flag("velocity A") + h.flag("velocity B") > 0) {
                    failures++;
                    System.out.println("ERROR no wall, honest " + m + " " + net[0] + "ms: " + h.sample);
                }
            }
        }
        boolean ok = caught == runs;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s no wall, antiknockback horizontal 0%%: caught in %d/%d sessions%n",
                ok ? "OK" : "ERROR", caught, runs);
        // a still client that takes no knockback at all sends no position; its window closes at the
        // client's tick ends, in the open and pushed against the wall alike (the knockback lifts: an honest client
        // would have moved)
        int stillCaught = 0;
        int stillRuns = 0;
        for (Wall w : new Wall[]{Wall.NONE, Wall.FULL}) {
            for (int[] net : nets) {
                stillRuns++;
                Result r = new VelocityWallSim(w, 0.0, Move.STILL, 1, 79L + w.ordinal() + net[0], net[0], net[1])
                        .run(60);
                if (r.flag("velocity A") > 0) {
                    stillCaught++;
                } else {
                    System.out.println("       still, antiknockback 0% NOT caught: " + w + " " + net[0] + "ms (failed "
                            + r.failedA + " of " + r.knockbacks + " kb)");
                }
            }
        }
        boolean stillOk = stillCaught == stillRuns;
        if (!stillOk) {
            failures++;
        }
        System.out.printf("%-6s still, antiknockback 0%% (no wall and against the full wall): caught in %d/%d"
                + " sessions%n", stillOk ? "OK" : "ERROR", stillCaught, stillRuns);
        failures += verifyNearWall(nets);
        return failures;
    }
}
