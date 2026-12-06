package dev.prisma.ac.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.platform.ConfigView;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff-only chat on Fabric (permission {@code prisma.staffchat}), as the plugin's StaffChat:
 * <pre>
 *   /psc &lt;message&gt;   sends a message to the staff (also /pstaffchat, and /sc when no other mod has it)
 *   /psc             toggles on/off: everything you type goes to the staff
 *   #message         in normal chat, with the prefix (staff-chat.prefix): goes to the staff
 * </pre>
 * No Discord copy on Fabric.
 */
final class FabricStaffChat {

    private final PrismaFabric mod;
    private final Set<UUID> toggled = ConcurrentHashMap.newKeySet();
    private volatile boolean enabled = true;
    private volatile String format = "&8[&cStaff&8] &f%player%&7: &f%message%";
    private volatile String prefix = "#";

    FabricStaffChat(PrismaFabric mod) {
        this.mod = mod;
    }

    void load(ConfigView config) {
        enabled = config.getBoolean("staff-chat.enabled", true);
        format = config.getString("staff-chat.format", format);
        prefix = config.getString("staff-chat.prefix", "#");
    }

    /** The chat hook: a message for the staff does not reach the normal chat. */
    void register() {
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) ->
                !intercept(sender, message.signedContent()));
    }

    void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        List<String> labels = new ArrayList<>(List.of("psc", "pstaffchat"));
        if (dispatcher.getRoot().getChild("sc") == null) {
            labels.add("sc");
        }
        for (String label : labels) {
            dispatcher.register(Commands.literal(label)
                    .requires(source -> Perms.has(source, "prisma.staffchat"))
                    .executes(ctx -> toggle(ctx, label))
                    .then(Commands.argument("message", StringArgumentType.greedyString())
                            .executes(ctx -> {
                                if (!enabled) {
                                    send(ctx.getSource(), off());
                                    return 0;
                                }
                                ServerPlayer player = ctx.getSource().getPlayer();
                                send(player == null ? "Console" : player.getGameProfile().name(),
                                        StringArgumentType.getString(ctx, "message"));
                                return 1;
                            })));
        }
    }

    private int toggle(CommandContext<CommandSourceStack> ctx, String label) {
        CommandSourceStack source = ctx.getSource();
        if (!enabled) {
            send(source, off());
            return 0;
        }
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            send(source, Lang.t("&cUso: /", "&cUsage: /") + label + Lang.t(" <messaggio>", " <message>"));
            return 0;
        }
        if (toggled.remove(player.getUUID())) {
            send(source, ToolText.PREFIX + Lang.t("&7Chat staff &cdisattivata&7: scrivi di nuovo in chat normale.",
                    "&7Staff chat &cdisabled&7: your messages go to the normal chat again."));
        } else {
            toggled.add(player.getUUID());
            send(source, ToolText.PREFIX + Lang.t("&7Chat staff &aattivata&7: tutto quello che scrivi va solo allo staff.",
                    "&7Staff chat &aenabled&7: everything you type goes only to the staff.") + " &8(/" + label
                    + Lang.t(" per uscire)", " to leave)"));
        }
        return 1;
    }

    /** @return true if the message went to the staff chat (and must not reach the normal chat) */
    private boolean intercept(ServerPlayer player, String message) {
        if (!enabled || message == null) {
            return false;
        }
        boolean prefixed = !prefix.isEmpty() && message.startsWith(prefix) && message.length() > prefix.length();
        if (!prefixed && !toggled.contains(player.getUUID())) {
            return false;
        }
        if (!Perms.has(player, "prisma.staffchat")) {
            toggled.remove(player.getUUID());
            return false; // a normal player typing "#hello": stays in the normal chat
        }
        String text = prefixed ? message.substring(prefix.length()).trim() : message;
        String name = player.getGameProfile().name();
        mod.platform().runSync(() -> send(name, text));
        return true;
    }

    /** Sends a message to every online staff member and to the console. */
    void send(String from, String message) {
        MinecraftServer server = mod.server();
        // as on Bukkit, staff can use & colors in their messages too
        String line = FabricPlatform.colors(format.replace("%player%", from)).replace("%message%",
                FabricPlatform.colors(message));
        Component text = Component.literal(line);
        if (server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (Perms.has(player, "prisma.staffchat")) {
                    player.sendSystemMessage(text);
                }
            }
        }
        mod.logger().info(line.replaceAll("§[0-9a-fk-orx]", ""));
    }

    void forget(UUID uuid) {
        toggled.remove(uuid);
    }

    private static String off() {
        return Lang.t("&cLa chat staff e' spenta (staff-chat.enabled).", "&cStaff chat is off (staff-chat.enabled).");
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSystemMessage(FabricPlatform.text(text));
    }
}
