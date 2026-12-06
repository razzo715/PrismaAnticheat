package dev.prisma.ac.vanish;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * /vanish              enters or leaves vanish
 * /vanish &lt;player&gt;     does it to another player (prisma.vanish.others)
 * /vanish list         who is in vanish right now (prisma.vanish.see)
 */
public final class VanishCommand implements CommandExecutor, TabCompleter {

    private final VanishService vanish;

    public VanishCommand(VanishService vanish) {
        this.vanish = vanish;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("prisma.vanish")) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("list")) {
            if (!sender.hasPermission(VanishService.SEE_PERMISSION)) {
                send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
                return true;
            }
            List<String> names = vanish.onlineVanishedNames();
            send(sender, names.isEmpty() ? dev.prisma.ac.gui.Lang.t("&7Nessuno e' in vanish.", "&7Nobody is in vanish.")
                    : "&7In vanish &8(" + names.size() + ")&7: &b" + String.join("&7, &b", names));
            return true;
        }
        if (args.length >= 1) {
            if (!sender.hasPermission("prisma.vanish.others")) {
                send(sender, dev.prisma.ac.gui.Lang.t("&cNon puoi mettere in vanish altri giocatori.", "&cYou cannot vanish other players."));
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[0]);
            if (target == null) {
                send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                return true;
            }
            boolean now = vanish.toggle(target);
            dev.prisma.ac.staff.Audit.log(sender, now ? dev.prisma.ac.log.StaffAudit.VANISH
                    : dev.prisma.ac.log.StaffAudit.UNVANISH, target.getName(), "");
            send(sender, "&7" + target.getName() + (now ? dev.prisma.ac.gui.Lang.t(" &bora e' in vanish.", " &bis now in vanish.") : dev.prisma.ac.gui.Lang.t(" &cnon e' piu' in vanish.", " &cis no longer in vanish.")));
            return true;
        }
        if (!(sender instanceof Player)) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cUso da console: /", "&cConsole usage: /") + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + " <player>");
            return true;
        }
        Player player = (Player) sender;
        boolean now = vanish.toggle(player);
        send(player, now
                ? dev.prisma.ac.gui.Lang.t("&8[&bVanish&8] &7Sei &bin vanish&7: sparito anche dalla tab. Chi ha &fprisma.vanish.see &7ti vede.", "&8[&bVanish&8] &7You are &bin vanish&7: hidden from the tab list too. Anyone with &fprisma.vanish.see &7can see you.")
                : dev.prisma.ac.gui.Lang.t("&8[&bVanish&8] &7Sei di nuovo &cvisibile&7.", "&8[&bVanish&8] &7You are once again &cvisible&7."));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length != 1 || !sender.hasPermission("prisma.vanish")) {
            return out;
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        if ("list".startsWith(prefix) && sender.hasPermission(VanishService.SEE_PERMISSION)) {
            out.add("list");
        }
        if (sender.hasPermission("prisma.vanish.others")) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(player.getName());
                }
            }
        }
        return out;
    }

    private static void send(CommandSender sender, String message) {
        sender.sendMessage(ChatColor.translateAlternateColorCodes('&', message));
    }
}
