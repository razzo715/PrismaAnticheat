package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.platform.StaffRoster;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Staff appointed by an operator without making them operators (/prisma staff add|remove|list): on join they get
 * prisma.admin (all the PrismaAC staff permissions, its children in plugin.yml) through a permission attachment of
 * the plugin, never the bypass. A permissions plugin that denies the node explicitly still wins. The list is
 * plugins/PrismaAC/staff.txt ({@link StaffRoster}, the same file format as the Fabric mod).
 */
public final class StaffAppointments {

    private static final String NODE = "prisma.admin";

    private final PrismaPlugin plugin;
    private final StaffRoster roster;
    private final Map<UUID, PermissionAttachment> attached = new HashMap<>();

    public StaffAppointments(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.roster = new StaffRoster(plugin.getDataFolder(), plugin.getLogger());
        roster.load();
    }

    /** On join (and for the players already online at startup): the permissions of an appointed staffer. */
    public void apply(Player player) {
        if (!roster.contains(player.getUniqueId()) || attached.containsKey(player.getUniqueId())) {
            return;
        }
        PermissionAttachment attachment = player.addAttachment(plugin, NODE, true);
        attached.put(player.getUniqueId(), attachment);
        roster.rename(player.getUniqueId(), player.getName());
        player.updateCommands();
    }

    public void applyOnline() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            apply(player);
        }
    }

    /** On quit: the attachment dies with the Player object, the map entry is dropped. */
    public void forget(UUID uuid) {
        attached.remove(uuid);
    }

    private void detach(Player player) {
        PermissionAttachment attachment = attached.remove(player.getUniqueId());
        if (attachment != null) {
            try {
                player.removeAttachment(attachment);
            } catch (IllegalArgumentException alreadyGone) {
                // removed elsewhere
            }
            player.updateCommands();
        }
    }

    /** Who may appoint: the console or an operator. */
    public static boolean mayAppoint(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender.isOp();
    }

    /** /prisma staff [list | add <player> | remove <player>] */
    public void command(CommandSender sender, String[] args) {
        if (!mayAppoint(sender)) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cSolo un operatore o la console puo' nominare lo staff.",
                    "&cOnly an operator or the console can appoint staff."));
            return;
        }
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        if ((action.equals("add") || action.equals("remove")) && args.length < 3) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma staff add|remove <giocatore>",
                    "&cUsage: /prisma staff add|remove <player>"));
            return;
        }
        switch (action) {
            case "add" -> add(sender, args[2]);
            case "remove" -> remove(sender, args[2]);
            default -> list(sender);
        }
    }

    private void list(CommandSender sender) {
        List<StaffRoster.Member> members = roster.list();
        send(sender, dev.prisma.ac.gui.Lang.t("&bStaff PrismaAC &7(nominati da un op): &f",
                "&bPrismaAC staff &7(appointed by an op): &f") + members.size());
        for (StaffRoster.Member m : members) {
            boolean online = Bukkit.getPlayer(m.uuid()) != null;
            send(sender, "&8- " + (online ? "&a" : "&f") + m.name() + dev.prisma.ac.gui.Lang.t(" &7da ", " &7by ")
                    + m.by() + " &8" + m.since());
        }
        send(sender, dev.prisma.ac.gui.Lang.t("&7/prisma staff add <giocatore> &8| &7/prisma staff remove <giocatore>",
                "&7/prisma staff add <player> &8| &7/prisma staff remove <player>"));
    }

    private void add(CommandSender sender, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cIl giocatore deve essere online.", "&cThe player must be online."));
            return;
        }
        if (!roster.add(target.getUniqueId(), target.getName(), sender.getName())) {
            send(sender, "&e" + target.getName() + dev.prisma.ac.gui.Lang.t(" &7e' gia' staff.", " &7is already staff."));
            return;
        }
        apply(target);
        Audit.log(sender, dev.prisma.ac.log.StaffAudit.STAFF_ADD, target.getName(), "");
        if (plugin.getSettings().isAlertsByDefault()) {
            plugin.getAlertViewers().add(target.getUniqueId());
        }
        send(sender, "&a" + target.getName() + dev.prisma.ac.gui.Lang.t(
                " &7ora e' staff di PrismaAC (comandi, menu, alert), senza op.",
                " &7is now PrismaAC staff (commands, menus, alerts), without op."));
        send(target, dev.prisma.ac.gui.Lang.t("&bSei stato nominato staff di PrismaAC. &7Prova &f/prisma",
                "&bYou are now PrismaAC staff. &7Try &f/prisma"));
    }

    private void remove(CommandSender sender, String name) {
        Player target = Bukkit.getPlayerExact(name);
        StaffRoster.Member removed = roster.remove(target == null ? null : target.getUniqueId(), name);
        if (removed == null) {
            send(sender, "&e" + name + dev.prisma.ac.gui.Lang.t(" &7non e' nello staff.", " &7is not staff."));
            return;
        }
        Audit.log(sender, dev.prisma.ac.log.StaffAudit.STAFF_REMOVE, removed.name(), "");
        Player online = Bukkit.getPlayer(removed.uuid());
        if (online != null) {
            detach(online);
            if (!online.hasPermission(NODE)) {
                plugin.getAlertViewers().remove(online.getUniqueId());
            }
        }
        send(sender, "&a" + removed.name() + dev.prisma.ac.gui.Lang.t(" &7non e' piu' staff.", " &7is no longer staff."));
    }

    /** Tab completion after "/prisma staff". */
    public List<String> tab(String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 2) {
            for (String action : List.of("add", "remove", "list")) {
                if (action.startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(action);
                }
            }
        } else if (args.length == 3) {
            String typed = args[2].toLowerCase(Locale.ROOT);
            if (args[1].equalsIgnoreCase("add")) {
                for (Player player : Bukkit.getOnlinePlayers()) {
                    if (!roster.contains(player.getUniqueId()) && player.getName().toLowerCase(Locale.ROOT).startsWith(typed)) {
                        out.add(player.getName());
                    }
                }
            } else if (args[1].equalsIgnoreCase("remove")) {
                for (StaffRoster.Member m : roster.list()) {
                    if (m.name().toLowerCase(Locale.ROOT).startsWith(typed)) {
                        out.add(m.name());
                    }
                }
            }
        }
        return out;
    }

    private static void send(CommandSender sender, String message) {
        sender.sendMessage(org.bukkit.ChatColor.translateAlternateColorCodes('&', message));
    }
}
