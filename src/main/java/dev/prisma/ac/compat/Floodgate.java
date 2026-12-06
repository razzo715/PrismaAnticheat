package dev.prisma.ac.compat;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 0.12.1: asks Floodgate whether a player is really a Bedrock player (via reflection: Floodgate is not a
 * dependency).
 *
 * Bedrock players come through Geyser/Floodgate with a UUID whose first 64 bits are zero, and many checks exclude them
 * (touch, aim assist, packets written by the proxy). Anyone who shows up with such a UUID without being a Floodgate
 * player (offline server, misconfigured proxy) grants themselves those exclusions. Only Floodgate knows: if it is not
 * installed on THIS server (for example it is only on the proxy) the answer is null, "can't tell".
 */
public final class Floodgate {

    private static volatile boolean resolved;
    private static Object api;
    private static Method isFloodgatePlayer;

    private Floodgate() {
    }

    /** true/false if Floodgate is on the server, null if it is not (or its API has changed). */
    public static Boolean isFloodgatePlayer(UUID uuid) {
        resolve();
        Method m = isFloodgatePlayer;
        if (m == null || uuid == null) {
            return null;
        }
        try {
            return (Boolean) m.invoke(api, uuid);
        } catch (Throwable broken) {
            isFloodgatePlayer = null;
            return null;
        }
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        synchronized (Floodgate.class) {
            if (resolved) {
                return;
            }
            try {
                // the platform knows where Floodgate's classes are (Bukkit: its plugin class loader); null = absent
                java.util.function.Supplier<ClassLoader> where = locator;
                ClassLoader loader = where == null ? null : where.get();
                if (loader != null) {
                    Class<?> type = Class.forName("org.geysermc.floodgate.api.FloodgateApi", true, loader);
                    Object instance = type.getMethod("getInstance").invoke(null);
                    Method method = type.getMethod("isFloodgatePlayer", UUID.class);
                    api = instance;
                    isFloodgatePlayer = method;
                }
            } catch (Throwable absent) {
                isFloodgatePlayer = null; // Floodgate missing or different
            }
            resolved = true;
        }
    }

    /** Set by the platform: the class loader that has Floodgate's API, or null when Floodgate is not there. */
    public static volatile java.util.function.Supplier<ClassLoader> locator;

    /** For reload: Floodgate may have been enabled later. */
    public static void reset() {
        resolved = false;
    }

    /**
     * 0.12.1 (config 28, bedrock.mode): who counts as Bedrock for the check exclusions.
     *
     * Before, a UUID with the first 64 bits zero was enough, and anyone who managed to present themselves that way
     * switched off some twenty checks on their own. Such a UUID is created only by Floodgate (Mojang and offline
     * servers make v4 and v3 UUIDs, with the version in exactly those bits), therefore:
     *   auto      Floodgate decides if it is on this server; without it, the UUID counts only behind a proxy
     *             (Floodgate may be there), otherwise no real Bedrock player can have it
     *   floodgate only those Floodgate knows; without Floodgate nobody
     *   uuid      only the UUID, as before
     */
    public enum Mode { AUTO, FLOODGATE, UUID }

    /** Until the config is read (the bench) it stays as before. */
    private static volatile Mode mode = Mode.UUID;
    private static volatile boolean behindProxy;

    public static void load(dev.prisma.ac.platform.ConfigView config, boolean proxy) {
        String m = config.getString("bedrock.mode", "auto");
        mode = switch (m == null ? "auto" : m.toLowerCase(java.util.Locale.ROOT)) {
            case "floodgate" -> Mode.FLOODGATE;
            case "uuid" -> Mode.UUID;
            default -> Mode.AUTO;
        };
        behindProxy = proxy;
        reset();
    }

    public static Mode mode() {
        return mode;
    }

    /** The verdict for a player, to keep: Floodgate registers it before they join and it does not change. */
    public static boolean isBedrock(UUID uuid) {
        boolean zero = uuid != null && uuid.getMostSignificantBits() == 0L;
        Mode current = mode;
        return decide(zero, zero && current != Mode.UUID ? isFloodgatePlayer(uuid) : null, current, behindProxy);
    }

    /** The rule, without a server (the bench tests it this way). floodgate: null = Floodgate is not there. */
    public static boolean decide(boolean zeroUuid, Boolean floodgate, Mode mode, boolean behindProxy) {
        if (!zeroUuid) {
            return false;
        }
        return switch (mode) {
            case UUID -> true;
            case FLOODGATE -> Boolean.TRUE.equals(floodgate);
            case AUTO -> floodgate != null ? floodgate : behindProxy;
        };
    }
}
