package dev.prisma.ac.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.util.Durations;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Freeze for hack checks on Fabric, as the plugin's FreezeService: {@code /pfreeze <player>} (also
 * {@code /congela}, and {@code /freeze} and {@code /ss} when no other mod has them) locks the player in place until
 * the same command releases them. They can turn their head and write in chat; they cannot move (pulled back to
 * where they were frozen every tick), break, place, use items or entities, open containers, drop, hit or be hit,
 * or use commands other than {@code freeze.allowedCommands}. Leaving during the check is reported to the staff
 * and, with {@code freeze.banOnQuit}, banned with {@link FabricPunish}.
 *
 * Main thread, except {@link #isFrozen} and {@link #allowsCommand} (also called from the network thread).
 */
final class FabricFreeze {

    /** Where a frozen player stays: level, position. */
    private record Anchor(ServerLevel level, double x, double y, double z) {
    }

    private final PrismaFabric mod;
    /** player -> who froze them */
    private final Map<UUID, String> frozen = new ConcurrentHashMap<>();
    private final Map<UUID, Anchor> anchors = new ConcurrentHashMap<>();
    /** removed from the server by the staff (ban, kick): their quitting is not an escape */
    private final Set<UUID> removed = ConcurrentHashMap.newKeySet();
    private volatile String message = Lang.t("&c&lSEI STATO FERMATO DALLO STAFF|&7Non uscire dal server: e' un controllo. "
            + "Rispondi allo staff in chat.", "&c&lYOU HAVE BEEN FROZEN BY STAFF|&7Do not leave the server: this is a check. "
            + "Answer the staff in chat.");
    private volatile List<String> allowedCommands = List.of("msg", "tell", "r", "w", "reply");
    private volatile boolean banOnQuit;
    private volatile String quitDuration = "perm";
    private volatile String quitReason = Lang.t("Uscito durante un controllo dello staff", "Left during a staff check");

    FabricFreeze(PrismaFabric mod) {
        this.mod = mod;
    }

    void load(ConfigView config) {
        message = config.getString("freeze.message", message);
        List<String> list = config.getStringList("freeze.allowedCommands");
        if (list != null && !list.isEmpty()) {
            List<String> lower = new ArrayList<>();
            for (String c : list) {
                lower.add(c.toLowerCase(Locale.ROOT));
            }
            allowedCommands = List.copyOf(lower);
        }
        banOnQuit = config.getBoolean("freeze.banOnQuit", false);
        quitDuration = config.getString("freeze.banOnQuitDuration", "perm");
        quitReason = config.getString("freeze.banOnQuitReason", quitReason);
    }

    boolean isFrozen(ServerPlayer player) {
        return !frozen.isEmpty() && frozen.containsKey(player.getUUID());
    }

    /** A command a frozen player may still use ({@code freeze.allowedCommands}, or anything with prisma.freeze). */
    boolean allowsCommand(ServerPlayer player, String commandLine) {
        if (!isFrozen(player) || Perms.has(player, "prisma.freeze")) {
            return true;
        }
        String cmd = commandLine.trim().split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (cmd.contains(":")) {
            cmd = cmd.substring(cmd.indexOf(':') + 1);
        }
        return allowedCommands.contains(cmd);
    }

    /** The staff removed this player from the server (ban, kick): leaving is not an escape. */
    void markRemoved(ServerPlayer player) {
        if (isFrozen(player)) {
            removed.add(player.getUUID());
        }
    }

    // =====================================================================
    //  command
    // =====================================================================

    void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        List<String> labels = new ArrayList<>(List.of("pfreeze", "congela"));
        for (String free : List.of("freeze", "ss")) {
            if (dispatcher.getRoot().getChild(free) == null) {
                labels.add(free); // as on Bukkit: the short names only when no other mod has them
            }
        }
        for (String label : labels) {
            dispatcher.register(Commands.literal(label)
                    .requires(source -> Perms.has(source, "prisma.freeze"))
                    .executes(ctx -> list(ctx, label))
                    .then(Commands.argument("player", StringArgumentType.word())
                            .suggests((c, b) -> {
                                String typed = b.getRemaining().toLowerCase(Locale.ROOT);
                                for (ServerPlayer p : c.getSource().getServer().getPlayerList().getPlayers()) {
                                    if (p.getGameProfile().name().toLowerCase(Locale.ROOT).startsWith(typed)) {
                                        b.suggest(p.getGameProfile().name());
                                    }
                                }
                                return b.buildFuture();
                            })
                            .executes(this::toggle)));
        }
    }

    private int list(CommandContext<CommandSourceStack> ctx, String label) {
        List<String> names = new ArrayList<>();
        MinecraftServer server = ctx.getSource().getServer();
        for (UUID uuid : frozen.keySet()) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            names.add(player != null ? player.getGameProfile().name() : uuid.toString());
        }
        send(ctx.getSource(), Lang.t("&cUso: /", "&cUsage: /") + label
                + Lang.t(" <giocatore> &7(di nuovo per liberarlo)", " <player> &7(again to release them)"));
        send(ctx.getSource(), Lang.t("&7Bloccati ora: &f", "&7Currently frozen: &f")
                + (names.isEmpty() ? Lang.t("nessuno", "none") : String.join(", ", names)));
        return 0;
    }

    private int toggle(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        String name = StringArgumentType.getString(ctx, "player");
        ServerPlayer target = source.getServer().getPlayerList().getPlayerByName(name);
        if (target == null) {
            send(source, "&c" + name + Lang.t(" non e' online.", " is not online."));
            return 0;
        }
        if (!isFrozen(target) && Perms.has(target, "prisma.immune")) {
            send(source, "&c" + target.getGameProfile().name() + Lang.t(" e' protetto (prisma.immune).",
                    " is protected (prisma.immune)."));
            return 0;
        }
        ServerPlayer staff = source.getPlayer();
        toggle(target, staff == null ? "Console" : staff.getGameProfile().name(), staff == null ? null : staff.getUUID());
        return 1;
    }

    /** Freezes or releases. @return true if now frozen. */
    boolean toggle(ServerPlayer target, String staff, UUID staffId) {
        String name = target.getGameProfile().name();
        if (frozen.remove(target.getUUID()) != null) {
            anchors.remove(target.getUUID());
            target.sendSystemMessage(FabricPlatform.text(Lang.t("&a&lSei libero. &7Grazie per la collaborazione.",
                    "&a&lYou are free. &7Thanks for your cooperation.")));
            title(target, Lang.t("&aLibero", "&aFree"), "", 5, 30, 10);
            notifyStaff("&f" + name + Lang.t(" &7sbloccato da &f", " &7released by &f") + staff);
            StaffAudit.log(staff, staffId, StaffAudit.UNFREEZE, name, "");
            return false;
        }
        frozen.put(target.getUUID(), staff);
        target.stopRiding(); // on a horse or in a boat they would move anyway
        anchor(target);
        remind(target);
        notifyStaff("&f" + name + Lang.t(" &cbloccato &7da &f", " &cfrozen &7by &f") + staff + " &8(/pfreeze " + name
                + Lang.t(" per liberarlo)", " to release them)"));
        StaffAudit.log(staff, staffId, StaffAudit.FREEZE, name, "");
        return true;
    }

    // =====================================================================
    //  every tick, join, quit, teleports (main thread)
    // =====================================================================

    void tick(MinecraftServer server, long serverTick) {
        if (frozen.isEmpty()) {
            return;
        }
        for (UUID uuid : frozen.keySet()) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player == null) {
                continue;
            }
            Anchor a = anchors.get(uuid);
            if (a == null) {
                anchor(player);
                continue;
            }
            if (player.level() != a.level()) {
                // a portal or another mod moved them to another world: back where they were frozen
                player.teleportTo(a.level(), a.x(), a.y(), a.z(), EnumSet.noneOf(Relative.class), player.getYRot(),
                        player.getXRot(), false);
            } else {
                double dx = player.getX() - a.x();
                double dy = player.getY() - a.y();
                double dz = player.getZ() - a.z();
                if (dx * dx + dy * dy + dz * dz > 1.0e-6) {
                    // the head can turn (relative rotation 0), the feet cannot: not even falling lower
                    player.connection.teleport(new PositionMoveRotation(new Vec3(a.x(), a.y(), a.z()), Vec3.ZERO, 0f, 0f),
                            EnumSet.of(Relative.Y_ROT, Relative.X_ROT));
                }
            }
            if (serverTick % 100 == 0) {
                remind(player);
            }
        }
    }

    /** A teleport made by the server or the staff in the same world: the player stays frozen there. */
    void onTeleported(ServerPlayer player) {
        Anchor a = anchors.get(player.getUUID());
        if (a != null && player.level() == a.level()) {
            anchors.put(player.getUUID(), new Anchor(a.level(), player.getX(), player.getY(), player.getZ()));
        }
    }

    void onJoin(ServerPlayer player) {
        if (isFrozen(player)) {
            anchor(player);
            mod.platform().runSync(() -> remind(player));
            notifyStaff("&f" + player.getGameProfile().name() + Lang.t(" &7e' rientrato ed e' ancora bloccato.",
                    " &7rejoined and is still frozen."));
        }
    }

    void onQuit(ServerPlayer player) {
        UUID uuid = player.getUUID();
        boolean wasRemoved = removed.remove(uuid);
        String by = frozen.get(uuid);
        anchors.remove(uuid);
        if (by == null) {
            return;
        }
        String name = player.getGameProfile().name();
        if (wasRemoved) {
            frozen.remove(uuid);
            notifyStaff("&f" + name + Lang.t(" &7espulso dal server: freeze tolto.", " &7kicked from the server: freeze removed."));
            return;
        }
        notifyStaff("&c" + name + Lang.t(" e' USCITO mentre era bloccato &8(da ", " LEFT while frozen &8(by ") + by + ")");
        if (banOnQuit && mod.punish() != null) {
            frozen.remove(uuid);
            long duration = Math.max(0L, Durations.parse(quitDuration));
            // on the next tick: while quitting the player still counts as online
            mod.platform().runSync(() -> mod.punish().ban(name, quitReason, duration, "PrismaAC (freeze)", null,
                    "freeze", error -> {
                        if (error != null) {
                            mod.logger().warning(Lang.t("Ban per uscita dal freeze non riuscito: ",
                                    "Ban for leaving while frozen failed: ") + error);
                        }
                    }));
        }
    }

    private void anchor(ServerPlayer player) {
        anchors.put(player.getUUID(), new Anchor(player.level(), player.getX(), player.getY(), player.getZ()));
    }

    private void remind(ServerPlayer player) {
        String[] lines = message.split("\\|", 2);
        for (String line : message.split("\\|")) {
            player.sendSystemMessage(FabricPlatform.text(line));
        }
        title(player, lines[0], lines.length > 1 ? lines[1] : "", 0, 110, 10);
    }

    private static void title(ServerPlayer player, String title, String subtitle, int in, int stay, int out) {
        player.connection.send(new ClientboundSetTitlesAnimationPacket(in, stay, out));
        player.connection.send(new ClientboundSetSubtitleTextPacket(FabricPlatform.text(subtitle)));
        player.connection.send(new ClientboundSetTitleTextPacket(FabricPlatform.text(title)));
    }

    private void notifyStaff(String line) {
        MinecraftServer server = mod.server();
        String text = ToolText.PREFIX + line;
        if (server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (Perms.has(player, "prisma.freeze")) {
                    player.sendSystemMessage(FabricPlatform.text(text));
                }
            }
        }
        mod.logger().info(text.replaceAll("&[0-9a-fk-or]", ""));
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(FabricPlatform.text(text));
    }
}
