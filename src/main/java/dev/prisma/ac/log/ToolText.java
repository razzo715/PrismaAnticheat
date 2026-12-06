package dev.prisma.ac.log;

import dev.prisma.ac.data.CheckGate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.ExactEngine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The text of the staff tools' commands ({@code /prisma logs}, {@code stats}, {@code exempt}, {@code physics}),
 * shared by the Bukkit plugin and the Fabric mod: each platform finds the player, sends the lines and turns the
 * {@link Button}s into its own clickable text. Lines use {@code &} color codes.
 */
public final class ToolText {

    /** The prefix of the staff tools' messages. */
    public static final String PREFIX = "&8[&bPrisma&8] ";

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss");

    private ToolText() {
    }

    /** A clickable piece of text: what it shows, the command it runs, the text shown on hover. */
    public record Button(String label, String command, String hover) {
    }

    // ------------------------------------------------------------------
    // /prisma logs <player> [check|category] [page]
    // ------------------------------------------------------------------

    /** The filter (null = every check) and the page (from 0) of a logs request. */
    public record LogsQuery(String check, int page) {
    }

    public static String logsUsage() {
        return Lang.t("&cUso: /prisma logs <giocatore> [check|categoria] [pagina]",
                "&cUsage: /prisma logs <player> [check|category] [page]");
    }

    public static String logsUnknown(String name) {
        return "&c" + name + Lang.t(" non ha flag registrati (o il nome e' sbagliato).",
                " has no recorded flags (or the name is wrong).");
    }

    public static String logsError(Throwable error) {
        return Lang.t("&cStorico non leggibile: ", "&cCould not read the history: ") + error.getMessage();
    }

    /** The arguments after the player's name: a number is the page, anything else the filter ("all" = none). */
    public static LogsQuery logsQuery(String[] args, int from) {
        String filter = null;
        int page = 0;
        for (int i = from; i < args.length; i++) {
            try {
                page = Math.max(0, Integer.parseInt(args[i]) - 1);
            } catch (NumberFormatException notANumber) {
                filter = args[i].equalsIgnoreCase("all") || args[i].equalsIgnoreCase("tutti") || args[i].equals("*")
                        ? null : args[i];
            }
        }
        return new LogsQuery(filter, page);
    }

    public static String logsHeader(FlagLog.Page page, String check) {
        return Lang.t("&8&m----------&r &bFlag di &f", "&8&m----------&r &bFlags of &f") + page.name() + " &8("
                + page.total() + (check == null ? "" : Lang.t(" di ", " for ") + check) + Lang.t(", pagina ", ", page ")
                + (page.page() + 1) + "/" + page.pages() + ") &8&m----------";
    }

    /** The line under the header (no flags, or the time span), null if there is none. */
    public static String logsSummary(FlagLog.Page page, String check) {
        if (page.total() == 0) {
            return check == null ? Lang.t("&7Nessun flag registrato.", "&7No flags recorded.")
                    : Lang.t("&7Nessun flag di &f", "&7No flags for &f") + check + "&7.";
        }
        if (check == null) {
            return Lang.t("&7Dal &f", "&7From &f") + date(page.first()) + Lang.t(" &7al &f", " &7to &f")
                    + date(page.last());
        }
        return null;
    }

    /** What comes before the {@link #logsChecks} buttons on their line. */
    public static String logsChecksLabel() {
        return "&7Check: ";
    }

    /** The most frequent checks, each a button that filters on it. */
    public static List<Button> logsChecks(FlagLog.Page page) {
        List<Button> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : page.perCheck().entrySet()) {
            if (out.size() >= 8) {
                break;
            }
            out.add(new Button("&b" + e.getKey() + " &f" + e.getValue() + "  ",
                    "/prisma logs " + page.name() + " " + e.getKey(),
                    Lang.t("&7Solo i flag di &f", "&7Only the flags of &f") + e.getKey()));
        }
        return out;
    }

    /** One flag of the page, shortened to one line. */
    public static String logsEntry(FlagLog.Entry e) {
        String info = e.info().length() > 60 ? e.info().substring(0, 57) + "..." : e.info();
        return "&8" + date(e.time()) + " &b" + e.check() + " &7" + info;
    }

    /** The whole flag, shown on hover. */
    public static String logsEntryHover(FlagLog.Entry e) {
        return "&b" + e.category() + " &f" + e.check()
                + "\n&7" + e.info()
                + Lang.t("\n\n&7Quando: &f", "\n\n&7When: &f") + date(e.time())
                + Lang.t("\n&7VL totale: &f", "\n&7Total VL: &f") + e.vl()
                + "\n&7Ping: &f" + e.ping() + " ms"
                + Lang.t("\n&7Mondo: &f", "\n&7World: &f") + e.world();
    }

    /** Previous page, next page, remove the filter: the buttons that apply. */
    public static List<Button> logsNav(FlagLog.Page page, String check) {
        List<Button> out = new ArrayList<>();
        String base = "/prisma logs " + page.name() + (check == null ? "" : " " + check) + " ";
        if (page.page() > 0) {
            out.add(new Button(Lang.t("&a[« Precedente] ", "&a[« Previous] "), base + page.page(),
                    Lang.t("&7Pagina ", "&7Page ") + page.page()));
        }
        if (page.page() + 1 < page.pages()) {
            out.add(new Button(Lang.t("&a[Successiva »] ", "&a[Next »] "), base + (page.page() + 2),
                    Lang.t("&7Pagina ", "&7Page ") + (page.page() + 2)));
        }
        if (check != null) {
            out.add(new Button(Lang.t("&e[Tutti i check] ", "&e[All checks] "), "/prisma logs " + page.name(),
                    Lang.t("&7Togli il filtro", "&7Remove the filter")));
        }
        return out;
    }

    public static String date(long millis) {
        return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(WHEN);
    }

    // ------------------------------------------------------------------
    // /prisma stats [1h|6h|24h]
    // ------------------------------------------------------------------

    /** 1h, 6h, 24h (or just the number): the window in ms. */
    public static long window(String arg) {
        if (arg == null) {
            return 3_600_000L;
        }
        String clean = arg.toLowerCase(Locale.ROOT).replace("h", "").replace("ore", "").trim();
        try {
            int hours = Integer.parseInt(clean);
            return Math.max(1, Math.min(24, hours)) * 3_600_000L;
        } catch (NumberFormatException notANumber) {
            return 3_600_000L;
        }
    }

    /** The colored dot for a check's health. */
    public static String health(FlagStats.Row r, double warnPercent) {
        if (r.percent() >= warnPercent) {
            return "&c●";
        }
        if (r.percent() >= warnPercent / 2.0 || r.fpWindow() > 0) {
            return "&e●";
        }
        return "&a●";
    }

    /** The statistics as text: a header, then one line per check that flagged in the window. */
    public static List<String> stats(FlagStats stats, long window, long now, double warnPercent) {
        List<String> out = new ArrayList<>();
        List<FlagStats.Row> rows = stats.rows(window, now);
        long covered = stats.coveredMs(window, now);
        // right after startup there is less than a minute of data: duration(0) would say "permanente" (permanent)
        String data = covered >= window ? ""
                : covered < 60_000L ? Lang.t(", dati da meno di un minuto", ", less than a minute of data")
                : Lang.t(", dati di ", ", data for ") + duration(covered);
        out.add(Lang.t("&bStatistiche dei check &8(ultime ", "&bCheck statistics &8(last ") + window / 3_600_000L
                + " h" + data + ")");
        if (rows.isEmpty()) {
            out.add(Lang.t("&7Nessun flag.", "&7No flags."));
        }
        for (FlagStats.Row r : rows) {
            out.add(health(r, warnPercent) + " &f" + r.check() + " &7" + r.flags() + Lang.t(" flag, ", " flags, ")
                    + r.players() + "/" + r.online() + Lang.t(" giocatori (", " players (") + Math.round(r.percent()) + "%)"
                    + (r.fpTotal() + r.tpTotal() > 0 ? Lang.t(", precisione &f", ", precision &f")
                    + Tuning.percent(r.precision()) + " &8(" + r.tpTotal() + Lang.t(" giusti, ", " correct, ")
                    + r.fpTotal() + Lang.t(" falsi)", " false)") : ""));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // /prisma exempt <player> [<check|category|*> <seconds> | off]
    // ------------------------------------------------------------------

    public static String exemptUsage() {
        return Lang.t("&cUso: /prisma exempt <giocatore> <check|categoria|*> <secondi>  oppure  off",
                "&cUsage: /prisma exempt <player> <check|category|*> <seconds>  or  off");
    }

    /**
     * Applies {@code /prisma exempt} to a player already found and returns the answer for the staff.
     *
     * @param what    check, category, {@code *} or {@code off}; null = show the current exemptions
     * @param seconds how long; null = missing
     */
    public static String exempt(PlayerData data, String name, String what, String seconds, long now) {
        return exempt(data, name, what, seconds, now, null, null);
    }

    /**
     * The same, written to the staff log ({@link StaffAudit}) when it changes something.
     *
     * @param actor   who ran the command (null = nobody to log)
     * @param actorId their UUID, null for the console
     */
    public static String exempt(PlayerData data, String name, String what, String seconds, long now, String actor,
                                java.util.UUID actorId) {
        if (what == null) {
            return "&7" + name + ": " + describeGate(data, now);
        }
        if (what.equalsIgnoreCase("off")) {
            data.getGate().unexempt(CheckGate.ALL);
            if (actor != null) {
                StaffAudit.log(actor, actorId, StaffAudit.EXEMPT_OFF, name, "");
            }
            return PREFIX + Lang.t("&7Esenzioni di &f", "&7Exemptions of &f") + name + Lang.t(" &7tolte.", " &7removed.");
        }
        if (seconds == null) {
            return Lang.t("&cUso: /prisma exempt ", "&cUsage: /prisma exempt ") + name + " " + what
                    + Lang.t(" <secondi>", " <seconds>");
        }
        double value;
        try {
            value = Double.parseDouble(seconds);
        } catch (NumberFormatException wrong) {
            value = Double.NaN;
        }
        if (!Double.isFinite(value)) {
            return Lang.t("&cSecondi non validi: ", "&cInvalid seconds: ") + seconds;
        }
        value = Math.max(0.05, Math.min(3600.0, value));
        data.getGate().exempt(what, (long) (value * 1000.0), now);
        if (actor != null) {
            StaffAudit.log(actor, actorId, StaffAudit.EXEMPT, name,
                    CheckGate.key(what) + " " + StaffAudit.seconds((long) (value * 1000.0)));
        }
        return PREFIX + "&f" + name + Lang.t(" &7esentato da &f", " &7exempt from &f") + CheckGate.key(what)
                + Lang.t(" &7per &f", " &7for &f") + number(value) + " s&7.";
    }

    /** A player's exemptions and zone, in one line (also for /prisma info). */
    public static String describeGate(PlayerData data, long now) {
        Map<String, Long> active = data.getGate().activeExemptions(now);
        StringBuilder out = new StringBuilder();
        if (active.isEmpty()) {
            out.append(Lang.t("&7nessuna esenzione", "&7no exemptions"));
        } else {
            out.append(Lang.t("&eesentato da ", "&eexempt from "));
            boolean first = true;
            for (Map.Entry<String, Long> e : active.entrySet()) {
                out.append(first ? "" : ", ").append("&f").append(e.getKey()).append(" &8(")
                        .append(Math.max(1L, e.getValue() / 1000L)).append(" s)&e");
                first = false;
            }
        }
        if (!data.getGate().getZone().isEmpty()) {
            out.append(Lang.t("&7; zona &f", "&7; zone &f")).append(data.getGate().getZoneLabel())
                    .append(Lang.t(" &7senza &f", " &7without &f")).append(String.join(", ", data.getGate().getZone()));
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // /prisma physics <player>
    // ------------------------------------------------------------------

    public static String physicsUsage() {
        return Lang.t("&cUso: /prisma fisica <giocatore>", "&cUsage: /prisma physics <player>");
    }

    /** The exact engine's statistics for a player, to tune it on real players. */
    public static List<String> physics(PlayerData data) {
        List<String> out = new ArrayList<>();
        out.add("&8&m--------------------");
        out.add(Lang.t("&7Motore esatto di &f", "&7Exact engine of &f") + data.getName()
                + Lang.t(" &8(fase 1: terra e aria, client 1.21.2+)", " &8(phase 1: ground and air, client 1.21.2+)"));
        out.addAll(data.getExactEngine().getStats().lines());
        // the one-way switch of a 774 client to the 26.x rules (ViaFabricPlus)
        String vfp26 = data.getExactEngine().getVfp26Note();
        if (vfp26 != null) {
            out.add(Lang.t("&7Fisica: &f", "&7Physics: &f") + vfp26);
        }
        ExactEngine.Result last = data.getExactEngine().getLast();
        if (last != null) {
            out.add(Lang.t("&7Ultimo tick: ", "&7Last tick: ") + (last.judged
                    ? Lang.t("&fscarto ", "&foffset ") + String.format(Locale.ROOT, "%.5f", last.offset) + " &8" + last.variant
                    : Lang.t("&8non giudicato (", "&8not judged (") + last.reason + ")"));
        }
        out.add(Lang.t("&8Onesti: quasi tutti gli scarti sotto 0.001. Se no, mandami queste righe.",
                "&8Legit players: nearly all offsets below 0.001. If not, send me these lines."));
        return out;
    }

    // ------------------------------------------------------------------
    // numbers and durations
    // ------------------------------------------------------------------

    /** Number without useless zeros: 4.0 -> "4", 0.050 -> "0.05". */
    public static String number(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e12) {
            return String.valueOf((long) value);
        }
        return BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /** "30 giorni", "12 ore", "1 giorno e 6 ore", "permanente" (30 days, 12 hours, 1 day and 6 hours, permanent). */
    public static String duration(long millis) {
        if (millis <= 0L) {
            return Lang.t("permanente", "permanent");
        }
        long minutes = Math.max(1L, Math.round(millis / 60_000.0));
        long days = minutes / 1440L;
        long hours = (minutes % 1440L) / 60L;
        long mins = minutes % 60L;
        List<String> parts = new ArrayList<>();
        if (days > 0) {
            parts.add(days + (days == 1 ? Lang.t(" giorno", " day") : Lang.t(" giorni", " days")));
        }
        if (hours > 0) {
            parts.add(hours + (hours == 1 ? Lang.t(" ora", " hour") : Lang.t(" ore", " hours")));
        }
        if (mins > 0 && days == 0) {
            parts.add(mins + (mins == 1 ? Lang.t(" minuto", " minute") : Lang.t(" minuti", " minutes")));
        }
        return String.join(Lang.t(" e ", " and "), parts);
    }
}
