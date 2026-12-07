package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.menu.ConfirmMenu;
import dev.prisma.ac.gui.menu.PunishMenu;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The staff punishment commands. /ban does everything:
 * <pre>
 *   /ban &lt;player&gt;                         menu: suggested reasons + "ban inventato adesso" (ad-hoc ban)
 *   /ban &lt;player&gt; &lt;reason&gt;                a suggested reason (in game it asks for confirmation)
 *   /ban &lt;player&gt; &lt;duration&gt; [reason...]  ad-hoc ban: 7d, 12h, 30m, 2w, 1mo, perm
 *   /ban &lt;player&gt; &lt;free text...&gt;          like Minecraft's /ban: permanent with that reason
 *   /unban &lt;player&gt;
 *   /kick &lt;player&gt; [reason...]
 * </pre>
 * Aliases: /punish, /pban (= /ban), /punban, /pkick.
 */
public final class PunishCommands implements CommandExecutor, TabCompleter {

    private static final List<String> DURATIONS = Arrays.asList("1h", "12h", "1d", "3d", "7d", "14d", "30d", "perm");

    private final PrismaPlugin plugin;

    public PunishCommands(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = canonical(command.getName());
        String used = label.contains(":") ? label.substring(label.indexOf(':') + 1) : label;
        StaffPunishments staff = plugin.getStaff().getPunishments();
        String by = sender instanceof Player ? sender.getName() : "Console";

        switch (name) {
            case "ban": {
                if (args.length == 0) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: &f/", "&cUsage: &f/") + used + dev.prisma.ac.gui.Lang.t(" <giocatore> &7(menu)  &f/", " <player> &7(menu)  &f/") + used
                            + dev.prisma.ac.gui.Lang.t(" <giocatore> <durata> [motivo]", " <player> <duration> [reason]"));
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&7Durate: &f7 &8(giorni)&f, 7d, 12h, 30m, 2w, 1mo, perm  &7Motivi: &f", "&7Durations: &f7 &8(days)&f, 7d, 12h, 30m, 2w, 1mo, perm  &7Reasons: &f") + reasonIds());
                    return true;
                }
                String target = args[0];
                if (args.length == 1) {
                    if (sender instanceof Player) {
                        new PunishMenu(plugin, (Player) sender, null, target).open();
                    } else {
                        // like Minecraft's /ban (other plugins and scripts use it this way)
                        result(sender, staff.ban(target, dev.prisma.ac.gui.Lang.t("Bannato da un operatore", "Banned by an operator"), 0L, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON));
                    }
                    return true;
                }
                // Duration first: "/ban Mario 7d uso di reach" is an ad-hoc ban.
                long duration = Text.parseDuration(args[1]);
                if (duration >= 0) {
                    if (!sender.hasPermission("prisma.ban")) {
                        Text.send(sender, dev.prisma.ac.gui.Lang.t("&cPer un ban inventato serve prisma.ban: usa un motivo suggerito.", "&cA custom ban needs prisma.ban: use a suggested reason."));
                        return true;
                    }
                    if (duration > 0 && duration < 60_000L) {
                        Text.send(sender, dev.prisma.ac.gui.Lang.t("&cDurata troppo corta: il minimo e' 1m.", "&cDuration too short: the minimum is 1m."));
                        return true;
                    }
                    String reason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                            : "Cheating";
                    result(sender, staff.ban(target, reason, duration, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON));
                    return true;
                }
                // Then a suggested reason: "/ban Mario killaura".
                PunishReason reason = staff.getReason(args[1]);
                if (reason != null) {
                    Runnable apply = () -> result(sender, staff.apply(target, reason, by));
                    if (sender instanceof Player) {
                        long next = staff.nextDuration(target, reason);
                        String what = reason.getType() == PunishReason.Type.BAN
                                ? "Ban " + Text.formatDuration(next) : reason.getType().label();
                        new ConfirmMenu(plugin, (Player) sender, null, what + dev.prisma.ac.gui.Lang.t(" a ", ": ") + target,
                                List.of(dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + reason.getReason()), apply).open();
                    } else {
                        apply.run();
                    }
                    return true;
                }
                // Free text, like Minecraft's /ban: permanent with that reason.
                String text = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (!sender.hasPermission("prisma.ban")) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cNon capisco '", "&cI don't understand '") + args[1] + dev.prisma.ac.gui.Lang.t("'. &7Scrivi un motivo suggerito: &f", "'. &7Write a suggested reason: &f")
                            + reasonIds());
                    return true;
                }
                if (sender instanceof Player) {
                    new ConfirmMenu(plugin, (Player) sender, null, dev.prisma.ac.gui.Lang.t("Ban permanente a ", "Permanent ban for ") + target,
                            List.of(dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + text,
                                    dev.prisma.ac.gui.Lang.t("&8Per una durata: /", "&8For a duration: /") + used + " " + target + " 7d " + text),
                            () -> result(sender, staff.ban(target, text, 0L, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON))).open();
                } else {
                    result(sender, staff.ban(target, text, 0L, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON));
                }
                return true;
            }

            case "unban": {
                if (args.length < 1) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + used + dev.prisma.ac.gui.Lang.t(" <giocatore>", " <player>"));
                    return true;
                }
                result(sender, staff.unban(args[0], by));
                return true;
            }

            case "kick": {
                if (args.length < 1) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + used + dev.prisma.ac.gui.Lang.t(" <giocatore> [motivo]", " <player> [reason]"));
                    return true;
                }
                String reason = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                        : dev.prisma.ac.gui.Lang.t("Comportamento sospetto", "Suspicious behavior");
                result(sender, staff.kick(args[0], reason, by, dev.prisma.ac.log.DataFiles.CUSTOM_REASON));
                return true;
            }

            default:
                return false;
        }
    }

    private void result(CommandSender sender, String error) {
        if (error != null) {
            Text.prefixed(sender, "&c" + error);
        } else if (!(sender instanceof Player) || !sender.hasPermission("prisma.punish")) {
            // in-game staff already see the general notification
            Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&aFatto.", "&aDone."));
        }
    }

    private String reasonIds() {
        List<String> ids = new ArrayList<>();
        for (PunishReason reason : plugin.getStaff().getPunishments().getReasons()) {
            ids.add(reason.getId());
        }
        return String.join(", ", ids);
    }

    /** 0.12.1: the commands in plugin.yml are called pban, punban, pkick (/ban /unban /kick are shortcuts). */
    private static String canonical(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        switch (n) {
            case "pban":
                return "ban";
            case "punban":
                return "unban";
            case "pkick":
                return "kick";
            default:
                return n;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String name = canonical(command.getName());
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                options.add(player.getName());
            }
        } else if (args.length == 2 && name.equals("ban")) {
            for (PunishReason reason : plugin.getStaff().getPunishments().getReasons()) {
                options.add(reason.getId());
            }
            if (sender.hasPermission("prisma.ban")) {
                options.addAll(DURATIONS);
            }
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(prefix));
        return options;
    }
}
