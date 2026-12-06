package dev.prisma.ac.listener;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.event.UserDisconnectEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientResourcePackStatus;
import com.github.retrooper.packetevents.wrapper.configuration.server.WrapperConfigServerResourcePackSend;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientKeepAlive;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientResourcePackStatus;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientVehicleMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerKeepAlive;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackSend;
import dev.prisma.ac.check.packet.ResourcePackCheck;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

import java.util.UUID;

/**
 * 0.12: the packets needed by the pingspoof and mountspeed checks, in a
 * listener of its own (it only watches, it cancels nothing):
 * <ul>
 *   <li>server keepalive: a marked transaction is sent right behind it;</li>
 *   <li>the client's answer to the keepalive;</li>
 *   <li>position of the mount the client is steering;</li>
 *   <li>horse jump (the camel dash);</li>
 *   <li>resource pack: the server's resource packs and the client's answers, in the configuration phase too
 *   (held until the player's data exists, see {@link ResourcePackCheck.Early}).</li>
 * </ul>
 */
public final class ExtraPacketListener extends PacketListenerAbstract {

    private final DataManager dataManager;

    public ExtraPacketListener(DataManager dataManager) {
        super(PacketListenerPriority.MONITOR);
        this.dataManager = dataManager;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.RESOURCE_PACK_SEND
                || event.getPacketType() == PacketType.Configuration.Server.RESOURCE_PACK_SEND) {
            onPackSent(event);
            return;
        }
        if (event.getPacketType() != PacketType.Play.Server.KEEP_ALIVE || event.isCancelled()) {
            return;
        }
        PlayerData data = data(event.getUser() == null ? null : event.getUser().getUUID());
        if (data == null) {
            return;
        }
        final long id = new WrapperPlayServerKeepAlive(event).getId();
        // after the real send (if another plugin cancels it, nothing is sent)
        event.getTasksAfterSend().add(() -> {
            int marker = data.getTransactions().sendMarker();
            data.getPingSpoofCheck().onKeepAliveSent(id, Clock.millis(), marker);
        });
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.RESOURCE_PACK_STATUS
                || type == PacketType.Configuration.Client.RESOURCE_PACK_STATUS) {
            onPackAnswer(event, type == PacketType.Play.Client.RESOURCE_PACK_STATUS);
            return;
        }
        if (type != PacketType.Play.Client.KEEP_ALIVE && type != PacketType.Play.Client.VEHICLE_MOVE
                && type != PacketType.Play.Client.ENTITY_ACTION) {
            return;
        }
        PlayerData data = data(event.getUser() == null ? null : event.getUser().getUUID());
        if (data == null) {
            return;
        }
        if (type == PacketType.Play.Client.KEEP_ALIVE) {
            // resource pack: what the configuration phase left, if no pack answer came after the join
            ResourcePackCheck.Early.replay(data.getUuid(), data.getResourcePackCheck());
            data.getPingSpoofCheck().onKeepAliveResponse(new WrapperPlayClientKeepAlive(event).getId(),
                    Clock.millis());
        } else if (type == PacketType.Play.Client.VEHICLE_MOVE) {
            if (event.isCancelled()) {
                return;
            }
            com.github.retrooper.packetevents.util.Vector3d pos = new WrapperPlayClientVehicleMove(event).getPosition();
            if (pos != null && Double.isFinite(pos.getX()) && Double.isFinite(pos.getZ())) {
                data.getMountSpeedCheck().onVehicleMove(pos.getX(), pos.getZ());
            }
        } else if (new WrapperPlayClientEntityAction(event).getAction()
                == WrapperPlayClientEntityAction.Action.START_JUMPING_WITH_HORSE) {
            data.getMountSpeedCheck().onMountJump(Clock.millis());
        }
    }

    /**
     * The server sends a resource pack. The time is taken after the real send (another plugin may
     * cancel it): the client cannot answer before it.
     */
    private void onPackSent(PacketSendEvent event) {
        if (event.isCancelled()) {
            return;
        }
        UUID player = event.getUser() == null ? null : event.getUser().getUUID();
        if (player == null) {
            return;
        }
        UUID pack = event.getPacketType() == PacketType.Play.Server.RESOURCE_PACK_SEND
                ? new WrapperPlayServerResourcePackSend(event).getPackId()
                : new WrapperConfigServerResourcePackSend(event).getPackId();
        if (pack == null) {
            return; // before 1.20.3: no id, and those clients are not judged
        }
        event.getTasksAfterSend().add(() -> {
            long now = Clock.millis();
            PlayerData data = data(player);
            if (data == null) {
                ResourcePackCheck.Early.hold(player, pack, ResourcePackCheck.PUSH, now);
                return;
            }
            ResourcePackCheck.Early.replay(player, data.getResourcePackCheck());
            data.getResourcePackCheck().onPush(pack, now);
        });
    }

    /**
     * The client's answer about a resource pack. Counted even if another plugin cancels it: it is
     * what the client sent. Without the player's data (configuration phase) it waits.
     */
    private void onPackAnswer(PacketReceiveEvent event, boolean play) {
        UUID player = event.getUser() == null ? null : event.getUser().getUUID();
        if (player == null) {
            return;
        }
        UUID pack;
        int action;
        if (play) {
            WrapperPlayClientResourcePackStatus w = new WrapperPlayClientResourcePackStatus(event);
            pack = w.getPackId();
            action = ResourcePackCheck.action(w.getResult() == null ? null : w.getResult().name());
        } else {
            WrapperConfigClientResourcePackStatus w = new WrapperConfigClientResourcePackStatus(event);
            pack = w.getPackId();
            action = ResourcePackCheck.action(w.getResult() == null ? null : w.getResult().name());
        }
        if (action < 0) {
            return;
        }
        if (pack == null) {
            pack = ResourcePackCheck.NO_ID;
        }
        long now = Clock.millis();
        PlayerData data = data(player);
        if (data == null) {
            ResourcePackCheck.Early.hold(player, pack, action, now);
            return;
        }
        ResourcePackCheck.Early.replay(player, data.getResourcePackCheck());
        data.getResourcePackCheck().onAnswer(pack, action, now);
    }

    @Override
    public void onUserDisconnect(UserDisconnectEvent event) {
        UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
        ResourcePackCheck.Early.forget(uuid);
    }

    private PlayerData data(UUID uuid) {
        return uuid == null ? null : dataManager.get(uuid);
    }
}
