package dev.prisma.ac.fabric;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Who sees the alerts (/prisma alerts), and the broadcast to them and to the console. */
final class Alerts {

    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
    private final java.util.logging.Logger logger;

    Alerts(java.util.logging.Logger logger) {
        this.logger = logger;
    }

    boolean toggle(UUID uuid) {
        if (viewers.remove(uuid)) {
            return false;
        }
        viewers.add(uuid);
        return true;
    }

    void add(UUID uuid) {
        viewers.add(uuid);
    }

    void remove(UUID uuid) {
        viewers.remove(uuid);
    }

    boolean sees(UUID uuid) {
        return viewers.contains(uuid);
    }

    /** Main thread. */
    void broadcast(MinecraftServer server, String message) {
        Component line = FabricPlatform.text(message);
        for (UUID uuid : viewers) {
            ServerPlayer viewer = server.getPlayerList().getPlayer(uuid);
            if (viewer != null) {
                viewer.sendSystemMessage(line);
            }
        }
        logger.info("[flag] " + FabricPlatform.colors(message).replaceAll("\u00A7.", ""));
    }
}
