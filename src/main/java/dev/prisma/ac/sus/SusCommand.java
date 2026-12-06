package dev.prisma.ac.sus;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * /sus                 opens the sus list (GUI); from console it prints it
 * /sus list            the sus list in chat, with clickable [TP] and [INFO]
 * /sus tp &lt;player&gt;     takes you to them (in vanish, if sus.vanishOnTeleport)
 * /sus info &lt;player&gt;   recent flags, checks, ping, state
 * /sus back            goes back to where you were before the last /sus tp
 * /sus clear &lt;player|all&gt;  resets the score (prisma.admin)
 */
public final class SusCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = Arrays.asList("list", "tp", "info", "back", "clear");

    private final PrismaPlugin plugin;
    private final SuspicionService suspicion;
    /** Where the staffer was before the last teleport from the sus list. */
    private final Map<UUID, Location> backLocations = new HashMap<>();

    public SusCommand(PrismaPlugin plugin, SuspicionService suspicion) {
        this.plugin = plugin;
        this.suspicion = suspicion;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("prisma.sus")) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
            return true;
        }
        if (args.length == 0) {
            if (sender instanceof Player) {
                SusMenu.open(plugin, (Player) sender);
            } else {
                printList(sender);
            }
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "list":
                printList(sender);
                return true;
            case "tp": {
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /sus tp <player>", "&cUsage: /sus tp <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non online.", "&cPlayer not online."));
                    return true;
                }
                teleport((Player) sender, target);
                return true;
            }
            case "info": {
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /sus info <player>", "&cUsage: /sus info <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non online.", "&cPlayer not online."));
                    return true;
                }
                info(sender, target);
                return true;
            }
            case "back": {
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                back((Player) sender);
                return true;
            }
            case "clear": {
                if (!sender.hasPermission("prisma.admin")) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cServe prisma.admin.", "&cRequires prisma.admin."));
                    return true;
                }
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /sus clear <player|all>", "&cUsage: /sus clear <player|all>"));
                    return true;
                }
                if (args[1].equalsIgnoreCase("all")) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sus list svuotata &8(", "&7Sus list cleared &8(") + suspicion.clearAll() + dev.prisma.ac.gui.Lang.t(" voci)&7.", " entries)&7."));
                    return true;
                }
                org.bukkit.OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    for (SuspicionService.Suspect s : suspicion.snapshot()) {
                        if (s.name.equalsIgnoreCase(args[1])) {
                            target = Bukkit.getOfflinePlayer(s.uuid);
                        }
                    }
                }
                if (target == null || !suspicion.clear(target.getUniqueId())) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cNon e' nella sus list.", "&cNot in the sus list."));
                } else {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Tolto dalla sus list: &f", "&7Removed from the sus list: &f") + args[1]);
                }
                return true;
            }
            default:
                send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /sus [list|tp|info|back|clear]", "&cUsage: /sus [list|tp|info|back|clear]"));
                return true;
        }
    }

    /** The list in chat, with the buttons. */
    public void printList(CommandSender sender) {
        List<SuspicionService.Suspect> list = suspicion.snapshot();
        send(sender, "&8&m----------&r &cSus list &8&m----------");
        if (list.isEmpty()) {
            send(sender, dev.prisma.ac.gui.Lang.t("&7Nessun sospetto sopra ", "&7No suspects above ") + SuspicionService.round(suspicion.getMinScore())
                    + dev.prisma.ac.gui.Lang.t(" punti. Tutto tranquillo.", " points. All quiet."));
            return;
        }
        int shown = 0;
        for (SuspicionService.Suspect s : list) {
            if (shown++ >= 10) {
                send(sender, dev.prisma.ac.gui.Lang.t("&8... e altri ", "&8... and ") + (list.size() - 10) + dev.prisma.ac.gui.Lang.t(" (/sus per la GUI)", " more (/sus for the GUI)"));
                break;
            }
            String checks = String.join(", ", firstKeys(s.counts, 3));
            String text = "&8" + shown + ". " + (s.isOnline() ? "&f" : "&8") + s.name + " "
                    + suspicion.color(s.score) + SuspicionService.round(s.score)
                    + " &8(" + suspicion.level(s.score) + ") &7" + checks + " ";
            if (sender instanceof Player && s.isOnline()) {
                ((Player) sender).spigot().sendMessage(suspicion.line(
                        ChatColor.translateAlternateColorCodes('&', text), s.name));
            } else {
                send(sender, text + (s.isOnline() ? "" : "&8(offline)"));
            }
        }
    }

    /**
     * Teleport of the staffer to the suspect. If configured, the staffer goes
     * into vanish FIRST: the suspect must not see them arrive, otherwise
     * they turn off the client and nothing can be seen.
     */
    public void teleport(Player staff, Player target) {
        if (staff == target) {
            send(staff, dev.prisma.ac.gui.Lang.t("&cSei tu.", "&cThat's you."));
            return;
        }
        boolean vanishFirst = plugin.getConfig().getBoolean("sus.vanishOnTeleport", true);
        if (vanishFirst && plugin.getVanish() != null && !plugin.getVanish().isVanished(staff)) {
            if (staff.hasPermission("prisma.vanish")) {
                plugin.getVanish().vanish(staff, true);
                send(staff, dev.prisma.ac.gui.Lang.t("&8[&bVanish&8] &7Sei entrato in vanish prima del teletrasporto.", "&8[&bVanish&8] &7You entered vanish before the teleport."));
            } else {
                send(staff, dev.prisma.ac.gui.Lang.t("&eAttenzione: non hai prisma.vanish, ti vedra' arrivare.", "&eWarning: you don't have prisma.vanish, they will see you arrive."));
            }
        }
        backLocations.put(staff.getUniqueId(), staff.getLocation());
        staff.teleport(behind(target));
        double score = suspicion.scoreOf(target.getUniqueId());
        send(staff, dev.prisma.ac.gui.Lang.t("&7Teletrasportato da &f", "&7Teleported to &f") + target.getName()
                + (score > 0.0 ? dev.prisma.ac.gui.Lang.t(" &8(sospetto ", " &8(suspicion ") + suspicion.color(score) + SuspicionService.round(score) + "&8)" : "")
                + dev.prisma.ac.gui.Lang.t("&7. &8/sus back &7per tornare.", "&7. &8/sus back &7to return."));
    }

    /**
     * A point 3 blocks behind the suspect, facing them: you see their
     * aim without standing inside them. If there is a wall behind, on their position.
     */
    private static Location behind(Player target) {
        Location base = target.getLocation();
        Vector back = base.getDirection().setY(0.0);
        if (back.lengthSquared() < 1.0e-6) {
            return base;
        }
        back.normalize().multiply(-3.0);
        Location spot = base.clone().add(back);
        Block feet = spot.getBlock();
        Block head = feet.getRelative(0, 1, 0);
        if (!feet.isPassable() || !head.isPassable()) {
            return base;
        }
        Vector look = target.getEyeLocation().toVector().subtract(spot.clone().add(0.0, 1.62, 0.0).toVector());
        spot.setDirection(look);
        return spot;
    }

    public void back(Player staff) {
        Location location = backLocations.remove(staff.getUniqueId());
        boolean loaded;
        try {
            // On Spigot the world is held weakly: if it has been unloaded,
            // getWorld() throws an exception instead of returning null.
            loaded = location != null && location.getWorld() != null;
        } catch (IllegalArgumentException unloaded) {
            loaded = false;
        }
        if (!loaded) {
            send(staff, dev.prisma.ac.gui.Lang.t("&cNessuna posizione a cui tornare.", "&cNo position to return to."));
            return;
        }
        staff.teleport(location);
        send(staff, dev.prisma.ac.gui.Lang.t("&7Tornato alla posizione di prima.", "&7Back to your previous position."));
    }

    /** When the staffer quits: no positions left forgotten in memory. */
    public void forget(UUID uuid) {
        backLocations.remove(uuid);
    }

    public boolean hasBack(Player staff) {
        return backLocations.containsKey(staff.getUniqueId());
    }

    /** Suspect's info card in chat. */
    public void info(CommandSender sender, Player target) {
        PlayerData data = plugin.getDataManager().get(target.getUniqueId());
        SuspicionService.Suspect s = suspicion.find(target.getUniqueId());
        double score = suspicion.scoreOf(target.getUniqueId());
        send(sender, "&8&m----------&r &c" + target.getName() + " &8&m----------");
        send(sender, dev.prisma.ac.gui.Lang.t("&7Sospetto: ", "&7Suspicion: ") + suspicion.color(score) + SuspicionService.round(score)
                + " &8(" + suspicion.level(score) + dev.prisma.ac.gui.Lang.t(", si dimezza ogni ", ", halves every ")
                + SuspicionService.round(suspicion.getHalfLifeMinutes()) + " min)");
        if (data != null) {
            send(sender, "&7Ping: &f" + data.getTransactionPing() + "ms &7VL: &f"
                    + MathUtil.round(data.getTotalVl(), 1) + dev.prisma.ac.gui.Lang.t(" &7VL punizioni: &f", " &7Punishment VL: &f")
                    + MathUtil.round(data.getPunishVl(), 1)
                    + dev.prisma.ac.gui.Lang.t(" &7In combattimento: &f", " &7In combat: &f") + (data.isInCombat(3000L) ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no"));
        }
        if (s == null || s.recent.isEmpty()) {
            send(sender, dev.prisma.ac.gui.Lang.t("&7Nessun flag recente.", "&7No recent flags."));
        } else {
            StringBuilder checks = new StringBuilder();
            for (Map.Entry<String, Integer> e : s.counts.entrySet()) {
                if (checks.length() > 0) {
                    checks.append("&7, ");
                }
                checks.append("&b").append(e.getKey()).append(" &7x").append(e.getValue());
            }
            send(sender, dev.prisma.ac.gui.Lang.t("&7Check (10 min): ", "&7Checks (10 min): ") + checks);
            send(sender, dev.prisma.ac.gui.Lang.t("&7Ultimi flag:", "&7Latest flags:"));
            for (SuspicionService.Flag flag : s.recent) {
                send(sender, "  &8" + SuspicionService.ago(flag.at) + " &b" + flag.check + " &7" + cut(flag.info, 60));
            }
        }
        if (sender instanceof Player && sender != target) {
            ((Player) sender).spigot().sendMessage(suspicion.line(
                    ChatColor.translateAlternateColorCodes('&', dev.prisma.ac.gui.Lang.t("&7Azioni: ", "&7Actions: ")), target.getName()));
        }
    }

    static String cut(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    static List<String> firstKeys(Map<String, Integer> counts, int max) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (out.size() >= max) {
                break;
            }
            out.add(e.getKey() + " x" + e.getValue());
        }
        return out;
    }

    private static void send(CommandSender sender, String message) {
        sender.sendMessage(ChatColor.translateAlternateColorCodes('&', message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("prisma.sus")) {
            return out;
        }
        if (args.length == 1) {
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(sub);
                }
            }
            return out;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("tp") || args[0].equalsIgnoreCase("info")
                || args[0].equalsIgnoreCase("clear"))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            // Suspects first, in score order: they are the ones you are looking for.
            for (SuspicionService.Suspect s : suspicion.snapshot()) {
                if (s.isOnline() && s.name.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(s.name);
                }
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (!out.contains(player.getName())
                        && player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(player.getName());
                }
            }
            if (args[0].equalsIgnoreCase("clear") && "all".startsWith(prefix)) {
                out.add("all");
            }
        }
        return out;
    }
}
