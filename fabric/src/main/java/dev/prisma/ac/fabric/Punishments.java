package dev.prisma.ac.fabric;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import net.minecraft.server.MinecraftServer;

/**
 * Punishments on Fabric: with {@code punish.enabled}, when a player's punishable VL reaches {@code punish.vl-limit}
 * the console runs {@code punish.command} (%player% = the name), at most once per minute per player. Only the
 * checks marked {@code punishable: 1} count, as on Bukkit; the ladder of punizioni.yml is Bukkit-only for now.
 */
final class Punishments {

    private final PrismaFabric mod;
    private final java.util.Map<java.util.UUID, Long> lastRun = new java.util.concurrent.ConcurrentHashMap<>();

    Punishments(PrismaFabric mod) {
        this.mod = mod;
    }

    /** Main thread, after a counted flag. */
    void evaluate(PlayerData data, Check check) {
        Settings settings = mod.settings();
        MinecraftServer server = mod.server();
        if (server == null || !settings.isPunishEnabled() || data.getPunishVl() < settings.getVlLimit()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastRun.get(data.getUuid());
        if (last != null && now - last < 60_000L) {
            return;
        }
        lastRun.put(data.getUuid(), now);
        String command = settings.getPunishCommand().replace("%player%", data.getName());
        mod.logger().warning("Punishment for " + data.getName() + " (" + check.getName() + "): /" + command);
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
    }
}
