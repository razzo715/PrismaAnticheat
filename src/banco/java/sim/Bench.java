package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.IntFunction;

/**
 * Bench: simulated vanilla client -> network with jitter -> PlayerData,
 * with the main thread sampler running on the server ticks (late
 * relative to the packets, as in reality).
 */
public final class Bench {

    public static boolean TRACE = false;
    /** 0.12.1: server main thread stalls {start ms, duration ms} from the start of the match (usually none). */
    public static long[][] SERVER_STALLS = new long[0][];

    /**
     * 0.12.1: blocks changed by the SERVER (a plugin; a powder snow trap). The server world
     * changes at {@code at} ms from the start; the client receives the change one ping later and applies it at the
     * start of its tick.
     */
    public static final class ServerEdit {
        final long at;
        final int x0, x1, y0, y1, z0, z1;
        final String name;

        public ServerEdit(long at, int x0, int x1, int y0, int y1, int z0, int z1, String name) {
            this.at = at;
            this.x0 = x0;
            this.x1 = x1;
            this.y0 = y0;
            this.y1 = y1;
            this.z0 = z0;
            this.z1 = z1;
            this.name = name;
        }

        void apply(World w, PlayerData data) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        if (name.equals("TOGGLE")) {
                            // the server opens or closes a door, a trapdoor or a gate (a plugin, redstone)
                            for (int[] c : w.toggle(x, y, z)) {
                                if (data != null) {
                                    data.markBlockChange(c[0], c[1], c[2]);
                                }
                            }
                            continue;
                        }
                        w.set(x, y, z, name);
                        if (data != null) {
                            data.markBlockChange(x, y, z); // like the BLOCK_CHANGE that is sent (RotationListener)
                        }
                    }
                }
            }
        }
    }

    public static java.util.List<ServerEdit> SERVER_EDITS = new java.util.ArrayList<>();

    /**
     * what the server sends besides the blocks. {@code tick}: the client tick that applies it (the server
     * sent it one ping earlier). A velocity travels between two PINGs: the client takes it at the start of its tick;
     * a killing one marks the player dead on the server (the death event) and on the client (see Client.dead). A
     * respawn is the RESPAWN packet and the teleport to (x, y, z): the client keeps its keys and its sprint, the new
     * server player is not sprinting until the client sends a sprint change. With any of these the server also
     * sends a PING every tick, as the plugin does (without answers in the last 3 s every push used the wide
     * fallback window); the client answers PINGs and teleports before the movement of the first tick after they
     * reach it. Usually none: the other runs stay as they were.
     */
    public static final class ServerPacket {
        final int tick;
        final boolean respawn;
        final boolean kills;
        final double x, y, z;

        private ServerPacket(int tick, boolean respawn, boolean kills, double x, double y, double z) {
            this.tick = tick;
            this.respawn = respawn;
            this.kills = kills;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public static ServerPacket velocity(int tick, double vx, double vy, double vz, boolean kills) {
            return new ServerPacket(tick, false, kills, vx, vy, vz);
        }

        public static ServerPacket respawn(int tick, double x, double y, double z) {
            return new ServerPacket(tick, true, false, x, y, z);
        }
    }

    public static java.util.List<ServerPacket> SERVER_PACKETS = new java.util.ArrayList<>();

    /** called with the new PlayerData before the first tick (null: none). */
    public static java.util.function.Consumer<PlayerData> DATA_SETUP;

    /** called with the check name of every counted flag, as it happens (null: none). */
    public static java.util.function.Consumer<String> FLAG_HOOK;

    /** Network conditions. */
    public static final class Net {
        final String name;
        final int latency;
        final int jitter;
        final int stallEvery;
        final int stallMs;

        public Net(String name, int latency, int jitter, int stallEvery, int stallMs) {
            this.name = name;
            this.latency = latency;
            this.jitter = jitter;
            this.stallEvery = stallEvery;
            this.stallMs = stallMs;
        }
    }

    /** Cheat: modifies the client after the tick physics (or the packets). */
    public interface Cheat {
        void apply(Client c, Client.Input in, int tick);

        default boolean spoofGround(Client c, int tick) {
            return c.onGround;
        }

        /**
         * 0.12.1: extra positions {x, y, z} to send BEFORE the tick's own one, in the same client tick
         * (a teleport split into small steps). {@code sent} = the last position sent. null = none.
         */
        default double[][] before(Client c, int tick, double[] sent) {
            return null;
        }

        /**
         * 0.12.1: before the client tick, a block that the client changes in ITS world right away: {x, y, z, 0}
         * dug (finished digging), {x, y, z, 1} placed, {x, y, z, 2} dug but the server does NOT break it
         * (break postponed or refused). The packet goes out before the movement; the server processes it
         * {@link #EDIT_DELAY_MS} after arrival and confirms; on confirmation the client restores the server state
         * (with 2 the block reappears and, if the client is inside it, it goes back to where it was when it dug).
         * {x, y, z, 3, nx, ny, nz}: a right click with the main hand on the face (nx, ny, nz) of the cell:
         * the client opens or closes the door, trapdoor or gate in its world before the move (as
         * MultiPlayerGameMode.useItemOn predicts it), the server does the same when it processes the packet.
         * null = nothing.
         */
        default int[] edit(Client c, int tick) {
            return null;
        }

        /** 0.12.1: true = use {@link #edit}: the client plays on a copy of the world, the server changes its own later. */
        default boolean editsWorld() {
            return false;
        }

        /**
         * the solid entities (boats) as the server sees them at server tick {@code serverTick}, boxes
         * {minX, minY, minZ, maxX, maxY, maxZ}: the server counts them every 2 ticks around its accepted position,
         * like the plugin (EntityContact). null = none, the context is left alone. The client's world gets them
         * from the case (it sees them later).
         */
        default double[][] serverSolids(int serverTick) {
            return null;
        }

        /**
         * the mobs that push the client (a strider on the lava), boxes like {@link #serverSolids}: the
         * server counts them as pushers only (nearbyPushers), every 2 ticks, like the plugin. null = none.
         */
        default double[][] serverMobs(int serverTick) {
            return null;
        }

        /**
         * a yaw sent different from the one the client moves with (silent rotation, movement correction).
         * Called before the client tick, with the camera's yaw in {@code c.yaw}. null = vanilla (it moves with its
         * yaw and sends it).
         */
        default Silent silent(Client c, Client.Input in, int tick) {
            return null;
        }
    }

    /** see {@link Cheat#silent}. */
    public static final class Silent {
        /** The yaw sent to the server. */
        public float sent;
        /** true: the client moves with the sent yaw (a correction); false: with the camera's. */
        public boolean moveWithSent;
        /** The keys the client moves with (null: the user's). */
        public Client.Input keys;
        /** true: the key packet declares the keys it moved with; false: the user's. */
        public boolean declareMoved;
    }

    /** 0.12.1: how long until the server has processed a dig or a placement (ms from the packet's arrival). */
    public static long EDIT_DELAY_MS = 100L;
    /** 0.12.1: false = the exact engine does not see the digging/placement packets (as it was before). */
    public static boolean NOTE_EDITS = true;

    public static final class Result {
        public final Map<String, Integer> flags = new LinkedHashMap<>();
        public final Map<String, Integer> aim = new LinkedHashMap<>();
        public final List<String> messages = new ArrayList<>();
        /** 0.12.1: the simulated player (for the exact engine statistics). */
        public PlayerData data;
        /**
         * the VEHICLE_MOVE packets the server received, those nosaddle judges (the exemptions of
         * NoSaddleCheck.onVehicleMove left out), the nosaddle alarms its buffer must give, and at which judged and
         * received packet the first alarm came (-1 = none).
         */
        public int rideMoves, rideJudged, expectedNoSaddle;
        public int firstNoSaddleJudged = -1, firstNoSaddleMove = -1;
        /**
         * the movements in a Riptide window without the server's flag (the window a release opens), the
         * longest run of them, and the fake releases the client sent (Client#cheatFakeRelease).
         */
        public int windowMoves, windowLongest, fakeReleases;
        /**
         * the RELEASE_USE packets the server read so far, and the flags (aim checks aside) raised after
         * the second one: a known limit bounded to the first launch of a run (PhysicsBench.Case#bounded).
         */
        public int releases, flagsAfterFirstRelease;

        int total() {
            int t = 0;
            for (int v : flags.values()) {
                t += v;
            }
            return t;
        }
    }

    private static final class Event {
        final long time;
        final int kind; // 0 = packet, 1 = server tick, 2 = the server sends
        final Packet packet;
        ServerPacket sent;
        /** kind 2, the server mounts, dismounts or teleports the rider */
        Ride.Step step;

        Event(long time, int kind, Packet packet) {
            this.time = time;
            this.kind = kind;
            this.packet = packet;
        }
    }

    private static final class Packet {
        double x, y, z;
        float yaw, pitch;
        boolean onGround;
        boolean collision;
        float forward, strafe;
        boolean jump, sneak, sprinting;
        boolean duplicateBefore;
        boolean gliding;
        /** the client's swimming flag after this tick (the server's own updateSwimming, see ctx) */
        boolean swimming;
        boolean startGlide;
        boolean firework;
        boolean item;
        /** the server sees a slot or hand change before this movement (Client#heldChangeAtUse) */
        boolean heldChange;
        /** 0.12.1: one click with the item, before the movement */
        boolean click;
        /** 0.12.1 (IDLE_PACKETS): no position in this tick (at most the rotation alone), then the tick end */
        boolean idle;
        /** 0.12.1 (IDLE_PACKETS): in the tick without position the rotation changed */
        boolean turned;
        /** 0.12.1 (Cheat.before): extra positions before this one, in the same tick */
        double[][] before;
        /** 0.12.1 (Cheat.edit): dig or placement before the movement, with its sequence number */
        int[] edit;
        int editSeq;
        /** 0.12.1: the client applied the confirmations up to this sequence before this tick (-1 = none) */
        int synced = -1;
        /** the client tick that sent it (the PINGs that reached the client before it are answered first) */
        int tick;
        /** sent seated: the rotation alone (Rot), the keys and the tick end, no position */
        boolean ride;
        /** the VEHICLE_MOVE after the rotation {x, y, z, yaw}, null = none; from a boat or not */
        double[] vehicleMove;
        boolean vehicleBoat;
    }

    /** 0.12.1: a block changed by the client and its confirmation. */
    private static final class EditRec {
        int[] edit;
        int seq;
        double[] snap;
        long serverAt;
        long clientAckAt;
        boolean applied;
    }

    /**
     * 0.12.1: like the vanilla client (LocalPlayer.sendPosition), when standing still it does not send the
     * position: only if it moved more than 2e-4, and every 20 ticks the reminder with the same position (which the
     * server does not count as movement). The rotation travels on its own if it changes; key inputs and tick end
     * always arrive. Off by default: the existing benches send a movement every tick, as before.
     */
    static boolean IDLE_PACKETS = false;

    /**
     * 0.12.1 (26.x): every bench run with a 26.3 client (see run). Not final: a bench can switch it for its own runs
     * (the noslow cases in a lava current) and put it back.
     */
    static boolean V26 = Boolean.getBoolean("bench.v26");
    /**
     * -Dbench.v1211=true: every run with tick end becomes a 1.21.1 client (protocol 767): no key packet and no tick
     * end (the engine tries the keys), a movement packet only when it moved or turned (IDLE_PACKETS), and the
     * server closes the tick on each one (PlayerData.onPacketMove). The client moves with the 1.21.1 rules.
     * Not final: a bench can switch it for its own runs (NoFallBench) and put it back.
     */
    static boolean V1211 = Boolean.getBoolean("bench.v1211");

    /** the server ticks with Levitation or Slow Falling on (see EffectBench); null = none. */
    static java.util.function.IntPredicate VERTICAL_EFFECT;

    /** noclip judges the whole shrunk box of the server's pose, as before the crawling fix (the comparison). */
    static boolean NOCLIP_FULL_BOX;

    /** the server's pose stays standing whatever the client does (the stuck pose of the live flags). */
    static boolean NOCLIP_STANDING;

    /**
     * the player gets on and off minecarts and boats (see MinecartBench); null = never. Seated, the
     * client sends what the vanilla passenger sends: its rotation every tick (Rot, no position), its keys and the
     * tick end, and from a boat it steers the boat's position (VEHICLE_MOVE). From a minecart only a modified
     * client sends it ({@link Ride#cheat}): the server ignores it (getControllingPassenger is null), nosaddle flags
     * it. The server mounts and dismounts with its teleports ({@link Ride.Step}) and samples the vehicle like
     * PrismaPlugin.sampleVehicle and sampleBoat.
     */
    static Ride RIDE;

    static final class Ride {
        /** The rider's feet under the vehicle's position: the passenger attachment 0.1875 - 0.6 (minecart, boat). */
        static final double SEAT_DROP = 0.4125;
        final List<Vehicle> vehicles = new ArrayList<>();
        final List<Step> steps = new ArrayList<>();
        /**
         * 0 = a vanilla client; 1 = it sends VEHICLE_MOVE from a minecart at the minecart's position
         * (EntityControl); 2 = the same, rising 0.1 a tick since the mount (VehicleFly).
         */
        int cheat;
        /** a 26.3 client (protocol 777: no position reply after a teleport confirm) */
        boolean v26;

        /** A vehicle the server moves; the client sees the same path (its interpolation does not matter here). */
        static final class Vehicle {
            final int id;
            final boolean boat;
            /** {x, y, z, yaw} at a tick */
            final IntFunction<double[]> path;

            Vehicle(int id, boolean boat, IntFunction<double[]> path) {
                this.id = id;
                this.boat = boat;
                this.path = path;
            }

            double[] at(int tick) {
                return path.apply(Math.max(0, tick));
            }

            double[] seat(int tick) {
                double[] v = at(tick);
                return new double[]{v[0], v[1] - SEAT_DROP, v[2]};
            }

            /** its bounding box {minX, minY, minZ, maxX, maxY, maxZ} at a tick */
            double[] box(int tick) {
                double[] v = at(tick);
                double half = boat ? BoatClient.HALF : 0.49;
                double height = boat ? BoatClient.HEIGHT : 0.7;
                return new double[]{v[0] - half, v[1], v[2] - half, v[0] + half, v[1] + height, v[2] + half};
            }

            String type() {
                return boat ? "OAK_BOAT" : "MINECART";
            }
        }

        /**
         * The server moves the rider, applied by the client at {@code tick} (sent one latency before, like the
         * ServerPackets): onto {@code vehicle} (its seat), or on foot at {@code to}. {@code via}: one more
         * teleport before it in the same server tick (the dismount of a direct switch, Paper's /tp from a
         * vehicle). {@code shift}: the dismount comes from the client's shift, and Player.rideTick drops the
         * server's sneaking until the client's next key change.
         */
        static final class Step {
            final int tick;
            final Vehicle vehicle;
            final double[] to;
            final double[] via;
            final boolean shift;

            Step(int tick, Vehicle vehicle, double[] to, double[] via, boolean shift) {
                this.tick = tick;
                this.vehicle = vehicle;
                this.to = to;
                this.via = via;
                this.shift = shift;
            }

            /** where the teleport puts the player */
            double[] target() {
                return vehicle != null ? vehicle.seat(tick) : to;
            }
        }

        Vehicle cart(IntFunction<double[]> path) {
            Vehicle v = new Vehicle(1000 + vehicles.size(), false, path);
            vehicles.add(v);
            return v;
        }

        Vehicle boat(double x, double y, double z, float yaw) {
            Vehicle v = new Vehicle(2000 + vehicles.size(), true, t -> new double[]{x, y, z, yaw});
            vehicles.add(v);
            return v;
        }

        /** gets on (from foot, or a direct switch with {@code via} the dismount spot of the old vehicle) */
        Ride mount(int tick, Vehicle vehicle, double[] via) {
            steps.add(new Step(tick, vehicle, null, via, false));
            return this;
        }

        /** gets off at {@code to}: with the shift, or the server's dismount/teleport ({@code via} before it) */
        Ride dismount(int tick, double[] to, double[] via, boolean shift) {
            steps.add(new Step(tick, null, to, via, shift));
            return this;
        }
    }

    public static Result run(World world, double sx, double sy, double sz, int ticks,
                             IntFunction<Client.Input> inputs, IntFunction<Float> yaws,
                             Cheat cheat, Net net, boolean tickEnd, long seed,
                             java.util.function.Consumer<Client> setup,
                             BiConsumer<MovementContext, Integer> contextTweaks) {
        return run(world, sx, sy, sz, ticks, inputs, yaws, cheat, net, tickEnd, seed, setup, contextTweaks, null, null);
    }

    public static Result run(World world, double sx, double sy, double sz, int ticks,
                             IntFunction<Client.Input> inputs, IntFunction<Float> yaws,
                             Cheat cheat, Net net, boolean tickEnd, long seed,
                             java.util.function.Consumer<Client> setup,
                             BiConsumer<MovementContext, Integer> contextTweaks,
                             BiConsumer<Client, Integer> glideScript, IntFunction<Float> pitches) {
        Random random = new Random(seed);
        // 0.12.1: whoever changes blocks plays on a copy: the client changes it right away, the server its world later
        World clientWorld = cheat != null && cheat.editsWorld() || !SERVER_EDITS.isEmpty() ? world.copy() : world;
        Client client = new Client(clientWorld, sx, sy, sz);
        if (setup != null) {
            setup.accept(client);
        }
        // the pushes the server has seen (PhysicsListener learns each level at its first launch)
        dev.prisma.ac.physics.RiptideForce.reset();
        if (client.riptideLevel > 0 && client.riptideKnown) {
            dev.prisma.ac.physics.RiptideForce.learn(client.riptideLevel,
                    dev.prisma.ac.physics.RiptideForce.vanilla(client.riptideLevel));
        }
        PlayerData data = new PlayerData(new UUID(1L, 2L), "bench");
        data.setEntityId(42);
        // the ping the plugin keeps (PrismaPlugin's sync task, from the keepalive): the round trip, the
        // net's latency each way. The engine's ping margins read it (ExactEngine's hold: the Riptide spin pose, a
        // ping late in the client)
        data.setTransactionPing(2 * net.latency);
        if (DATA_SETUP != null) {
            DATA_SETUP.accept(data);
        }
        if ((V26 || RIDE != null && RIDE.v26) && tickEnd) {
            // 0.12.1: -Dbench.v26=true: a 26.3 client (protocol 777) with the 26.2+ physics (legacy runs stay old)
            client.v262 = true;
            data.setClientProtocol(777);
        }
        boolean v1211 = V1211 && tickEnd;
        boolean idlePackets = IDLE_PACKETS || v1211;
        if (v1211) {
            client.v1211 = true;
            data.setClientProtocol(767);
            tickEnd = false;
        }
        if (!client.v262 && !v1211 && (client.riptideLevel > 0 || client.cheatRiptideNoTrident)) {
            // live the client protocol is always known (PacketEvents); without it every launch is uncertain
            data.setClientProtocol(774);
        }
        MovementContext ctx = data.getContext();
        // the platform reads the fast lava of the world (the Nether) on the main thread
        ctx.fastLava = world.fastLavaUnknown ? -1 : world.fastLava ? 1 : 0;
        // Attributes SEEN BY THE SERVER: vanilla. The cheats only change the client;
        // the legit scenarios with effects set them with contextTweaks.
        ctx.attributesKnown = true;
        ctx.attrSpeed = 0.1;
        ctx.attrJump = 0.42;
        ctx.attrGravityMin = 0.08;
        ctx.attrGravityMax = 0.08;
        ctx.attrStep = 0.6;
        ctx.attrSneak = 0.3;

        Result result = new Result();
        Check.testSink = (check, info) -> {
            if (check.getCategory().equals("Aim")) {
                // The rotations of these scenarios are synthetic: the
                // aim checks have their own separate bench.
                result.aim.merge(check.getName(), 1, Integer::sum);
                // movefix reads the movement, not the rotations: its reasons are kept
                if (check.getName().equals("movefix") && result.messages.size() < 12) {
                    result.messages.add(check.getName() + ": " + info);
                }
                return;
            }
            if (check.getName().equals("nosaddle") && result.firstNoSaddleJudged < 0) {
                result.firstNoSaddleJudged = result.rideJudged;
                result.firstNoSaddleMove = result.rideMoves;
            }
            result.flags.merge(check.getName(), 1, Integer::sum);
            if (result.releases > 1) {
                result.flagsAfterFirstRelease++;
            }
            java.util.function.Consumer<String> hook = FLAG_HOOK;
            if (hook != null) {
                hook.accept(check.getName());
            }
            if (result.messages.size() < 12) {
                result.messages.add(check.getName() + ": " + info);
            }
        };

        // --- 1. the client plays and produces the packets ---
        List<Event> events = new ArrayList<>();
        long base = 100_000L;
        long lastArrival = 0L;
        double sentX = sx;
        double sentY = sy;
        double sentZ = sz;
        float sentYaw = Float.NaN;
        float sentPitch = Float.NaN;
        int positionReminder = 0;
        double[] lastSent = {sx, sy, sz};
        // 0.12.1: the blocks changed by the client: {edit, removed boxes, packet arrival}
        List<EditRec> edits = new ArrayList<>();
        int editSeq = 0;
        // the client's vehicle (null = on foot), the boat it steers, the tick it got on
        Ride.Vehicle riding = null;
        BoatClient rideBoat = null;
        int mountTick = 0;
        // the server's Riptide spins {server from, server to, client on, client off} (ms): the server runs
        // TridentItem.releaseUsing on the RELEASE_USE and spins 20 of its ticks; its flag (SetEntityData) reaches the
        // client a ping later. The client tick of the last launch.
        List<long[]> spins = new ArrayList<>();
        int launchTick = -100;
        for (int i = 0; i < ticks; i++) {
            Client.Input in = inputs.apply(i);
            boolean wasGliding = client.gliding;
            int fireworksBefore = client.fireworkTicks;
            if (glideScript != null) {
                glideScript.accept(client, i);
            }
            if (yaws != null) {
                // like a mouse: integer multiples of the quantum (sensitivity 100%)
                float wanted = yaws.apply(i);
                client.yaw = (float) (Math.round(wanted / 0.15) * 0.15);
            }
            if (pitches != null) {
                float wanted = pitches.apply(i);
                client.pitch = (float) (Math.round(wanted / 0.15) * 0.15);
            }
            // 0.12.1: the confirmations that reached the client before this tick: restores the server state
            int synced = -1;
            for (EditRec rec : edits) {
                if (!rec.applied && rec.clientAckAt > 0L && rec.clientAckAt <= base + i * 50L) {
                    rec.applied = true;
                    synced = Math.max(synced, rec.seq);
                    if (rec.edit[3] == 2) {
                        int bx = rec.edit[0];
                        int by = rec.edit[1];
                        int bz = rec.edit[2];
                        clientWorld.block(bx, by, bz, "STONE");
                        double hw = client.width / 2.0;
                        if (client.x - hw < bx + 1 && client.x + hw > bx && client.y < by + 1
                                && client.y + client.height > by && client.z - hw < bz + 1 && client.z + hw > bz) {
                            client.x = rec.snap[0]; // ClientLevel.syncBlockState: where it was when it dug
                            client.y = rec.snap[1];
                            client.z = rec.snap[2];
                        }
                    }
                }
            }
            // 0.12.1: the server changes that reached the client before this tick
            for (ServerEdit se : SERVER_EDITS) {
                if (se.at + net.latency <= i * 50L && se.at + net.latency > (i - 1) * 50L) {
                    se.apply(clientWorld, null);
                }
            }
            // the server packets that reached the client before this tick
            for (ServerPacket sp : SERVER_PACKETS) {
                if (sp.tick != i) {
                    continue;
                }
                if (sp.respawn) {
                    client.respawn(sp.x, sp.y, sp.z);
                } else {
                    client.vx = sp.x;
                    client.vy = sp.y;
                    client.vz = sp.z;
                    client.dead |= sp.kills;
                }
            }
            // the mount, dismount or teleport that reached the client before this tick
            for (Ride.Step st : RIDE != null ? RIDE.steps : List.<Ride.Step>of()) {
                if (st.tick != i) {
                    continue;
                }
                riding = st.vehicle;
                double[] spot = st.target();
                client.respawn(spot[0], spot[1], spot[2]); // Entity.rideTick zeroes the motion, then the teleport
                client.sprinting = false;
                rideBoat = null;
                if (riding != null) {
                    mountTick = i;
                    if (riding.boat) {
                        double[] b = riding.at(i);
                        rideBoat = new BoatClient(clientWorld, b[0], b[1], b[2], (float) b[3]);
                    }
                }
            }
            int[] edit = cheat != null ? cheat.edit(client, i) : null;
            EditRec editRecord = null;
            if (edit != null) {
                if (edit[3] == 1) {
                    clientWorld.block(edit[0], edit[1], edit[2], "STONE");
                } else if (edit[3] == 3) {
                    clientWorld.toggle(edit[0], edit[1], edit[2]);
                } else {
                    clientWorld.remove(edit[0], edit[1], edit[2]);
                }
                editRecord = new EditRec();
                editRecord.edit = edit;
                editRecord.seq = ++editSeq;
                editRecord.snap = new double[]{client.x, client.y, client.z};
                edits.add(editRecord);
            }
            // a silent rotation moves with the camera's yaw or the sent one, with the user's keys or others
            Silent silent = cheat != null ? cheat.silent(client, in, i) : null;
            float camera = client.yaw;
            Client.Input keysMoved = silent != null && silent.keys != null ? silent.keys : in;
            Client.Input declared = silent != null && silent.declareMoved ? keysMoved : in;
            if (silent != null && silent.moveWithSent) {
                client.yaw = silent.sent;
            }
            // the server's spin flag that reached the client before this tick
            client.spinFlag = spinAt(spins, base + i * 50L, 2);
            if (riding == null) {
                client.tick(keysMoved);
            } else {
                // seated the player does not move itself: the vehicle carries it (a boat the client
                // steers: no paddles here, it stays where it is)
                if (rideBoat != null) {
                    rideBoat.tick(false, false, false, false);
                }
                double[] seat = rideBoat != null
                        ? new double[]{rideBoat.x, rideBoat.y - Ride.SEAT_DROP, rideBoat.z} : riding.seat(i);
                client.x = seat[0];
                client.y = seat[1];
                client.z = seat[2];
                client.vx = 0.0;
                client.vy = 0.0;
                client.vz = 0.0;
            }
            float sendYaw = silent != null ? silent.sent : client.yaw;
            if (silent != null) {
                client.yaw = camera;
            }
            if (cheat != null && riding == null) {
                cheat.apply(client, in, i);
            }
            Packet p = new Packet();
            p.tick = i;
            p.edit = edit;
            p.editSeq = editRecord != null ? editRecord.seq : 0;
            p.synced = synced;
            if (cheat != null) {
                p.before = cheat.before(client, i, lastSent.clone());
            }
            lastSent[0] = client.x;
            lastSent[1] = client.y;
            lastSent[2] = client.z;
            p.x = client.x;
            p.y = client.y;
            p.z = client.z;
            if (idlePackets) {
                double mx = client.x - sentX;
                double my = client.y - sentY;
                double mz = client.z - sentZ;
                boolean moved = mx * mx + my * my + mz * mz > 2.0E-4 * 2.0E-4;
                boolean turned = sendYaw != sentYaw || client.pitch != sentPitch;
                sentYaw = sendYaw;
                sentPitch = client.pitch;
                if (moved) {
                    positionReminder = 0;
                    sentX = client.x;
                    sentY = client.y;
                    sentZ = client.z;
                } else {
                    // standing still: at most the rotation; the reminder (same position) is not counted by the server
                    if (++positionReminder >= 20) {
                        positionReminder = 0;
                    }
                    p.idle = true;
                    p.turned = turned;
                }
            }
            p.yaw = sendYaw;
            p.pitch = client.pitch;
            p.onGround = cheat != null ? cheat.spoofGround(client, i) : client.onGround;
            p.collision = client.horizontalCollision;
            p.forward = declared.forward;
            p.strafe = declared.strafe;
            p.jump = declared.jump;
            p.sneak = declared.sneak;
            p.sprinting = client.sprinting;
            p.item = in.item;
            p.heldChange = client.heldChangeThisTick;
            p.click = in.click;
            p.duplicateBefore = in.item && (i % 7 == 3);
            p.gliding = client.gliding;
            p.swimming = client.swimming;
            p.startGlide = client.gliding && !wasGliding;
            p.firework = client.fireworkTicks > fireworksBefore;
            if (riding != null) {
                // the passenger's tick (LocalPlayer.tick): Rot, then VEHICLE_MOVE only if the client
                // is authoritative for the root vehicle (a boat, never a minecart)
                p.ride = true;
                p.idle = false;
                p.onGround = false;
                p.collision = false;
                p.sprinting = false;
                p.before = null;
                if (rideBoat != null) {
                    p.vehicleBoat = true;
                    p.vehicleMove = new double[]{rideBoat.x, rideBoat.y, rideBoat.z, rideBoat.yaw};
                } else if (RIDE.cheat != 0) {
                    double[] v = riding.at(i).clone();
                    if (RIDE.cheat == 2) {
                        v[1] += 0.1 * (i - mountTick);
                    }
                    p.vehicleMove = v;
                }
            }
            long send = base + i * 50L;
            long delay = net.latency + (net.jitter > 0 ? random.nextInt(net.jitter + 1) : 0);
            if (net.stallEvery > 0 && i > 0 && i % net.stallEvery == 0) {
                delay += net.stallMs;
            }
            long arrival = Math.max(lastArrival, send + delay);
            lastArrival = arrival;
            if (riding == null && client.launchedThisTick) {
                // a vanilla launch the server spins too; a cheat's launch the server does not run
                launchTick = i;
                if (client.launchLegit && !client.riptideServerCancels) {
                    long from = serverTickAt(base, arrival);
                    spins.add(new long[]{from, from + 20 * 50L, from + net.latency, from + 20 * 50L + net.latency});
                }
            } else if (riding == null && client.spinEndedThisTick && i - launchTick < 19 && !spins.isEmpty()) {
                // a wall (the packet's horizontalCollision) or a living entity ends the server's spin too,
                // in the tick after the packet
                long[] s = spins.get(spins.size() - 1);
                long to = serverTickAt(base, arrival) + 50L;
                if (to < s[1]) {
                    s[1] = Math.max(s[0] + 50L, to);
                    s[3] = s[1] + net.latency;
                }
            }
            if (editRecord != null) {
                editRecord.serverAt = arrival + EDIT_DELAY_MS; // when the server processes it (and confirms)
                editRecord.clientAckAt = editRecord.serverAt + net.latency; // when the confirmation reaches the client
            }
            events.add(new Event(arrival, 0, p));
        }
        for (ServerPacket sp : SERVER_PACKETS) {
            // sent one ping before the client tick that applies it
            Event sent = new Event(base + sp.tick * 50L - net.latency - 1L, 2, null);
            sent.sent = sp;
            events.add(sent);
        }
        for (Ride.Step st : RIDE != null ? RIDE.steps : List.<Ride.Step>of()) {
            // the same for the server's mounts and dismounts
            Event sent = new Event(base + st.tick * 50L - net.latency - 1L, 2, null);
            sent.step = st;
            events.add(sent);
        }
        long end = lastArrival + 200L;
        for (long t = base + 25L; t < end; t += 50L) {
            // 0.12.1: the stalled server (main thread stopped) does not tick: no world samples
            boolean stalled = false;
            for (long[] stall : SERVER_STALLS) {
                stalled |= t - base >= stall[0] && t - base < stall[0] + stall[1];
            }
            if (!stalled) {
                events.add(new Event(t, 1, null));
            }
        }
        events.sort(Comparator.comparingLong((Event e) -> e.time).thenComparingInt(e -> e.kind));

        // --- 2. the server receives them ---
        // 0.12.1: with the faithful vanilla client the exact engine has its snapshot of the blocks every tick
        BenchBlocks blocks = client.vanilla ? new BenchBlocks(world) : null;
        int nextEdit = 0;
        int nextServerEdit = 0;
        double[] serverPos = {sx, sy, sz};
        Packet lastProcessed = null;
        int windowRun = 0;
        // the snapshot center of the last server tick (WorldSampler's Holds.lastCenter)
        double[] lastCenter = null;
        int serverTick = 0;
        boolean prevSprint = false;
        boolean prevSneak = false;
        boolean fireworkPending = false;
        boolean prevItem = false;
        // after a respawn the new server player is not sprinting until the client sends a sprint change
        boolean sprintLost = false;
        boolean serverCrawl = false; // the server's pose is the crawling one (see serverFits)
        // the height of the server's pose box for noclip, as Player.updatePlayerPose left it
        double serverPose = client.height;
        int teleportIds = 1;
        // sent and not answered yet, in send order: {sent at, id, 1 = teleport}
        java.util.ArrayDeque<long[]> toAnswer = new java.util.ArrayDeque<>();
        // the server's vehicle of the player; on foot after a step, where the server put it (until the
        // next movement); the shift dismount dropped the server's sneaking (Player.rideTick); the tick of the 10
        // in which the main thread samples isInsideVehicle (PrismaPlugin.syncTask); the nosaddle buffer as the
        // check must count it; the boat engine's blocks
        Ride.Vehicle serverVehicle = null;
        double[] ridePin = null;
        boolean shiftLost = false;
        int insidePhase = RIDE != null ? random.nextInt(10) : 0;
        double noSaddleBuffer = 0.0;
        BoatLaps.Blocks boatBlocks = RIDE != null ? new BoatLaps.Blocks(world) : null;
        Packet prevInput = null;
        ctx.elytraWorn = client.elytraWorn; // the Riptide cases run without an elytra
        for (Event e : events) {
            // the load bench's turn (no-op without it): ticks are main thread work, the rest packets
            LoadGate.at(e.time, e.kind == 1 ? LoadGate.MAIN : LoadGate.PACKET);
            Clock.set(e.time);
            // 0.12.1: the server changes (in time order)
            while (nextServerEdit < SERVER_EDITS.size() && base + SERVER_EDITS.get(nextServerEdit).at <= e.time) {
                SERVER_EDITS.get(nextServerEdit++).apply(world, data);
            }
            // 0.12.1: the digs and placements that the server has processed by now (in ITS world)
            while (nextEdit < edits.size() && edits.get(nextEdit).serverAt <= e.time) {
                int[] ed = edits.get(nextEdit++).edit;
                if (ed[3] == 0) {
                    world.remove(ed[0], ed[1], ed[2]);
                } else if (ed[3] == 1) {
                    world.block(ed[0], ed[1], ed[2], "STONE");
                } else if (ed[3] == 3) {
                    // the server opens or closes it too, and sends the BLOCK_CHANGE of each half
                    for (int[] c : world.toggle(ed[0], ed[1], ed[2])) {
                        data.markBlockChange(c[0], c[1], c[2]);
                    }
                }
                // 2: the server keeps the block (break postponed or refused)
            }
            if (e.kind == 2 && e.step != null) {
                // startRiding and Entity.dismountTo teleport the player (absolute position, relative
                // rotation); a direct switch or Paper's /tp from a vehicle sends the dismount first
                Ride.Step st = e.step;
                shiftLost |= st.shift;
                serverVehicle = st.vehicle;
                ridePin = st.vehicle == null ? st.to : null;
                for (double[] t : st.via != null ? new double[][]{st.via, st.target()} : new double[][]{st.target()}) {
                    int id = teleportIds++;
                    data.onTeleportSent(id, t[0], t[1], t[2], false, false, false, 0f, 0f, true, true);
                    toAnswer.addLast(new long[]{e.time, id, 2, Double.doubleToLongBits(t[0]),
                            Double.doubleToLongBits(t[1]), Double.doubleToLongBits(t[2])});
                }
                continue;
            }
            if (e.kind == 2) {
                ServerPacket sp = e.sent;
                if (sp.respawn) {
                    // like RotationListener on RESPAWN, then the teleport to the spawn
                    data.onRespawnPacket(false);
                    data.getTickTape().onRespawn();
                    int id = teleportIds++;
                    data.onTeleportSent(id, sp.x, sp.y, sp.z, false, false, false, 0f, 0f, true, true);
                    toAnswer.addLast(new long[]{e.time, id, 1});
                    sprintLost = true;
                } else {
                    if (sp.kills) {
                        ctx.dead = true; // like WorldListener.onDeath
                    }
                    toAnswer.addLast(new long[]{e.time, ping(data), 0});
                    data.handleServerVelocity(sp.x, sp.y, sp.z);
                    toAnswer.addLast(new long[]{e.time, ping(data), 0});
                }
                continue;
            }
            if (e.kind == 1) {
                LoadGate.part(LoadGate.PART_BENCH); // the server's own work and WorldSampler's emulation
                // server tick: the main thread processes the packets that arrived
                // (the accepted position becomes that of the last one) and THEN
                // the sampler runs.
                // seated, the server's player is where its vehicle carries it (the passenger's position
                // in its packets is dropped); after a step on foot, where the server put it until it moves
                int rideTick = (int) ((e.time - base) / 50L);
                double[] ridePos = RIDE == null ? null
                        : serverVehicle != null ? serverVehicle.seat(rideTick) : ridePin;
                if (ridePos != null) {
                    serverPos = ridePos.clone();
                }
                if (lastProcessed != null) {
                    if (ridePos == null) {
                        serverPos = new double[]{lastProcessed.x, lastProcessed.y, lastProcessed.z};
                    }
                    ctx.sprinting = lastProcessed.sprinting && !sprintLost;
                    ctx.sneaking = lastProcessed.sneak && !shiftLost;
                    ctx.usingItem = lastProcessed.item;
                    double hw = client.width / 2.0;
                    // 0.12.1: Player.isInWater() at the accepted position
                    boolean liquid = world.inWater(serverPos[0] - hw, serverPos[1], serverPos[2] - hw,
                            serverPos[0] + hw, serverPos[1] + client.height, serverPos[2] + hw);
                    // like PrismaPlugin.targetTask, the vertical effects the server gives (Levitation,
                    // Slow Falling) for the checks that leave them out (nofall, clutch, jesus)
                    boolean effect = VERTICAL_EFFECT != null && VERTICAL_EFFECT.test(serverTick);
                    data.updateMovementFlags(false, lastProcessed.gliding, liquid, effect, false);
                    // the server's Player.updatePlayerPose at the accepted position: with the 0.6 box
                    // fitting and the 1.5 one not, the SWIMMING pose (when not even 0.6 fits the pose stays)
                    if (serverFits(world, serverPos, client.width, 0.6)) {
                        serverCrawl = !serverFits(world, serverPos, client.width, 1.5);
                    }
                    // like WorldSampler: the SWIMMING pose out of the water is crawling, not a low pose
                    boolean crawling = serverCrawl && !liquid;
                    if (crawling != ctx.crawling) {
                        ctx.crawling = crawling;
                        ctx.crawlChangedAt = e.time;
                    }
                    // the server's isSwimming; its updateSwimming follows the client's at the accepted
                    // position, so the bench takes the client's flag of the processed packet
                    if (lastProcessed.swimming != ctx.serverSwimming || ctx.serverSwimChangedAt == 0L) {
                        ctx.serverSwimming = lastProcessed.swimming;
                        ctx.serverSwimChangedAt = e.time;
                    }
                    if (lastProcessed.gliding) {
                        ctx.lastGlideAt = e.time;
                    }
                    if (fireworkPending) {
                        ctx.fireworkUntil = e.time + 35 * 50L + 300L;
                        fireworkPending = false;
                    }
                }
                // the server's spin (LivingEntity.autoSpinAttackTicks) and its SPIN_ATTACK pose, where the
                // 0.6 box fits and the player neither swims nor glides (Player.getDesiredPose)
                boolean serverSpin = spinAt(spins, e.time, 0);
                boolean serverSpinPose = serverSpin && lastProcessed != null && !lastProcessed.swimming
                        && !lastProcessed.gliding && serverFits(world, serverPos, client.width, 0.6);
                // the client loop already ran every tick, so client.height is its last pose; the
                // server's box is the one of the pose at the accepted position (WorldSampler reads its bounding box)
                double sampleHeight = serverCrawl || serverSpinPose ? 0.6 : client.spinPose ? 1.8 : client.height;
                sample(world, data, serverPos, client, sampleHeight);
                boolean riptideWide = sampleRiptide(world, ctx, serverPos, client, serverSpin, serverSpinPose,
                        serverTick, e.time, base, sampleHeight) && data.getExactEngine().riptideModel();
                // PrismaPlugin.isInsideBlock reads the server's box: the sampler runs before the
                // connection tick, so its pose is the one updatePlayerPose gave at the position accepted before
                double scale = client.width / 0.6;
                double poseHeight = NOCLIP_STANDING ? 1.8 * scale : serverPose;
                ctx.insideBlock = insideBlock(world, serverPos, client.width, poseHeight, !NOCLIP_FULL_BOX,
                        ctx.noclipCells);
                // the server updates the pose every tick, also without packets (a still 1.21.1 client sends
                // none): standing until the first one
                boolean low = lastProcessed != null && (lastProcessed.gliding || lastProcessed.swimming) || serverSpin;
                boolean crouch = lastProcessed != null && lastProcessed.sneak && !shiftLost;
                double desired = low ? 0.6 * scale : crouch ? 1.5 * scale : 1.8 * scale;
                serverPose = serverPose(world, serverPos, client.width, desired, serverPose);
                if (RIDE != null) {
                    // like PrismaPlugin's target task (sampleVehicle, sampleBoat) and syncTask
                    sampleRide(world, data, serverVehicle, rideTick, boatBlocks, RIDE.vehicles);
                    if ((serverTick + insidePhase) % 10 == 0) {
                        data.setInVehicle(serverVehicle != null);
                    }
                }
                // the entities that only the client collides with (the snapshot has blocks only);
                // and the mobs that push it, in the same region
                double[][] solids = cheat != null ? cheat.serverSolids(serverTick) : null;
                double[][] mobs = cheat != null ? cheat.serverMobs(serverTick) : null;
                if (RIDE != null) {
                    // the vehicles too, like PrismaPlugin's loop (which leaves out only the player, not
                    // its own vehicle): a boat pushes and is solid, a minecart only pushes
                    List<double[]> hardBoxes = new ArrayList<>(solids != null ? List.of(solids) : List.of());
                    List<double[]> pushBoxes = new ArrayList<>(mobs != null ? List.of(mobs) : List.of());
                    for (Ride.Vehicle v : RIDE.vehicles) {
                        (v.boat ? hardBoxes : pushBoxes).add(v.box(rideTick));
                    }
                    solids = hardBoxes.toArray(new double[0][]);
                    mobs = pushBoxes.toArray(new double[0][]);
                }
                if ((solids != null || mobs != null) && serverTick % 2 == 0) {
                    double[] region = dev.prisma.ac.physics.EntityContact.region(serverPos[0], serverPos[1],
                            serverPos[2], serverPos[1] + client.height);
                    int pushers = 0;
                    int hard = 0;
                    for (double[] s : solids != null ? solids : new double[0][]) {
                        boolean touches = dev.prisma.ac.physics.EntityContact.overlaps(region, s);
                        pushers += touches ? 1 : 0;
                        hard += touches ? 1 : 0;
                    }
                    for (double[] s : mobs != null ? mobs : new double[0][]) {
                        pushers += dev.prisma.ac.physics.EntityContact.overlaps(region, s) ? 1 : 0;
                    }
                    ctx.nearbyPushers = pushers;
                    ctx.nearbyHardColliders = hard;
                }
                if (blocks != null) {
                    LoadGate.part(LoadGate.PART_SNAPSHOT);
                    double[] pkt = data.getPacketPosition();
                    double[] center = pkt != null ? pkt : serverPos;
                    double[] last = lastCenter;
                    lastCenter = center.clone();
                    if (riptideWide) {
                        // like WorldSampler, the snapshot grown along the look and the last movement
                        double moveX = last != null ? center[0] - last[0] : 0.0;
                        double moveY = last != null ? center[1] - last[1] : 0.0;
                        double moveZ = last != null ? center[2] - last[2] : 0.0;
                        boolean moved = moveX * moveX + moveY * moveY + moveZ * moveZ < 64.0;
                        float yaw = lastProcessed != null ? lastProcessed.yaw : 0.0F;
                        float pitch = lastProcessed != null ? lastProcessed.pitch : 0.0F;
                        data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.buildRiptide(blocks,
                                center[0], center[1], center[2], yaw, pitch, moved ? moveX : 0.0,
                                moved ? moveY : 0.0, moved ? moveZ : 0.0, e.time, data.getCollisionSnapshot()));
                    } else {
                        data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.build(blocks, center[0],
                                center[1], center[2], e.time, data.getCollisionSnapshot()));
                    }
                    LoadGate.part(LoadGate.PART_BENCH);
                }
                if (contextTweaks != null) {
                    contextTweaks.accept(ctx, serverTick);
                }
                if (!SERVER_PACKETS.isEmpty()) {
                    toAnswer.addLast(new long[]{e.time, ping(data), 0}); // see ServerPacket
                }
                serverTick++;
                continue;
            }
            Packet p = e.packet;
            while (!toAnswer.isEmpty() && toAnswer.peekFirst()[0] + net.latency <= base + p.tick * 50L) {
                // what reached the client before this tick is answered before everything else of it
                long[] a = toAnswer.pollFirst();
                if (a[2] == 2L) {
                    // like RotationListener: the AcceptTeleportation, then (before 26.3) the client's
                    // position reply (handleFlying, with the rotation of this tick)
                    boolean replyFollows = data.getPhysicsProtocol() < PlayerData.PROTOCOL_26_3;
                    if (data.onTeleportConfirm((int) a[1])) {
                        data.getTickTape().onTeleportConfirm(replyFollows);
                    }
                    if (replyFollows) {
                        double tx = Double.longBitsToDouble(a[3]);
                        double ty = Double.longBitsToDouble(a[4]);
                        double tz = Double.longBitsToDouble(a[5]);
                        boolean reply = data.takeTeleportReply();
                        ctx.yaw = p.yaw;
                        ctx.pitch = p.pitch;
                        ctx.yawKnown = true;
                        if (!data.isSamePacketPosition(tx, ty, tz)) {
                            data.countMovePacket(reply);
                            data.rememberPacketPosition(tx, ty, tz);
                            data.handleMovement(ty, tx, tz, false, false);
                        }
                        data.handleRotation(new Vec2f(p.yaw, p.pitch));
                        if (v1211) {
                            data.onPacketMove();
                        }
                    }
                } else if (a[2] == 1L) {
                    if (data.onTeleportConfirm((int) a[1])) {
                        data.getTickTape().onTeleportConfirm();
                    }
                } else {
                    pong(data, (int) a[1]);
                }
            }
            // Key input packet (1.21.2+), before the movement.
            if (tickEnd) {
                ctx.inputForward = p.forward;
                ctx.inputSideways = p.strafe;
                ctx.inputJump = p.jump;
                ctx.inputKnown = true;
                ctx.packetSneaking = p.sneak;
            }
            if (p.sprinting != prevSprint) {
                ctx.packetSprinting = p.sprinting;
                prevSprint = p.sprinting;
                sprintLost = false;
            }
            if (p.sneak != prevSneak) {
                ctx.packetSneaking = p.sneak;
                // like RotationListener (a shift change, from the action or the ViaBackwards input)
                ctx.sneakChanges++;
                prevSneak = p.sneak;
            }
            if (RIDE != null) {
                // the server takes the shift back from the next PLAYER_INPUT (any key change) or,
                // before 1.21.2, from the next shift press
                boolean changed = prevInput != null && (p.sneak != prevInput.sneak || tickEnd
                        && (p.forward != prevInput.forward || p.strafe != prevInput.strafe
                        || p.jump != prevInput.jump || p.sprinting != prevInput.sprinting));
                if (changed) {
                    shiftLost = false;
                }
                prevInput = p;
            }
            if (p.ride) {
                // seated, the vanilla client sends its rotation (Rot, every tick) and its keys; a
                // modified one also the VEHICLE_MOVE of the vehicle (a boat's after its STEER_BOAT)
                boolean reply = data.takeTeleportReply();
                data.countMovePacket(reply);
                ctx.yaw = p.yaw;
                ctx.pitch = p.pitch;
                ctx.yawKnown = true;
                data.handleRotation(new Vec2f(p.yaw, p.pitch));
                if (v1211) {
                    data.onPacketMove();
                }
                if (p.vehicleMove != null) {
                    double[] v = p.vehicleMove;
                    result.rideMoves++;
                    // what NoSaddleCheck.onVehicleMove must do with it (no stick in the bench: never pending)
                    long now = Clock.millis();
                    boolean judged = ctx.vehicleControl == MovementContext.CONTROL_NO
                            && now - ctx.vehicleMountedAt >= 1000L && now - ctx.vehicleControlAt >= 500L
                            && !data.recentlyTeleported();
                    if (judged) {
                        result.rideJudged++;
                        noSaddleBuffer += 1.0;
                        if (noSaddleBuffer > 10.0) {
                            result.expectedNoSaddle++;
                            noSaddleBuffer = 0.0;
                        }
                    } else {
                        noSaddleBuffer = Math.max(0.0, noSaddleBuffer - 0.5);
                    }
                    if (p.vehicleBoat) {
                        // like RotationListener on STEER_BOAT: no paddle turning
                        ctx.paddleLeft = false;
                        ctx.paddleRight = false;
                        ctx.paddleFresh = true;
                    }
                    data.handleVehicleMove(v[0], v[1], v[2], (float) v[3]);
                    ctx.paddleFresh = false;
                }
                if (tickEnd) {
                    data.onTickEnd();
                }
                lastProcessed = p;
                continue;
            }
            if (p.duplicateBefore && lastProcessed != null) {
                // the duplicate before using an item, with the rotation
                // already changed: same position as the last packet
                if (!data.isSamePacketPosition(lastProcessed.x, lastProcessed.y, lastProcessed.z)) {
                    throw new IllegalStateException("wrong remembered position");
                }
                data.handleTickPacket(true);
                data.onUseItemPacket();
            }
            if (p.startGlide) {
                data.onStartGlide();
            }
            if (p.heldChange) {
                data.getExactEngine().onHeldItemMaybeChanged(); // as RotationListener on a slot change
            }
            // 0.12.1: item use starts/ends with its packets, before the movement
            if (p.item != prevItem) {
                data.handlePacketSignal(new dev.prisma.ac.data.PacketSignal(p.item
                        ? dev.prisma.ac.data.PacketSignal.Type.USE : dev.prisma.ac.data.PacketSignal.Type.RELEASE_USE, 0));
                if (p.item) {
                    // like RotationListener on USE_ITEM (the bench's uses are main-hand ones)
                    data.getExactEngine().onUseItem(false);
                } else {
                    result.releases++;
                }
                prevItem = p.item;
            }
            if (p.click) {
                data.handlePacketSignal(new dev.prisma.ac.data.PacketSignal(dev.prisma.ac.data.PacketSignal.Type.USE, 0));
            }
            if (p.firework) {
                fireworkPending = true;
            }
            if (NOTE_EDITS && p.synced >= 0) {
                // 0.12.1: the PING response after the confirmation (before the movement of the tick in which the client applies it)
                data.getExactEngine().clientEdits().syncedForTest(p.synced, e.time);
            }
            if (p.edit != null && NOTE_EDITS) {
                // 0.12.1: like RotationListener: the digging (finished) or placement packet, before the movement
                if (p.edit[3] == 3) {
                    // like RotationListener: a PLAYER_BLOCK_PLACEMENT, a place against the clicked face
                    data.getExactEngine().clientEdits().note(dev.prisma.ac.physics.ClientEdits.PLACE,
                            p.edit[0] + p.edit[4], p.edit[1] + p.edit[5], p.edit[2] + p.edit[6], e.time, p.editSeq);
                    // the bench's clicks are all main-hand clicks
                    data.getExactEngine().clientEdits().note(dev.prisma.ac.physics.ClientEdits.TOGGLE, p.edit[0],
                            p.edit[1], p.edit[2], e.time, p.editSeq);
                } else {
                    data.getExactEngine().clientEdits().note(p.edit[3] == 1 ? dev.prisma.ac.physics.ClientEdits.PLACE
                            : dev.prisma.ac.physics.ClientEdits.BREAK, p.edit[0], p.edit[1], p.edit[2], e.time,
                            p.editSeq);
                }
            }
            if (p.idle) {
                // 0.12.1 (IDLE_PACKETS): like RotationListener, no movement; only the rotation if there is one
                if (p.turned) {
                    ctx.yaw = p.yaw;
                    ctx.pitch = p.pitch;
                    ctx.yawKnown = true;
                    data.countMovePacket();
                    data.handleRotation(new Vec2f(p.yaw, p.pitch));
                    if (v1211) {
                        data.onPacketMove();
                    }
                }
                if (tickEnd) {
                    data.onTickEnd();
                }
                continue;
            }
            ctx.yaw = p.yaw;
            ctx.pitch = p.pitch;
            ctx.yawKnown = true;
            if (p.before != null) {
                // 0.12.1: extra positions in the same tick (no tick end in between, same rotation)
                for (double[] b : p.before) {
                    data.countMovePacket();
                    data.rememberPacketPosition(b[0], b[1], b[2]);
                    data.handleMovement(b[1], b[0], b[2], p.onGround, false);
                }
            }
            data.countMovePacket();
            data.rememberPacketPosition(p.x, p.y, p.z);
            data.handleMovement(p.y, p.x, p.z, p.onGround, v1211 ? false : p.collision);
            // the release window without the server's flag
            if (data.inRiptideWindow() && !ctx.riptiding) {
                result.windowMoves++;
                windowRun++;
                result.windowLongest = Math.max(result.windowLongest, windowRun);
            } else {
                windowRun = 0;
            }
            data.handleRotation(new Vec2f(p.yaw, p.pitch));
            if (tickEnd) {
                data.onTickEnd();
            } else if (v1211) {
                data.onPacketMove();
            }
            if (TRACE && data.getPrediction() != null) {
                dev.prisma.ac.prediction.Prediction pr = data.getPrediction();
                System.out.printf("x=%.3f dxz=%.4f hOff=%.4f t=%d y=%.4f dy=%.4f claim=%s trusted=%s sup=%s lastSup=%d gS=%s gE=%s maxUp=%.4f vOff=%.4f %s%n",
                        p.x, lastProcessed == null ? 0 : Math.hypot(p.x - lastProcessed.x, p.z - lastProcessed.z), pr.getOffset(),
                        e.time, p.y, lastProcessed == null ? 0 : p.y - lastProcessed.y, p.onGround, data.isGroundTrusted(),
                        ctx.supportedByBlock, e.time - ctx.lastSupportedAt, pr.isGroundAtStart(), pr.isGroundAtEnd(),
                        pr.getMaxUp(), pr.getVerticalOffset(), pr.getReason());
            }
            ridePin = null;
            lastProcessed = p;
        }
        Clock.release();
        Check.testSink = null;
        result.data = data;
        result.fakeReleases = client.fakeReleases;
        return result;
    }

    /** the first server tick (base + 25 + 50k) at or after {@code t}: the one that processes what arrived. */
    static long serverTickAt(long base, long t) {
        long k = Math.max(0L, (t - base - 25L + 49L) / 50L);
        return base + 25L + k * 50L;
    }

    /**
     * a spin {server from, server to, client on, client off} holds {@code t}: {@code at} 0 on the
     * server's clock, 2 on the client's.
     */
    static boolean spinAt(List<long[]> spins, long t, int at) {
        for (long[] s : spins) {
            if (s[at] <= t && t < s[at + 1]) {
                return true;
            }
        }
        return false;
    }

    /**
     * like WorldSampler.sampleRiptide (the hands, the rain columns, the living entities near) and
     * PrismaPlugin's target task (isRiptiding, every other tick), plus the server's pose. The bench's weather holds
     * from before the run: settled 100 ticks before its start. The bench's tridents are in the main hand. True when
     * the snapshot must reach the launch (WorldSampler.sampleRiptide).
     */
    static boolean sampleRiptide(World world, MovementContext c, double[] p, Client client, boolean spin,
                                 boolean spinPose, int serverTick, long now, long base, double height) {
        boolean trident = client.riptideLevel > 0 || client.cheatRiptideNoTrident;
        float force = client.riptideLevel > 0 ? dev.prisma.ac.physics.RiptideForce.force(client.riptideLevel) : 0.0F;
        c.riptideHands = c.riptideHands.next(trident, force, trident && client.tridentBreaks, false, 0.0F, false, now);
        int cx = (int) Math.floor(p[0]);
        int cz = (int) Math.floor(p[2]);
        int[] tops = null;
        if (world.raining && c.riptideHands.mayLaunch()) {
            int size = MovementContext.RainGrid.SIZE;
            tops = new int[size * size];
            for (int dx = 0; dx < size; dx++) {
                for (int dz = 0; dz < size; dz++) {
                    tops[dx * size + dz] = world.topMotionBlocking(cx - MovementContext.RainGrid.HALF + dx,
                            cz - MovementContext.RainGrid.HALF + dz);
                }
            }
        }
        c.rain = MovementContext.RainGrid.sample(c.rain, world.raining, false,
                client.serverRainUnsettled ? 0L : base - MovementContext.RainGrid.SETTLE_TICKS * 50L, cx, cz, tops,
                now);
        c.spinPose = spinPose;
        if (serverTick % 2 == 0) {
            c.riptiding = spin;
            c.riptideSamples++; // as the server's sampler, after the flag
        }
        if (c.riptideHands.mayLaunch() || c.riptiding || c.spinPose) {
            double half = client.width / 2.0 + 8.0;
            for (double[] b : client.living) {
                if (b[0] < p[0] + half && b[3] > p[0] - half && b[1] < p[1] + height + 8.0 && b[4] > p[1] - 8.0
                        && b[2] < p[2] + half && b[5] > p[2] - half) {
                    c.livingNearAt = now;
                    break;
                }
            }
        }
        return c.riptiding || c.spinPose || c.riptideHands.mayLaunch()
                && (world.raining || c.inWater || MovementContext.recent(c.lastWaterAt, 1000L));
    }

    /** a PING sent by the server (as VelocitySim does), its id. */
    private static int ping(PlayerData data) {
        int id = data.getTransactions().createForTest();
        data.getTransactions().onPingSent(id);
        data.getBacktrackCheck().onPingSent(Clock.nanos());
        return id;
    }

    /** the client's PONG reaches the server. */
    private static void pong(PlayerData data, int id) {
        long seq = data.getTransactions().onPong(id);
        if (seq >= 0) {
            data.recordPongTick(seq);
            data.getEntityView().onAck(seq);
            data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
        }
    }

    /** Player.canPlayerFitWithinBlocksAndEntitiesWhen at {@code p}: the box deflated by 1e-7 touches no block. */
    static boolean serverFits(World world, double[] p, double width, double h) {
        double half = width / 2.0;
        return !world.collides(p[0] - half + 1.0E-7, p[1] + 1.0E-7, p[2] - half + 1.0E-7, p[0] + half - 1.0E-7,
                p[1] + h - 1.0E-7, p[2] + half - 1.0E-7, p[1], false);
    }

    /**
     * Player.updatePlayerPose at {@code p}, the height of the pose box: where not even the 0.6 one fits
     * the pose stays ({@code held}); else the desired one if it fits, else crouching if it fits, else the crawling
     * (swimming) one. Heights times the scale (width / 0.6).
     */
    static double serverPose(World world, double[] p, double width, double desired, double held) {
        double scale = width / 0.6;
        if (!serverFits(world, p, width, 0.6 * scale)) {
            return held;
        }
        if (serverFits(world, p, width, desired)) {
            return desired;
        }
        return serverFits(world, p, width, 1.5 * scale) ? 1.5 * scale : 0.6 * scale;
    }

    /**
     * PrismaPlugin.isInsideBlock on the test world, for the server's box at {@code p} with that height:
     * NoClipCheck.judgedBox ({@code low}) or, as before the crawling fix, the whole box shrunk by 1/16. The blocks only
     * (the bench's entity boxes are left out), without scaffolding and powder snow.
     *
     * without the cells that changed with the whole box already in them ({@code cells}, NoClipCells).
     * A box belongs to the cell of its low corner; the cell's state is its toggle state, or else its list of boxes
     * (the same Box objects while nothing edits the cell).
     */
    static boolean insideBlock(World world, double[] p, double width, double height, boolean low,
                               dev.prisma.ac.check.movement.NoClipCells cells) {
        double half = width / 2.0;
        double s = dev.prisma.ac.check.movement.NoClipCheck.SHRINK;
        double[] body = {p[0] - half + s, p[1] + s, p[2] - half + s, p[0] + half - s, p[1] + height - s,
                p[2] + half - s};
        double[] b = low
                ? dev.prisma.ac.check.movement.NoClipCheck.judgedBox(p[0] - half, p[1], p[2] - half, p[0] + half,
                p[1] + height, p[2] + half)
                : body;
        // per owner cell: {x, y, z, in the body, in the judged box}; from the layer under the body, whose fences,
        // walls and gates (1.5 high) reach into it, like PrismaPlugin.isInsideBlock
        java.util.Map<java.util.List<Integer>, int[]> owners = new java.util.LinkedHashMap<>();
        for (int x = (int) Math.floor(body[0]); x <= (int) Math.floor(body[3]); x++) {
            for (int y = (int) Math.floor(body[1]) - 1; y <= (int) Math.floor(body[4]); y++) {
                for (int z = (int) Math.floor(body[2]); z <= (int) Math.floor(body[5]); z++) {
                    owners.put(java.util.List.of(x, y, z), new int[]{x, y, z, 0, 0});
                }
            }
        }
        for (World.Box box : world.intersecting(body[0], body[1], body[2], body[3], body[4], body[5])) {
            if (box.name.contains("SCAFFOLDING") || box.name.contains("POWDER_SNOW") || box.name.endsWith("BOAT")) {
                continue;
            }
            int x = (int) Math.floor(box.minX);
            int y = (int) Math.floor(box.minY);
            int z = (int) Math.floor(box.minZ);
            int[] o = owners.computeIfAbsent(java.util.List.of(x, y, z), k -> new int[]{x, y, z, 0, 0});
            o[3] = 1;
            if (box.intersects(b[0], b[1], b[2], b[3], b[4], b[5])) {
                o[4] = 1;
            }
        }
        boolean inside = false;
        cells.begin(world);
        for (int[] o : owners.values()) {
            String toggle = world.toggleAt(o[0], o[1], o[2]);
            Object token = toggle != null ? toggle : world.inCell(o[0], o[1], o[2]);
            if (!cells.held(o[0], o[1], o[2], token, o[3] == 1) && o[4] == 1) {
                inside = true;
            }
        }
        cells.end();
        return inside;
    }

    /** The main thread sampler, on the test world. */
    /**
     * like PrismaPlugin.sampleVehicle and sampleBoat (main thread, every tick): the vehicle the server
     * has the player on, who controls it, and for a boat the blocks under it and the other vehicles close to it.
     */
    static void sampleRide(World world, PlayerData data, Ride.Vehicle v, int tick, BoatLaps.Blocks blocks,
                           List<Ride.Vehicle> all) {
        MovementContext c = data.getContext();
        long now = Clock.millis();
        if (v == null) {
            c.inBoat = false;
            c.vehicleSupported = true;
            c.vehicleId = -1;
            c.vehicleControl = MovementContext.CONTROL_UNKNOWN;
            c.vehicleStickSlots = 0;
            c.vehicleGround = "";
        } else {
            if (c.vehicleId != v.id) {
                c.vehicleMountedAt = now;
            }
            c.vehicleId = v.id;
            c.lastVehicleAt = now;
            c.vehicleTypeName = v.type();
            if (v.boat) {
                c.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti", "the front seat");
                c.vehicleControl = MovementContext.CONTROL_YES;
                c.vehicleControlAt = now;
            } else {
                c.vehicleMissing = dev.prisma.ac.gui.Lang.t("controllo (i carrelli non si guidano)",
                        "control (minecarts cannot be steered)");
                c.vehicleControl = MovementContext.CONTROL_NO;
            }
            c.vehicleStickSlots = 0;
            if (!v.boat) {
                c.inBoat = false;
                c.vehicleSupported = true;
                c.vehicleGround = "";
            } else {
                double[] box = v.box(tick);
                c.inBoat = true;
                c.vehicleY = v.at(tick)[1];
                double[] xs = {box[0] + 0.01, (box[0] + box[3]) / 2, box[3] - 0.01};
                double[] zs = {box[2] + 0.01, (box[2] + box[5]) / 2, box[5] - 0.01};
                String ground = "";
                boolean supported = false;
                boolean water = false;
                for (double x : xs) {
                    for (double z : zs) {
                        int bx = (int) Math.floor(x);
                        int bz = (int) Math.floor(z);
                        int by = (int) Math.floor(box[1] - 0.05);
                        if (x == xs[1] && z == zs[1]) {
                            ground = world.cellName(bx, by, bz);
                        }
                        if (world.collidesBlocks(bx + 0.001, by + 0.001, bz + 0.001, bx + 0.999, by + 0.999,
                                bz + 0.999)) {
                            supported = true;
                        }
                        for (double dy : new double[]{0.1, -0.3, -0.6}) {
                            water |= world.isWater(bx, (int) Math.floor(box[1] + dy), bz);
                        }
                    }
                }
                c.vehicleGround = ground;
                c.vehicleSupported = supported || water;
                if (supported) {
                    c.vehicleSupportedAt = now;
                }
                if (water) {
                    c.vehicleWaterAt = now;
                }
            }
        }
        dev.prisma.ac.check.movement.BoatPhysicsCheck boat = data.getBoatPhysicsCheck();
        double[] range = boat.range();
        if (range != null) {
            boolean disturbed = v == null;
            for (Ride.Vehicle o : all) {
                disturbed |= v != null && o != v && dev.prisma.ac.physics.EntityContact.overlaps(range, o.box(tick));
            }
            boat.sample(v == null ? null : blocks, disturbed);
        }
    }

    static void sample(World world, PlayerData data, double[] serverPos, Client client) {
        sample(world, data, serverPos, client, client.height);
    }

    /** The main thread sampler, with the height of the server's box ({@code height}). */
    static void sample(World world, PlayerData data, double[] serverPos, Client client, double height) {
        MovementContext c = data.getContext();
        long now = Clock.millis();
        List<double[]> positions = new ArrayList<>();
        positions.add(new double[]{serverPos[0], serverPos[1], serverPos[2], now});
        positions.addAll(data.drainRecentPositions());
        double[] pkt = data.getPacketPosition();
        if (pkt != null) {
            positions.add(new double[]{pkt[0], pkt[1], pkt[2], now});
        }
        LoadGate.samplePositions += positions.size(); // positions the sampler looks at
        long supportedAt = 0L;
        boolean supported = false;
        double fMin = Double.MAX_VALUE;
        double fMax = 0.0;
        boolean ceiling = false;
        boolean wall = false;
        boolean water = false;
        boolean web = false;
        // 0.12.1 (physics phase 2): like WorldSampler.scanBody / scanBelow
        boolean lava = false;
        boolean climbable = false;
        boolean berry = false;
        boolean powder = false;
        boolean honey = false;
        boolean bounce = false;
        boolean soul = false;
        boolean soft = false;
        boolean bubble = false; // like WorldSampler.scanBody
        // 0.12.1: like WorldSampler.support, 1e-7 (vanilla stays standing on the edge with less than 1 mm)
        double h = client.width / 2.0 - 1.0e-7;
        for (double[] p : positions) {
            // 0.12.1: water like WorldSampler.scanBody (cells inside the bounding box, as tall as the server's)
            for (int bx = (int) Math.floor(p[0] - h); bx <= (int) Math.floor(p[0] + h); bx++) {
                for (int by = (int) Math.floor(p[1] + 0.001); by <= (int) Math.floor(p[1] + height - 0.001); by++) {
                    for (int bz = (int) Math.floor(p[2] - h); bz <= (int) Math.floor(p[2] + h); bz++) {
                        water |= world.isWater(bx, by, bz);
                        web |= world.isWeb(bx, by, bz);
                        lava |= world.isLava(bx, by, bz);
                        String name = world.cellName(bx, by, bz);
                        berry |= name.equals("SWEET_BERRY_BUSH");
                        powder |= name.equals("POWDER_SNOW");
                        honey |= name.equals("HONEY_BLOCK");
                        bubble |= name.equals("BUBBLE_COLUMN");
                    }
                }
            }
            String feetName = world.cellName((int) Math.floor(p[0]), (int) Math.floor(p[1]), (int) Math.floor(p[2]));
            climbable |= feetName.equals("LADDER") || feetName.equals("VINE") || feetName.equals("SCAFFOLDING");
            double hb = client.width / 2.0 - 0.001;
            for (double ox : new double[]{-hb, hb}) {
                for (double oz : new double[]{-hb, hb}) {
                    for (double oy : new double[]{0.2, 0.5}) {
                        String below = world.cellName((int) Math.floor(p[0] + ox), (int) Math.floor(p[1] - oy),
                                (int) Math.floor(p[2] + oz));
                        bounce |= below.equals("SLIME_BLOCK") || below.endsWith("_BED") || below.equals("HONEY_BLOCK");
                        soul |= below.equals("SOUL_SAND") || below.equals("SOUL_SOIL");
                    }
                }
            }
            // like WorldSampler.support, scaffolding apart: a "soft" support when its top is at the feet
            if (world.collidesBlocks(p[0] - h, p[1] - 0.05, p[2] - h, p[0] + h, p[1] + 1.0e-3, p[2] + h)) {
                supported = true;
                supportedAt = Math.max(supportedAt, (long) p[3]);
            } else if (world.scaffoldTopIn(p[0] - h, p[1] - 0.05, p[2] - h, p[0] + h, p[1] + 2.0e-3, p[2] + h)) {
                supported = true;
                soft = true;
                supportedAt = Math.max(supportedAt, (long) p[3]);
            }
            double[][] pts = {{0, 0}, {-h, -h}, {-h, h}, {h, -h}, {h, h}};
            for (double[] o : pts) {
                double f = Client.friction(world.nameAt(p[0] + o[0], p[1] - 0.500001, p[2] + o[1]));
                fMin = Math.min(fMin, f);
                fMax = Math.max(fMax, f);
            }
            if (world.collides(p[0] - h, p[1] + height, p[2] - h, p[0] + h, p[1] + height + 1.3, p[2] + h)) {
                ceiling = true;
            }
            double half = client.width / 2.0;
            if (world.collides(p[0] + half, p[1] + 0.01, p[2] - half + 0.01, p[0] + half + 0.06, p[1] + height - 0.01, p[2] + half - 0.01)
                    || world.collides(p[0] - half - 0.06, p[1] + 0.01, p[2] - half + 0.01, p[0] - half, p[1] + height - 0.01, p[2] + half - 0.01)
                    || world.collides(p[0] - half + 0.01, p[1] + 0.01, p[2] + half, p[0] + half - 0.01, p[1] + height - 0.01, p[2] + half + 0.06)
                    || world.collides(p[0] - half + 0.01, p[1] + 0.01, p[2] - half - 0.06, p[0] + half - 0.01, p[1] + height - 0.01, p[2] - half)) {
                wall = true;
            }
        }
        c.supportedByBlock = supported;
        if (supported && supportedAt > c.lastSupportedAt) {
            c.lastSupportedAt = supportedAt;
        }
        if (soft) {
            c.lastSoftSupportAt = now;
        }
        c.frictionMin = fMin;
        c.frictionMax = fMax;
        if (water) {
            c.lastWaterAt = now;
        }
        if (lava) {
            c.lastLavaAt = now;
        }
        if (climbable) {
            c.lastClimbableAt = now;
        }
        c.onClimbable = climbable;
        c.inBerryBush = berry;
        if (berry) {
            c.lastBerryBushAt = now;
        }
        c.inPowderSnow = powder;
        if (powder) {
            c.lastPowderSnowAt = now;
        }
        if (honey) {
            c.lastHoneyAt = now;
        }
        if (bounce) {
            c.lastBounceAt = now;
        }
        if (soul) {
            c.lastSoulSandAt = now;
        }
        c.inBubbleColumn = bubble;
        if (bubble) {
            c.lastBubbleAt = now;
        }
        // 0.12.1: cobwebs like WorldSampler (inWeb and the last time seen)
        c.inWeb = web;
        if (web) {
            c.lastWebAt = now;
        }
        String feet = world.nameAt(serverPos[0], serverPos[1], serverPos[2]);
        String eyes = world.nameAt(serverPos[0], serverPos[1] + height * 0.9, serverPos[2]);
        c.inWater = feet.equals("WATER") || eyes.equals("WATER");
        String waterBelow = world.nameAt(serverPos[0], serverPos[1] - 0.1, serverPos[2]);
        c.waterBelow = waterBelow.equals("WATER") || waterBelow.equals("BUBBLE_COLUMN"); // as WorldSampler
        c.sampledAt = now;
        c.blockBelowName = world.nameAt(serverPos[0], serverPos[1] - 0.1, serverPos[2]);
        // 0.12.1: the special blocks map while the packets are silent (like WorldSampler)
        dev.prisma.ac.data.NearbySpecials.maintain(c, data.millisSinceMove(), serverPos[0], serverPos[1], serverPos[2],
                now, (x, y, z) -> world.isWater(x, y, z)
                        || dev.prisma.ac.data.NearbySpecials.specialName(world.nameAt(x + 0.5, y + 0.5, z + 0.5)));
        if (ceiling) {
            c.ceilingAt = now;
        }
        if (wall) {
            c.lastWallAt = now;
        }
    }
}
