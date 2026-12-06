package dev.prisma.ac.platform;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

import java.io.File;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * What the platform-independent part of the anticheat (checks, physics, player data, packet listeners) needs from
 * the server it runs on: the Bukkit plugin and the Fabric mod each install one at startup ({@link #set}).
 *
 * Without a platform (the benches) {@link #get()} returns null and the callers fall back to the factory values,
 * exactly as they did without the plugin.
 */
public abstract class Platform {

    private static volatile Platform current;

    public static Platform get() {
        return current;
    }

    public static void set(Platform platform) {
        current = platform;
    }

    /** true if a platform is installed and still running. */
    public static boolean running() {
        Platform p = current;
        return p != null && p.isRunning();
    }

    // ---- environment ----

    public abstract Logger logger();

    public abstract File dataFolder();

    public abstract boolean isRunning();

    public abstract Settings settings();

    /** The main configuration (config.yml). */
    public abstract ConfigView config();

    /** "bukkit" or "fabric", for messages and reports. */
    public abstract String name();

    // ---- threads ----

    /** Runs on the server's main thread (next tick). */
    public abstract void runSync(Runnable task);

    public abstract void runAsync(Runnable task);

    // ---- players and worlds (main thread) ----

    /** The online player, or null. */
    public abstract PlayerHandle player(UUID uuid);

    /** The world the player is in, or null. */
    public abstract BlockWorld world(UUID player);

    // ---- flags ----

    /**
     * Before a flag is counted: false if it must be dropped (staff in vanish, cancelled by another plugin through
     * the API...). Any thread.
     */
    public abstract boolean allowFlag(PlayerData data, Check check, String info, boolean punishable);

    /** A counted flag: alerts, logs, punishments. Any thread. */
    public abstract void handleViolation(PlayerData data, Check check, String info);

    /** A debug line for the staff watching this player. */
    public abstract void sendDebug(PlayerData data, String message);

    // ---- optional services ----

    /** The recorder of /prisma record, or null. */
    public dev.prisma.ac.record.RecorderService recorder() {
        return null;
    }

    /** The aim model (checks.model), or null. */
    public dev.prisma.ac.ml.AimModel aimModel() {
        return null;
    }

    /** The aurabot test bot shown to this player right now, or null. */
    public dev.prisma.ac.check.combat.AuraBotCheck.Bot testBot(UUID player) {
        return null;
    }

    /** The reply to the modcheck sign probe: true if it must not reach the server. Netty thread. */
    public boolean onUpdateSign(com.github.retrooper.packetevents.event.PacketReceiveEvent event, PlayerData data) {
        return false;
    }

    /** The server sits behind a proxy (BungeeCord/Velocity forwarding): the TCP RTT is the proxy's. */
    public boolean behindProxy() {
        return false;
    }

    /**
     * The server's game pace (/tick): ticks per second while it runs normally, negative while it is frozen,
     * stepping or sprinting (the client's tick pace then is not the configured one). 20 where unknown. Any
     * thread.
     */
    public double tickRate() {
        return 20.0;
    }
}
