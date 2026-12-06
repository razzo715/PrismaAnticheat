package dev.prisma.ac.compat;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.User;
import dev.prisma.ac.data.DataManager;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 0.12.1: all the startup code that uses PacketEvents, outside {@link dev.prisma.ac.PrismaPlugin}.
 *
 * If PacketEvents is missing, the JVM must still be able to load and verify PrismaPlugin (to download it with
 * {@link PacketEventsInstaller}): a single call to PacketEvents in its code, with a listener passed as a
 * {@code PacketListenerAbstract}, was enough to make verification of the whole class fail. This class is only loaded
 * when PacketEvents is present.
 */
public final class PacketEventsHook {

    private PacketEventsHook() {
    }

    /** onLoad: PacketEvents must be built before any player connects. */
    public static void load(JavaPlugin plugin) {
        PacketEvents.setAPI(SpigotPacketEventsBuilder.build(plugin));
        PacketEvents.getAPI().getSettings()
                .reEncodeByDefault(false)
                .checkForUpdates(false);
        PacketEvents.getAPI().load();
    }

    /** onEnable: the packet listeners, then the startup. */
    public static void start(DataManager dataManager, dev.prisma.ac.esp.AntiXrayService antiXray,
                             dev.prisma.ac.esp.FakeStatsFilter fakeStats, dev.prisma.ac.esp.VisibilityService visibility) {
        PacketEvents.getAPI().getEventManager().registerListener(new dev.prisma.ac.listener.RotationListener(dataManager));
        // 0.12.1: the test bot with the identity of a real distant player (aurabot copyName 3)
        PacketEvents.getAPI().getEventManager().registerListener(new dev.prisma.ac.staff.test.BotGuardListener());
        PacketEvents.getAPI().getEventManager().registerListener(
                new dev.prisma.ac.staff.test.BotGuardListener.InfoTracker());
        // 0.12: the final rotation of teleports (NoRotate of badpackets)
        PacketEvents.getAPI().getEventManager().registerListener(
                new dev.prisma.ac.listener.TeleportMonitor(dataManager));
        // v9.1: where each client sees the other players, tick by tick (triggerbot).
        PacketEvents.getAPI().getEventManager().registerListener(
                new dev.prisma.ac.listener.EntityTrackListener(dataManager));
        PacketEvents.getAPI().getEventManager().registerListener(
                new dev.prisma.ac.esp.EspPacketListener(dataManager, antiXray, fakeStats, visibility));
        PacketEvents.getAPI().init();
        try {
            // 0.12.1 (26.x): the physics of clients whose version is not known yet
            dev.prisma.ac.data.PlayerData.serverProtocol =
                    PacketEvents.getAPI().getServerManager().getVersion().getProtocolVersion();
        } catch (Throwable unknown) {
            // stays 1.21.11
        }
    }

    public static void terminate() {
        PacketEvents.getAPI().terminate();
    }

    /** The address the player's connection really comes from (null if unknown). */
    public static java.net.InetAddress wireAddress(Player player) {
        User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        return user == null || user.getAddress() == null ? null : user.getAddress().getAddress();
    }

    /** The player's Netty channel (null if unknown), for the TCP ping. */
    public static Object channel(Player player) {
        User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        return user == null ? null : user.getChannel();
    }

    public static int ping(Player player) {
        return PacketEvents.getAPI().getPlayerManager().getPing(player);
    }
}
