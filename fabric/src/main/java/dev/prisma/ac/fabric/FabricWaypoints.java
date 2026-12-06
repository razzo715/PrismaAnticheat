package dev.prisma.ac.fabric;

import dev.prisma.ac.esp.LocatorBarDirection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.waypoints.TrackedWaypoint;
import net.minecraft.world.waypoints.Waypoint;
import net.minecraft.world.waypoints.WaypointTransmitter;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * the locator bar on Fabric. Vanilla decides every waypoint in {@code ServerWaypointManager}
 * ({@code createConnection} and {@code updateConnection}) with no visibility check, so a vanished staffer and a player
 * hidden by the anti-ESP kept their exact block there. Three parts, as on Paper:
 * <ul>
 *   <li>The decision (ServerWaypointManager mixin): {@link #ignores} where Paper asks canSee. The server makes no
 *       connection for such a pair, and closes the one it has at its next update.</li>
 *   <li>The net on the way out (Connection mixin, {@link #outgoing}): of a vanished player only a removal goes out; a
 *       hidden player's server packets are dropped, whatever their kind.</li>
 *   <li>Our direction for hidden players ({@link #send}): the same azimuth waypoint as on Paper, built with
 *       vanilla's own packet (no PacketEvents), and the only waypoint packet the net lets through for them.</li>
 * </ul>
 */
public final class FabricWaypoints {

    /** The waypoint packet this thread is sending for us: the net lets exactly that object through. */
    private static final ThreadLocal<Packet<?>> OWN = new ThreadLocal<>();

    /** The packet's operations (its enum is private), read off packets made by vanilla's own factories. */
    private static final Object TRACK = ClientboundTrackedWaypointPacket
            .addWaypointAzimuth(new UUID(0L, 0L), new Waypoint.Icon(), 0.0f).operation();
    private static final Object UPDATE = ClientboundTrackedWaypointPacket
            .updateWaypointAzimuth(new UUID(0L, 0L), new Waypoint.Icon(), 0.0f).operation();
    /** The packet's public constructor (operation, waypoint), for an update that must go out as a track. */
    private static final MethodHandle MAKE = constructor();

    /** Implemented by the ServerWaypointManager mixin. */
    public interface Access {
        /** Vanilla's decision for one pair, now: a connection made (TRACK), kept, or closed (UNTRACK). */
        void prisma$createConnection(ServerPlayer receiver, WaypointTransmitter source);
    }

    private FabricWaypoints() {
    }

    /**
     * From the ServerWaypointManager mixin, main thread: does the server leave out the waypoint of {@code source} for
     * {@code receiver}, the player looking at the locator bar? It runs for every connection at every block change, so
     * only constant-time lookups: the vanished set, then the receiver's anti-ESP track of that entity id.
     */
    public static boolean ignores(ServerPlayer receiver, WaypointTransmitter source) {
        PrismaFabric mod = PrismaFabric.get();
        if (mod == null || !(source instanceof LivingEntity living) || living == receiver) {
            return false;
        }
        return LocatorBarDirection.ignores(receiver, living, SIGHT);
    }

    /** The vanished set and the receiver's anti-ESP track of the entity id, asked for (receiver, source). */
    private static final LocatorBarDirection.Sight<ServerPlayer, LivingEntity> SIGHT = new LocatorBarDirection.Sight<>() {
        @Override
        public boolean vanished(ServerPlayer receiver, LivingEntity source) {
            FabricVanish vanish = PrismaFabric.get().vanish();
            return source instanceof ServerPlayer player && vanish != null && vanish.hiddenFrom(receiver, player);
        }

        @Override
        public boolean hidden(ServerPlayer receiver, LivingEntity source) {
            return PrismaFabric.get().visibility().hides(receiver, source);
        }
    };

    /**
     * Vanilla's decision for one pair, made now instead of at the next block change: after a hide it closes the
     * server's connection, after a show it makes a new one. Only for a source the manager tracks (one transmitting);
     * for any other the server has no connection to close or make. Main thread.
     */
    static void decide(ServerPlayer receiver, LivingEntity source) {
        if (!(receiver.level() instanceof ServerLevel level) || source.level() != level || source.isRemoved()) {
            return;
        }
        ServerWaypointManager manager = level.getWaypointManager();
        if (manager.transmitters().contains(source)) {
            ((Access) manager).prisma$createConnection(receiver, source);
        }
    }

    /** All the server's connections of {@code source}, decided again now (vanish on and off). Main thread. */
    static void decideAll(ServerPlayer source) {
        if (source.level() instanceof ServerLevel level) {
            level.getWaypointManager().updateWaypoint(source);
        }
    }

    /**
     * Vanilla's rules for a dot of {@code source} on {@code receiver}'s locator bar, without the hiding itself: the
     * gamerule, the transmit and receive range (crouching, invisibility, a carved pumpkin or a mob head), spectators
     * and passengers. On Fabric the server's own check has no visibility test, so it is called as it is.
     */
    static boolean vanillaShows(ServerPlayer receiver, LivingEntity source) {
        return receiver.level() instanceof ServerLevel level && source.level() == level && source.isAlive()
                && level.getGameRules().get(GameRules.LOCATOR_BAR)
                && source.isTransmittingWaypoint()
                && !WaypointTransmitter.doesSourceIgnoreReceiver(source, receiver);
    }

    /** Our waypoint for {@code target} on {@code viewer}'s locator bar: only a direction, or its removal. */
    static void send(ServerPlayer viewer, LivingEntity target, LocatorBarDirection.Op op, float angle) {
        UUID id = target.getUUID();
        ClientboundTrackedWaypointPacket packet = switch (op) {
            case TRACK -> ClientboundTrackedWaypointPacket.addWaypointAzimuth(id,
                    target.waypointIcon().cloneAndAssignStyle(target), angle);
            case UPDATE -> ClientboundTrackedWaypointPacket.updateWaypointAzimuth(id,
                    target.waypointIcon().cloneAndAssignStyle(target), angle);
            case UNTRACK -> ClientboundTrackedWaypointPacket.removeWaypoint(id);
            case NONE -> null;
        };
        if (packet != null) {
            sendOwn(viewer, packet);
        }
    }

    private static void sendOwn(ServerPlayer viewer, Packet<?> packet) {
        Packet<?> before = OWN.get();
        OWN.set(packet);
        try {
            viewer.connection.send(packet);
        } finally {
            OWN.set(before);
        }
    }

    /** From the Connection mixin: a packet this thread is sending for us passes as it is. */
    public static boolean own(Packet<?> packet) {
        return OWN.get() == packet;
    }

    /** From the Connection mixin: {@code replacement} goes out instead of a packet, as ours (not judged again). */
    public static void asOwn(Packet<?> replacement, Runnable send) {
        Packet<?> before = OWN.get();
        OWN.set(replacement);
        try {
            send.run();
        } finally {
            OWN.set(before);
        }
    }

    /**
     * From the Connection mixin, for a waypoint packet or a bundle going to {@code viewer}: the packet itself (send
     * it), null (drop it) or the packet to send instead. Any thread: the sets read here are concurrent.
     */
    public static Packet<?> outgoing(ServerPlayer viewer, Packet<?> packet) {
        if (packet instanceof ClientboundTrackedWaypointPacket waypoint) {
            return judge(viewer, waypoint);
        }
        if (packet instanceof ClientboundBundlePacket bundle) {
            List<Packet<? super ClientGamePacketListener>> kept = new ArrayList<>();
            boolean changed = false;
            for (Packet<? super ClientGamePacketListener> inner : bundle.subPackets()) {
                Packet<? super ClientGamePacketListener> out = inner instanceof ClientboundTrackedWaypointPacket w
                        ? judge(viewer, w) : inner;
                changed |= out != inner;
                if (out != null) {
                    kept.add(out);
                }
            }
            return changed ? new ClientboundBundlePacket(kept) : packet;
        }
        return packet;
    }

    private static ClientboundTrackedWaypointPacket judge(ServerPlayer viewer, ClientboundTrackedWaypointPacket packet) {
        PrismaFabric mod = PrismaFabric.get();
        if (mod == null || packet.waypoint() == null) {
            return packet;
        }
        Optional<UUID> id = packet.waypoint().id().left();
        if (id.isEmpty()) {
            return packet; // a named waypoint, not an entity's
        }
        UUID target = id.get();
        Object operation = packet.operation();
        LocatorBarDirection.Op op = operation == TRACK ? LocatorBarDirection.Op.TRACK
                : operation == UPDATE ? LocatorBarDirection.Op.UPDATE : LocatorBarDirection.Op.UNTRACK;
        boolean vanished = mod.vanish() != null && mod.vanish().hiddenFrom(viewer.getUUID(), target);
        return switch (mod.visibility().waypoints().onServer(viewer.getUUID(), target, op, vanished)) {
            case DROP -> null;
            case AS_TRACK -> asTrack(packet);
            case PASS -> packet;
        };
    }

    /**
     * The same waypoint with the operation TRACK, nothing else changed. On Fabric it is not expected: the server's
     * connection is closed at the hide and none is made while hidden, so its first packet after a show is a TRACK.
     */
    private static ClientboundTrackedWaypointPacket asTrack(ClientboundTrackedWaypointPacket packet) {
        if (MAKE == null) {
            return packet;
        }
        try {
            return (ClientboundTrackedWaypointPacket) MAKE.invoke(TRACK, packet.waypoint());
        } catch (Throwable unexpected) {
            return packet;
        }
    }

    private static MethodHandle constructor() {
        try {
            return MethodHandles.publicLookup().findConstructor(ClientboundTrackedWaypointPacket.class,
                    MethodType.methodType(void.class, TRACK.getClass(), TrackedWaypoint.class));
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }
}
