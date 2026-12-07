package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.command.ToolsCommand;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.staff.StaffTools;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * /prisma stats: the health of the checks on real players.
 *
 * One item per check, noisiest first: flags per hour, how many distinct players
 * it flagged out of how many were online, false positives marked by
 * staff. Red = it flags a share of the server too large to be
 * made of cheaters: it needs tuning (click: opens its menu).
 */
public final class StatsMenu extends Menu {

    private static final long[] WINDOWS = {3_600_000L, 6 * 3_600_000L, 24 * 3_600_000L};

    private final Menu parent;
    private long window;
    private int page;

    public StatsMenu(PrismaPlugin plugin, Player viewer, Menu parent, long window) {
        super(plugin, viewer);
        this.parent = parent;
        this.window = window;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Statistiche dei check &7(", "&8Check statistics &7(") + window / 3_600_000L + " h)";
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        StaffTools tools = plugin.getTools();
        long now = System.currentTimeMillis();
        List<FlagStats.Row> rows = tools.getStats().rows(window, now);
        long covered = tools.getStats().coveredMs(window, now);
        double hours = Math.max(1.0 / 60.0, covered / 3_600_000.0);
        double warn = tools.getWarnPercent();
        int pages = Math.max(1, (rows.size() + 44) / 45);
        page = Math.max(0, Math.min(page, pages - 1));

        for (int i = 0; i < 45; i++) {
            int index = page * 45 + i;
            if (index >= rows.size()) {
                break;
            }
            FlagStats.Row r = rows.get(index);
            String dot = ToolsCommand.health(r, warn);
            String material = dot.startsWith("&c") ? "RED_DYE" : dot.startsWith("&e") ? "YELLOW_DYE" : "LIME_DYE";
            List<String> lore = new ArrayList<>();
            lore.add(dev.prisma.ac.gui.Lang.t("&7Categoria: &f", "&7Category: &f") + r.category());
            lore.add(dev.prisma.ac.gui.Lang.t("&7Flag: &f", "&7Flags: &f") + r.flags() + " &8(" + Text.number(r.flags() / hours) + dev.prisma.ac.gui.Lang.t(" all'ora)", " per hour)"));
            lore.add(dev.prisma.ac.gui.Lang.t("&7Giocatori segnalati: &f", "&7Players flagged: &f") + r.players() + dev.prisma.ac.gui.Lang.t("&7 su &f", "&7 of &f") + r.online() + " &7online");
            lore.add("&7= " + dot.substring(0, 2) + Math.round(r.percent()) + dev.prisma.ac.gui.Lang.t("% &7del server", "% &7of the server"));
            if (r.fpTotal() + r.tpTotal() > 0) {
                // 0.12.1: the staff's [V]/[F] votes
                lore.add(dev.prisma.ac.gui.Lang.t("&7Precisione: &f", "&7Precision: &f") + dev.prisma.ac.log.Tuning.percent(r.precision()) + " &8(" + r.tpTotal()
                        + dev.prisma.ac.gui.Lang.t(" giusti, ", " correct, ") + r.fpTotal() + dev.prisma.ac.gui.Lang.t(" falsi; oggi ", " false; today ") + r.tpWindow() + "/" + r.fpWindow() + ")");
            }
            lore.add("");
            if (r.percent() >= warn) {
                lore.add(dev.prisma.ac.gui.Lang.t("&cSegnala troppa gente per essere solo cheater:", "&cFlags too many people for them all to be cheaters:"));
                lore.add(dev.prisma.ac.gui.Lang.t("&cprobabilmente e' tarato male o un plugin fa", "&cit is probably badly tuned or a plugin does"));
                lore.add(dev.prisma.ac.gui.Lang.t("&cqualcosa che il check non conosce.", "&csomething the check does not know about."));
            } else if (r.fpTotal() + r.tpTotal() > 0 && r.precision() < dev.prisma.ac.log.Tuning.OK) {
                lore.add(dev.prisma.ac.gui.Lang.t("&eLo staff ha votato troppi falsi positivi:", "&eThe staff voted too many false positives:"));
                lore.add(dev.prisma.ac.gui.Lang.t("&econsigli su /prisma taratura ", "&eadvice in /prisma tuning ") + r.check());
            } else if (r.fpWindow() > 0) {
                lore.add(dev.prisma.ac.gui.Lang.t("&eLo staff ha segnato falsi positivi: controlla", "&eThe staff marked false positives: check"));
                lore.add(dev.prisma.ac.gui.Lang.t("&ei dettagli con /prisma logs <giocatore> ", "&ethe details with /prisma logs <player> ") + r.check());
            } else {
                lore.add(dev.prisma.ac.gui.Lang.t("&aNella norma.", "&aWithin normal range."));
            }
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&eClick: impostazioni del check", "&eClick: check settings"));
            final String name = r.check();
            set(i, Items.of(material, dot + " &f" + name, lore),
                    click -> new CheckMenu(plugin, viewer, this, name).open());
        }
        if (rows.isEmpty()) {
            set(22, Items.of("LIME_DYE", dev.prisma.ac.gui.Lang.t("&aNessun flag", "&aNo flags"),
                    dev.prisma.ac.gui.Lang.t("&7Nessun check ha segnalato qualcuno", "&7No check has flagged anyone"), dev.prisma.ac.gui.Lang.t("&7nelle ultime ", "&7in the last ") + window / 3_600_000L + dev.prisma.ac.gui.Lang.t(" ore.", " hours.")));
        }

        back(45, parent);
        int next = 0;
        for (int k = 0; k < WINDOWS.length; k++) {
            if (WINDOWS[k] == window) {
                next = (k + 1) % WINDOWS.length;
            }
        }
        final long nextWindow = WINDOWS[next];
        set(47, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bFinestra: &f", "&bWindow: &f") + window / 3_600_000L + dev.prisma.ac.gui.Lang.t(" ore", " hours"),
                (covered < 60_000L ? dev.prisma.ac.gui.Lang.t("&7Dati da meno di un minuto", "&7Less than a minute of data")
                        : dev.prisma.ac.gui.Lang.t("&7Dati degli ultimi &f", "&7Data from the last &f") + Text.formatDuration(covered))
                        + (covered < window ? dev.prisma.ac.gui.Lang.t(" &8(dall'avvio)", " &8(since startup)") : ""),
                "",
                "&eClick: " + nextWindow / 3_600_000L + dev.prisma.ac.gui.Lang.t(" ore", " hours")), click -> {
            window = nextWindow;
            page = 0;
            redraw();
        });
        set(49, Items.of("BOOK", dev.prisma.ac.gui.Lang.t("&bCome leggerla", "&bHow to read it"),
                dev.prisma.ac.gui.Lang.t("&7Conta QUANTI GIOCATORI diversi un check", "&7Counts HOW MANY different PLAYERS a check"),
                dev.prisma.ac.gui.Lang.t("&7segnala su quanti erano online.", "&7flags out of those who were online."),
                dev.prisma.ac.gui.Lang.t("&a\u25CF &7sotto il ", "&a\u25CF &7below ") + Math.round(warn / 2) + dev.prisma.ac.gui.Lang.t("%   &e\u25CF &7fino al ", "%   &e\u25CF &7up to ") + Math.round(warn)
                        + dev.prisma.ac.gui.Lang.t("% o falsi positivi", "% or false positives"),
                dev.prisma.ac.gui.Lang.t("&c\u25CF &7dal ", "&c\u25CF &7from ") + Math.round(warn) + dev.prisma.ac.gui.Lang.t("% in su: quasi certamente", "% up: almost certainly"),
                dev.prisma.ac.gui.Lang.t("&7non sono tutti cheater.", "&7not all of them are cheaters."),
                "",
                dev.prisma.ac.gui.Lang.t("&7Sugli alert, &a[V] &7giusto e &c[F] &7falso positivo:", "&7On alerts, &a[V] &7correct and &c[F] &7false positive:"),
                dev.prisma.ac.gui.Lang.t("&7la precisione finisce qui, i consigli sulle", "&7the precision ends up here, the advice on"),
                dev.prisma.ac.gui.Lang.t("&7soglie in /prisma taratura (flags/verdicts.log).", "&7thresholds in /prisma tuning (flags/verdicts.log)."),
                dev.prisma.ac.gui.Lang.t("&8Soglia: stats.warnPercent nel config.", "&8Threshold: stats.warnPercent in the config.")));
        pager(52, page, pages, p -> {
            page = p;
            redraw();
        });
        fillRow(5);
    }
}
