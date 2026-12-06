package dev.prisma.ac.fabric;

import dev.prisma.ac.platform.StaffRoster;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;

/**
 * Permissions on Fabric. With fabric-permissions-api installed (LuckPerms and friends) its nodes are used, the same
 * names as the Bukkit plugin (prisma.admin, prisma.alerts, prisma.bypass...); without it the operator level decides:
 * staff nodes need level 2, prisma.bypass is never granted by op level alone (as on Bukkit, where it is not given to
 * ops by default). The staff appointed by an operator ({@link StaffRoster}) count as operators for the staff
 * nodes.
 */
final class Perms {

    private static final int STAFF_LEVEL = 2;
    /** Nodes an operator does not get just by being one (on Bukkit they are "default: false"). */
    private static final java.util.Set<String> NOT_FROM_OP = java.util.Set.of("prisma.bypass", "prisma.immune");
    private static volatile boolean resolved;
    private static Method checkEntity;
    private static Method checkSource;
    /** the appointed staff (set at startup) */
    static volatile StaffRoster staff;

    private Perms() {
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        try {
            Class<?> api = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
            checkEntity = api.getMethod("check", net.minecraft.world.entity.Entity.class, String.class, boolean.class);
            checkSource = api.getMethod("check", net.minecraft.commands.SharedSuggestionProvider.class, String.class,
                    boolean.class);
        } catch (Throwable absent) {
            checkEntity = null;
            checkSource = null;
        }
        resolved = true;
    }

    static boolean has(ServerPlayer player, String node) {
        resolve();
        boolean fallback = !NOT_FROM_OP.contains(node) && (isOp(player) || isStaff(player));
        if (checkEntity != null) {
            try {
                return (Boolean) checkEntity.invoke(null, player, node, fallback);
            } catch (Throwable broken) {
                checkEntity = null;
            }
        }
        return fallback;
    }

    static boolean has(CommandSourceStack source, String node) {
        resolve();
        boolean fallback = source.getEntity() == null
                || source.getEntity() instanceof ServerPlayer p && !NOT_FROM_OP.contains(node) && (isOp(p) || isStaff(p));
        if (checkSource != null) {
            try {
                return (Boolean) checkSource.invoke(null, source, node, fallback);
            } catch (Throwable broken) {
                checkSource = null;
            }
        }
        return fallback;
    }

    private static boolean isStaff(ServerPlayer player) {
        StaffRoster list = staff;
        return list != null && list.contains(player.getUUID());
    }

    /** The console or an operator: who may appoint staff. */
    static boolean isOperator(CommandSourceStack source) {
        return source.getEntity() == null || source.getEntity() instanceof ServerPlayer p && isOp(p);
    }

    private static boolean isOp(ServerPlayer player) {
        return player.level().getServer().getPlayerList().isOp(player.nameAndId());
    }

    static int staffLevel() {
        return STAFF_LEVEL;
    }
}
