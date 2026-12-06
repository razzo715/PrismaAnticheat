package dev.prisma.ac.listener;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;

import java.util.UUID;

/**
 * v8.2: the positions of the other players sent to each client, to
 * reconstruct where it sees them (see ClientEntityView and the triggerbot check).
 *
 * MONITOR priority: only what REALLY goes out is recorded. A packet
 * cancelled by another plugin (vanish, for example, cancels the spawn
 * of staff) does not reach the client and must not end up in its view.
 *
 * The order on the wire is read from the number of the last PING sent: packets
 * go through all the listeners one at a time, so when one arrives here the
 * previous PING has already been counted.
 */
public final class EntityTrackListener extends PacketListenerAbstract {

    private final DataManager dataManager;

    /**
     * 0.12: mobs were tracked only if they appeared within 32 blocks, and were forgotten beyond 48: a zombie
     * coming from far away NEVER entered the replica (the server sends the SPAWN when the entity enters the
     * tracking range, usually 48-96 blocks), and the checks against mobs stayed mute. 0.12.1: all of them are
     * tracked; those beyond ClientEntityView.ACTIVE_RANGE sleep (no per-tick cost).
     */

    /** 0.12: living entity (mob, villager, armor stand): it can be hit and the client interpolates it. */
    static boolean isLiving(com.github.retrooper.packetevents.protocol.entity.type.EntityType type) {
        try {
            return type != null && com.github.retrooper.packetevents.protocol.entity.type.EntityTypes
                    .isTypeInstanceOf(type, com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.LIVINGENTITY);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public EntityTrackListener(DataManager dataManager) {
        super(PacketListenerPriority.MONITOR);
        this.dataManager = dataManager;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) {
            return;
        }
        UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        if (trackState(event, uuid)) {
            return;
        }
        trackEntity(event, uuid);
    }

    /**
     * 0.12.1: UPDATE_ATTRIBUTES, ENTITY_EFFECT and REMOVE_ENTITY_EFFECT about the player itself. The moment they
     * really go out and a PING right behind them tell when the client has the new values (StateSync): the
     * sampler's held values (speed, jump, gravity...) last exactly that long instead of ping + 300 ms.
     *
     * @return true if the packet was one of these (handled here).
     */
    boolean trackState(PacketSendEvent event, UUID uuid) {
        PacketTypeCommon type = event.getPacketType();
        if (type != PacketType.Play.Server.UPDATE_ATTRIBUTES
                && type != PacketType.Play.Server.ENTITY_EFFECT
                && type != PacketType.Play.Server.REMOVE_ENTITY_EFFECT) {
            return false;
        }
        PlayerData data = dataManager.get(uuid);
        if (data == null) {
            return true;
        }
        int entityId;
        try {
            if (type == PacketType.Play.Server.UPDATE_ATTRIBUTES) {
                entityId = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerUpdateAttributes(event).getEntityId();
            } else if (type == PacketType.Play.Server.ENTITY_EFFECT) {
                entityId = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerEntityEffect(event).getEntityId();
            } else {
                entityId = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerRemoveEntityEffect(event).getEntityId();
            }
        } catch (Throwable unreadable) {
            return true; // unknown format: the held values fall back to time
        }
        if (entityId != data.getEntityId()) {
            return true;
        }
        dev.prisma.ac.data.TransactionTracker tx = data.getTransactions();
        data.getStateSync().onStateSent(dev.prisma.ac.util.Clock.millis(), tx.lastSentSeq());
        // a PING right behind it: its answer says the client has applied the change
        event.getTasksAfterSend().add(() -> {
            try {
                tx.send();
            } catch (Throwable ignored) {
                // channel closed: the next tick's PING does the same
            }
        });
        return true;
    }

    /**
     * v8.2: SPAWN, DESTROY, relative moves, teleports and
     * syncs of the PLAYERS sent to this client.
     *
     * @return true if the packet was one of these (already handled).
     */
    boolean trackEntity(PacketSendEvent event, UUID uuid) {
        PacketTypeCommon type = event.getPacketType();
        if (type != PacketType.Play.Server.SPAWN_ENTITY
                && type != PacketType.Play.Server.DESTROY_ENTITIES
                && type != PacketType.Play.Server.ENTITY_RELATIVE_MOVE
                && type != PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION
                && type != PacketType.Play.Server.ENTITY_TELEPORT
                && type != PacketType.Play.Server.ENTITY_POSITION_SYNC
                && type != PacketType.Play.Server.SET_PASSENGERS
                && type != PacketType.Play.Server.CHUNK_DATA
                && type != PacketType.Play.Server.CHUNK_BATCH_BEGIN
                && type != PacketType.Play.Server.MAP_CHUNK_BULK) {
            return false;
        }
        PlayerData data = dataManager.get(uuid);
        if (data == null) {
            return true;
        }
        dev.prisma.ac.data.ClientEntityView view = data.getEntityView();
        long seq = data.getTransactions().lastSentSeq();
        try {
            if (type == PacketType.Play.Server.CHUNK_DATA || type == PacketType.Play.Server.CHUNK_BATCH_BEGIN
                    || type == PacketType.Play.Server.MAP_CHUNK_BULK) {
                // v9.2: chunks are heavy and slow down everything that arrives
                // after them: backtrack B does not judge the delay at those moments.
                data.getBacktrackCheck().onHeavyInbound(dev.prisma.ac.util.Clock.millis());
            } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity spawn =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity(event);
                com.github.retrooper.packetevents.protocol.entity.type.EntityType entityType = spawn.getEntityType();
                boolean player = entityType == com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.PLAYER;
                if (player) {
                    com.github.retrooper.packetevents.util.Vector3d pos = spawn.getPosition();
                    view.onSpawn(spawn.getEntityId(), pos.getX(), pos.getY(), pos.getZ(), seq, true);
                } else if (isLiving(entityType)) {
                    // 0.12: mobs too (a killaura on zombies was invisible to
                    // lockpoint, reaction and hitbox). 0.12.1: at any distance.
                    com.github.retrooper.packetevents.util.Vector3d pos = spawn.getPosition();
                    view.onSpawn(spawn.getEntityId(), pos.getX(), pos.getY(), pos.getZ(), seq, false);
                }
                // 0.12 (autocrystal): which ids the client knows, and the crystals.
                data.getAutoCrystalCheck().onEntitySpawn(spawn.getEntityId());
                // 0.12.1: all of the client's entities, of any type (hits on nonexistent ids)
                data.getSeenEntities().onSpawn(spawn.getEntityId(),
                        entityType == com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.ENDER_DRAGON);
                // 0.12.1: vehicleonehit (which ids are boats and minecarts)
                data.getVehicleOneHitCheck().onEntitySpawn(spawn.getEntityId(),
                        entityType == null ? null : entityType.getName().getKey());
                if (spawn.getEntityType() == com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.END_CRYSTAL) {
                    com.github.retrooper.packetevents.util.Vector3d pos = spawn.getPosition();
                    data.getAutoCrystalCheck().onCrystalSpawn(spawn.getEntityId(), pos.getX(), pos.getY(), pos.getZ());
                    // A PING right AFTER the spawn: a hit sent while
                    // the client was reading the spawn arrives before its PONG, in the
                    // same tick (autocrystal C).
                    final com.github.retrooper.packetevents.protocol.player.User user = event.getUser();
                    event.getTasksAfterSend().add(() -> {
                        try {
                            data.getTransactions().send();
                            user.flushPackets();
                        } catch (Throwable ignored) {
                            // channel closed: no PING
                        }
                    });
                }
            } else if (type == PacketType.Play.Server.SET_PASSENGERS) {
                // Whoever gets on a vehicle no longer receives positions of their own: the
                // client moves them with the vehicle. Out of view until the
                // server sends an absolute position again (on dismount).
                int[] riders = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerSetPassengers(event).getPassengers();
                if (riders != null) {
                    for (int rider : riders) {
                        view.desync(rider);
                    }
                }
            } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
                int[] destroyed = new com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerDestroyEntities(event).getEntityIds();
                view.onDestroy(destroyed);
                data.getAutoCrystalCheck().onEntityDestroy(destroyed);
                data.getVehicleOneHitCheck().onEntityDestroy(destroyed);
                if (destroyed != null) {
                    long now = dev.prisma.ac.util.Clock.millis();
                    for (int id : destroyed) {
                        data.getSeenEntities().onDestroy(id, now);
                    }
                }
            } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove move =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove(event);
                if (view.isTracked(move.getEntityId())) {
                    view.onRelativeMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ(), seq);
                }
                data.getAutoCrystalCheck().onEntityMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(),
                        move.getDeltaZ());
            } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation move =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation(event);
                if (view.isTracked(move.getEntityId())) {
                    view.onRelativeMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ(), seq);
                }
                data.getAutoCrystalCheck().onEntityMove(move.getEntityId(), move.getDeltaX(), move.getDeltaY(),
                        move.getDeltaZ());
            } else if (type == PacketType.Play.Server.ENTITY_TELEPORT) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport tp =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport(event);
                if (view.isTracked(tp.getEntityId())) {
                    com.github.retrooper.packetevents.protocol.teleport.RelativeFlag flags = null;
                    try {
                        flags = tp.getRelativeFlags();
                    } catch (Throwable oldApi) {
                        // format without flags: absolute
                    }
                    if (flags != null && (flags.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.X)
                            || flags.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Y)
                            || flags.has(com.github.retrooper.packetevents.protocol.teleport.RelativeFlag.Z))) {
                        view.desync(tp.getEntityId());
                    } else {
                        com.github.retrooper.packetevents.util.Vector3d pos = tp.getPosition();
                        view.onAbsolute(tp.getEntityId(), pos.getX(), pos.getY(), pos.getZ(), seq, true);
                    }
                }
                // 0.12: a moved crystal (piston, plugin), for autocrystal's crosshair
                com.github.retrooper.packetevents.util.Vector3d tpPos = tp.getPosition();
                if (tpPos != null) {
                    data.getAutoCrystalCheck().onEntityTeleport(tp.getEntityId(), tpPos.getX(), tpPos.getY(),
                            tpPos.getZ());
                }
            } else {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync sync =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync(event);
                if (view.isTracked(sync.getId())) {
                    com.github.retrooper.packetevents.util.Vector3d pos = sync.getValues().getPosition();
                    view.onAbsolute(sync.getId(), pos.getX(), pos.getY(), pos.getZ(), seq, false);
                }
                com.github.retrooper.packetevents.util.Vector3d syncPos = sync.getValues().getPosition();
                if (syncPos != null) {
                    data.getAutoCrystalCheck().onEntityTeleport(sync.getId(), syncPos.getX(), syncPos.getY(),
                            syncPos.getZ());
                }
            }
        } catch (Throwable unreadable) {
            // A packet modified by another plugin into a strange format:
            // better to lose the player from the view than to break the sending.
        }
        return true;
    }
}
