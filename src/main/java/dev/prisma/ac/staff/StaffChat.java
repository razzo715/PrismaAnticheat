package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff-only chat (permission {@code prisma.staffchat}).
 * <pre>
 *   /sc &lt;message&gt;     sends a message to the staff
 *   /sc                 toggles on/off: everything you type goes to the staff
 *   #message            in normal chat, with the prefix: goes to the staff
 * </pre>
 */
public final class StaffChat implements CommandExecutor, TabCompleter, Listener {

    private final PrismaPlugin plugin;
    private final Set<UUID> toggled = ConcurrentHashMap.newKeySet();
    private volatile boolean enabled = true;
    private volatile String format = "&8[&cStaff&8] &f%player%&7: &f%message%";
    private volatile String prefix = "#";

    public StaffChat(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        enabled = config.getBoolean("staff-chat.enabled", true);
        format = config.getString("staff-chat.format", format);
        prefix = config.getString("staff-chat.prefix", "#");
    }

    /** Sends a message to all staff (and to the console, and to Discord if enabled). */
    public void send(String from, String message) {
        String line = Text.color(format.replace("%player%", from))
                .replace("%message%", Text.color(message));
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("prisma.staffchat")) {
                player.sendMessage(line);
            }
        }
        Bukkit.getConsoleSender().sendMessage(line);
        plugin.getStaff().getDiscord().staffChat(from, message);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!enabled) {
            Text.send(sender, dev.prisma.ac.gui.Lang.t("&cLa chat staff e' spenta (/prisma settings -> Chat staff).", "&cStaff chat is off (/prisma settings -> Staff chat)."));
            return true;
        }
        if (args.length == 0) {
            if (!(sender instanceof Player)) {
                Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + StaffCommandLabels.label("pstaffchat") + dev.prisma.ac.gui.Lang.t(" <messaggio>", " <message>"));
                return true;
            }
            Player player = (Player) sender;
            if (toggled.remove(player.getUniqueId())) {
                Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&7Chat staff &cdisattivata&7: scrivi di nuovo in chat normale.", "&7Staff chat &cdisabled&7: your messages go to normal chat again."));
            } else {
                toggled.add(player.getUniqueId());
                Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&7Chat staff &aattivata&7: tutto quello che scrivi va solo allo staff.", "&7Staff chat &aenabled&7: everything you write goes to staff only.")
                        + " &8(/" + StaffCommandLabels.label("pstaffchat") + dev.prisma.ac.gui.Lang.t(" per uscire)", " to leave)"));
            }
            return true;
        }
        send(sender instanceof Player ? sender.getName() : "Console", String.join(" ", args));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return Collections.emptyList();
    }

    /** After the GUI (LOWEST): the answer to a menu question does not end up in the staff chat. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent event) {
        if (!enabled) {
            return;
        }
        Player player = event.getPlayer();
        String message = event.getMessage();
        boolean prefixed = !prefix.isEmpty() && message.startsWith(prefix) && message.length() > prefix.length();
        if (!prefixed && !toggled.contains(player.getUniqueId())) {
            return;
        }
        if (!player.hasPermission("prisma.staffchat")) {
            toggled.remove(player.getUniqueId());
            return; // a normal player typing "#ciao": stays in normal chat
        }
        event.setCancelled(true);
        String text = prefixed ? message.substring(prefix.length()).trim() : message;
        Bukkit.getScheduler().runTask(plugin, () -> send(player.getName(), text));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        toggled.remove(event.getPlayer().getUniqueId());
    }

    public boolean isEnabled() {
        return enabled;
    }
}
