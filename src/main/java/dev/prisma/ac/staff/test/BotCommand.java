package dev.prisma.ac.staff.test;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.staff.Text;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 0.12: /bot - the invisible bot test (see BotTest).
 *
 * <pre>
 *   /bot check &lt;player&gt;      invisible bot above the back of their head for a few seconds
 *   /bot stop &lt;player&gt;       removes the bot (or the test in progress) immediately
 *   /bot list                who has a bot on them right now
 * </pre>
 */
public final class BotCommand implements CommandExecutor, TabCompleter {

    private final PrismaPlugin plugin;

    public BotCommand(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("prisma.test")) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
            return true;
        }
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        ActiveTests tests = plugin.getStaff().getTests();
        switch (sub) {
            case "check":
            case "checks":
            case "test":
            case "prova": {
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + label + dev.prisma.ac.gui.Lang.t(" check <giocatore>", " check <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                String error = tests.start("bot", target,
                        sender instanceof Player ? ((Player) sender).getUniqueId() : null, false);
                if (error != null) {
                    send(sender, "&c" + error);
                } else if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Prova avviata: il risultato arriva nel log e allo staff con gli alert.", "&7Test started: the result goes to the log and to staff with alerts on."));
                }
                return true;
            }
            case "stop": {
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + label + dev.prisma.ac.gui.Lang.t(" stop <giocatore>", " stop <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                String stopped = target == null ? null : tests.stop(target.getUniqueId());
                send(sender, stopped == null ? dev.prisma.ac.gui.Lang.t("&7Nessuna prova in corso su &f", "&7No test running on &f") + args[1] + "&7."
                        : dev.prisma.ac.gui.Lang.t("&7Prova ", "&7Test ") + stopped + dev.prisma.ac.gui.Lang.t(" su &f", " on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7fermata.", " &7stopped."));
                return true;
            }
            case "list": {
                List<String> names = tests.botTargets();
                send(sender, names.isEmpty() ? dev.prisma.ac.gui.Lang.t("&7Nessun bot in giro adesso.", "&7No bots around right now.")
                        : dev.prisma.ac.gui.Lang.t("&7Bot addosso a: &f", "&7Bots on: &f") + String.join("&7, &f", names));
                return true;
            }
            default:
                send(sender, "&8&m--------------------");
                send(sender, "&b/" + label + dev.prisma.ac.gui.Lang.t(" check <giocatore> &8- &7bot invisibile sopra la sua nuca: solo un", " check <player> &8- &7invisible bot above the back of their head: only a"));
                send(sender, dev.prisma.ac.gui.Lang.t("&7  killaura lo colpisce (il risultato arriva a te)", "&7  killaura hits it (the result comes to you)"));
                send(sender, "&b/" + label + dev.prisma.ac.gui.Lang.t(" stop <giocatore> &8- &7toglie il bot subito", " stop <player> &8- &7removes the bot right away"));
                send(sender, "&b/" + label + dev.prisma.ac.gui.Lang.t(" list &8- &7chi ha un bot addosso adesso", " list &8- &7who has a bot on them right now"));
                send(sender, dev.prisma.ac.gui.Lang.t("&7Automatico: &f/prisma settings &7-> Prove attive", "&7Automatic: &f/prisma settings &7-> Active tests"));
                send(sender, "&8&m--------------------");
                return true;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("prisma.test")) {
            return out;
        }
        if (args.length == 1) {
            for (String sub : new String[]{"check", "stop", "list"}) {
                if (sub.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(sub);
                }
            }
        } else if (args.length == 2 && !args[0].equalsIgnoreCase("list")) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(p.getName());
                }
            }
        }
        return out;
    }

    private static void send(CommandSender sender, String message) {
        sender.sendMessage(Text.color(message));
    }
}
