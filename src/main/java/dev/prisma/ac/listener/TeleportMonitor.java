package dev.prisma.ac.listener;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.teleport.RelativeFlag;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerPositionAndLook;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;

import java.util.UUID;

/**
 * 0.12: the rotation of teleports as it ACTUALLY reaches the client.
 *
 * Runs at MONITOR priority, after all other listeners: if a plugin
 * changes the teleport rotation or cancels the packet, the final result
 * is seen here. The RotationListener (LOW priority) sees it before
 * them, and for the badpackets NoRotate that is not enough: comparing the client's
 * answer with a rotation that was later changed would flag everyone.
 */
public final class TeleportMonitor extends PacketListenerAbstract {

    private final DataManager dataManager;

    public TeleportMonitor(DataManager dataManager) {
        super(PacketListenerPriority.MONITOR);
        this.dataManager = dataManager;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.PLAYER_POSITION_AND_LOOK || event.isCancelled()) {
            return;
        }
        UUID uuid = event.getUser() == null ? null : event.getUser().getUUID();
        PlayerData data = uuid == null ? null : dataManager.get(uuid);
        if (data == null) {
            return;
        }
        try {
            WrapperPlayServerPlayerPositionAndLook teleport = new WrapperPlayServerPlayerPositionAndLook(event);
            boolean absolute = !teleport.isRelativeFlag(RelativeFlag.YAW)
                    && !teleport.isRelativeFlag(RelativeFlag.PITCH);
            data.getBadPacketsCheck().onTeleportSent(teleport.getTeleportId(),
                    teleport.getYaw(), teleport.getPitch(), absolute);
        } catch (Throwable ignored) {
            // unexpected format: this teleport is not judged
        }
    }
}
