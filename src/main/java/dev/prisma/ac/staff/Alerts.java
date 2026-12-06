package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.punish.PunishmentService;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Clickable alerts for staff.
 *
 * Hovering the alert shows check, detail, VL and ping;
 * clicking it runs {@code alert-click} (by default {@code /punish %player%}:
 * the punishment menu for that player). 0.12.1: [V] and [F] tell whether the alert
 * was right or wrong (check precision, /prisma taratura). With punishments in manual mode, when
 * a player reaches a step of the ladder a message arrives with
 * [PUNISCI] (and [APPLICA] if the step specifies a reason).
 *
 * Everything from the MAIN THREAD.
 */
public final class Alerts {

    private final PrismaPlugin plugin;
    /** 0.12: repeated flags in a single line ("x12 (5s)"). */
    private final AlertGroups groups = new AlertGroups();
    /** 0.12: mute a player / follow only that player, per staff member. */
    private final AlertFilters filters = new AlertFilters();

    public Alerts(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * The alert message. Placeholders: %player% %check% %info% %vl% (colored
     * by severity: green, yellow, red) %ping% %tps% %client-brand%.
     */
    public String format(PlayerData data, Check check, String info) {
        return format(plugin.getSettings().getAlertFormat(), data.getUuid(), data.getName(),
                check.getCategory() + " " + check.getName(), info, data.getTotalVl(), data.getTransactionPing(), 1, 0L);
    }

    /** The format with all the placeholders, including %count% and %seconds% of the summary. */
    private String format(String pattern, UUID uuid, String name, String check, String info, double vl, int ping,
                          int count, long spanMs) {
        org.bukkit.configuration.file.FileConfiguration cfg = plugin.getConfig();
        String color = "";
        if (cfg.getBoolean("alert-severity.enabled", true)) {
            double medium = cfg.getDouble("alert-severity.medium", 5.0);
            double high = cfg.getDouble("alert-severity.high", 15.0);
            color = vl >= high ? "&c" : vl >= medium ? "&e" : "&a";
        }
        String brand = plugin.getStaff().getBrands().brand(uuid);
        String text = pattern
                .replace("%player%", name)
                .replace("%check%", check)
                .replace("%info%", info)
                .replace("%vl%", color + MathUtil.round(vl, 1))
                .replace("%ping%", String.valueOf(ping))
                .replace("%tps%", String.valueOf(MathUtil.round(plugin.getStaff().getTps(), 1)))
                .replace("%count%", String.valueOf(count))
                .replace("%seconds%", String.valueOf(Math.max(1L, Math.round(spanMs / 1000.0))))
                .replace("%client-brand%", brand)
                .replace("%client%", brand);
        return dev.prisma.ac.staff.Text.color(text);
    }

    /**
     * Alert from a check. {@code message} is already formatted ({@link #format}).
     * 0.12: if the same check has already flagged the player recently, the
     * flag is counted and ends up in the summary of {@link #flushGroups}.
     */
    public void alert(PlayerData data, Check check, String info, String message) {
        // a section missing from the server's file takes the jar's value (as on Fabric), so a new check stays at 0
        org.bukkit.configuration.Configuration factory = plugin.getConfig().getDefaults();
        double factoryAlerts = factory == null ? 1.0 : factory.getDouble("checks." + check.getName() + ".alerts", 1.0);
        if (plugin.getSettings().getCheckValue(check.getName(), "alerts", factoryAlerts) < 0.5) {
            return; // alerts turned off for this check: only the log line remains
        }
        StaffTools tools = plugin.getTools();
        long window = tools == null ? 0L : tools.getGroupWindowMs();
        if (!groups.onFlag(data.getUuid(), data.getName(), check.getName(), check.getCategory(), info,
                data.getTotalVl(), data.getTransactionPing(), System.currentTimeMillis(), window)) {
            return; // counted: it comes out in the summary at the end of the window
        }
        StringBuilder hover = new StringBuilder()
                .append("&b").append(check.getCategory()).append(" &f").append(check.getName())
                .append("\n&7").append(info)
                .append(dev.prisma.ac.gui.Lang.t("\n\n&7VL totale: &f", "\n\n&7Total VL: &f")).append(MathUtil.round(data.getTotalVl(), 1))
                .append(dev.prisma.ac.gui.Lang.t("\n&7VL punizioni: &f", "\n&7Punishment VL: &f")).append(MathUtil.round(data.getPunishVl(), 1))
                .append("\n&7Ping: &f").append(data.getTransactionPing()).append(" ms")
                .append("\n&7Client: &f").append(plugin.getStaff().getBrands().brand(data.getUuid()));
        send(data.getUuid(), data.getName(), check.getName(), message, hover);
    }

    /** The summaries of finished groups: "Mario ha fallito speed x12 (5s)". Main thread, every half second. */
    public void flushGroups() {
        StaffTools tools = plugin.getTools();
        long window = tools == null ? 0L : tools.getGroupWindowMs();
        if (groups.size() == 0) {
            return;
        }
        String pattern = plugin.getConfig().getString("alert-group-format",
                dev.prisma.ac.gui.Lang.t("&8[&bPrisma&8] &f%player% &7ha fallito &f%check% &cx%count% &8(%seconds%s, ultimo: &7%info%&8) &8[%vl%&8]", "&8[&bPrisma&8] &f%player% &7failed &f%check% &cx%count% &8(%seconds%s, last: &7%info%&8) &8[%vl%&8]"));
        for (AlertGroups.Summary s : groups.flush(System.currentTimeMillis(), window)) {
            String message = format(pattern, s.uuid(), s.name(), s.category() + " " + s.check(), s.lastInfo(),
                    s.vl(), s.ping(), s.count(), s.spanMs());
            StringBuilder hover = new StringBuilder()
                    .append("&b").append(s.category()).append(" &f").append(s.check())
                    .append("\n&f").append(s.count()).append(dev.prisma.ac.gui.Lang.t(" &7flag in &f", " &7flags in &f"))
                    .append(Math.max(1L, Math.round(s.spanMs() / 1000.0))).append(" s")
                    .append(dev.prisma.ac.gui.Lang.t("\n&7Ultimo: &f", "\n&7Last: &f")).append(s.lastInfo())
                    .append(dev.prisma.ac.gui.Lang.t("\n\n&7VL totale: &f", "\n\n&7Total VL: &f")).append(MathUtil.round(s.vl(), 1))
                    .append("\n&7Ping: &f").append(s.ping()).append(" ms");
            send(s.uuid(), s.name(), s.check(), message, hover);
        }
    }

    /** Sends an alert line to whoever wants it (alerts on, filters), with the buttons. */
    private void send(UUID target, String name, String check, String message, StringBuilder hover) {
        // 0.12.1: watched players can be recognized at a glance
        Watchlist watch = plugin.getStaff() == null ? null : plugin.getStaff().getWatchlist();
        if (watch != null && watch.isWatched(target)) {
            message = dev.prisma.ac.staff.Text.color("&6[S] ") + message;
            Watchlist.Entry e = watch.entry(target);
            if (e != null) {
                hover.append(dev.prisma.ac.gui.Lang.t("\n&6Sorvegliato", "\n&6Watched")).append(e.reason().isBlank() ? "" : "&7: " + e.reason());
            }
        }
        String click = plugin.getSettings().getAlertClick();
        // 0.12.1: a hand-written "/ban %player%" goes to /pban if /ban belongs to another plugin
        String command = click == null || click.isBlank() ? null
                : StaffCommandLabels.toOurs(click.replace("%player%", name));
        if (command != null) {
            hover.append("\n\n&eClick: &f").append(command);
        }
        TextComponent line = new TextComponent(TextComponent.fromLegacyText(message));
        line.setHoverEvent(hoverOf(hover.toString()));
        if (command != null) {
            line.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        }
        StaffTools tools = plugin.getTools();
        if (tools != null && tools.isAlertButtons()) {
            TextComponent full = new TextComponent(line);
            full.addExtra(new TextComponent(" "));
            full.addExtra(button("&8[&7M&8]", "/prisma alerts mute " + name + " 10",
                    dev.prisma.ac.gui.Lang.t("&7Silenzia &f", "&7Mute &f") + name + dev.prisma.ac.gui.Lang.t(" &7per 10 minuti\n&8(solo per te, gli altri lo vedono)", " &7for 10 minutes\n&8(only for you, the others still see it)")));
            full.addExtra(button("&8[&7S&8]", "/prisma alerts focus " + name,
                    dev.prisma.ac.gui.Lang.t("&7Segui solo &f", "&7Follow only &f") + name + dev.prisma.ac.gui.Lang.t("&7: arrivano solo i suoi alert\n&8/prisma alerts focus off per tornare", "&7: you only get their alerts\n&8/prisma alerts focus off to go back")));
            // 0.12.1: true / false, the precision of each check (/prisma taratura)
            full.addExtra(button("&8[&aV&8]", "/prisma confirm " + name + " " + check,
                    dev.prisma.ac.gui.Lang.t("&7Questo avviso di &f", "&7This &f") + check + dev.prisma.ac.gui.Lang.t(" &7era &agiusto\n", " &7alert was &acorrect\n")
                            + dev.prisma.ac.gui.Lang.t("&8Conta nella precisione del check: /prisma taratura", "&8Counts toward the check's precision: /prisma tuning")));
            full.addExtra(button("&8[&cF&8]", "/prisma fp " + name + " " + check,
                    dev.prisma.ac.gui.Lang.t("&7Questo avviso di &f", "&7This &f") + check + dev.prisma.ac.gui.Lang.t(" &7era un &cfalso positivo\n", " &7alert was a &cfalse positive\n")
                            + dev.prisma.ac.gui.Lang.t("&8Conta nella precisione del check: /prisma taratura", "&8Counts toward the check's precision: /prisma tuning")));
            line = full;
        }
        long now = System.currentTimeMillis();
        for (UUID uuid : plugin.getAlertViewers()) {
            if (!filters.wants(uuid, target, now)) {
                continue;
            }
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer != null) {
                viewer.spigot().sendMessage(line);
            }
        }
    }

    /** The player has quit: their groups are closed. */
    public void forget(UUID uuid) {
        groups.forget(uuid);
    }

    public AlertFilters getFilters() {
        return filters;
    }

    /** Manual punishments: the player has reached a step, staff decides. */
    public void suggestPunishment(PlayerData data, Check check, PunishmentService.Step step, double vl) {
        String name = data.getName();
        TextComponent line = new TextComponent(TextComponent.fromLegacyText(dev.prisma.ac.staff.Text.color(
                dev.prisma.ac.staff.Text.PREFIX + "&f" + name + dev.prisma.ac.gui.Lang.t(" &7ha raggiunto &c", " &7reached &c") + step.getKey()
                        + " &8(VL " + MathUtil.round(vl, 1) + ", " + check.getName() + ") ")));
        line.addExtra(button(dev.prisma.ac.gui.Lang.t("&c&l[PUNISCI]", "&c&l[PUNISH]"), "/pban " + name,
                dev.prisma.ac.gui.Lang.t("&7Apre il menu punizioni di &f", "&7Opens the punishment menu for &f") + name
                        + dev.prisma.ac.gui.Lang.t("\n&7La scala suggerisce: &f", "\n&7The ladder suggests: &f") + step.describe()
                        + dev.prisma.ac.gui.Lang.t("\n\n&8Le punizioni automatiche sono spente", "\n\n&8Automatic punishments are off")
                        + dev.prisma.ac.gui.Lang.t("\n&8o questo check e' in modalita' manuale.", "\n&8or this check is in manual mode.")));
        PunishReason reason = step.getReasonId() == null ? null
                : plugin.getStaff().getPunishments().getReason(step.getReasonId());
        if (reason != null) {
            line.addExtra(new TextComponent(" "));
            line.addExtra(button(dev.prisma.ac.gui.Lang.t("&6[APPLICA: ", "&6[APPLY: ") + reason.getName() + "]", "/pban " + name + " " + reason.getId(),
                    dev.prisma.ac.gui.Lang.t("&7Applica subito il motivo &f", "&7Immediately apply the reason &f") + reason.getName()
                            + dev.prisma.ac.gui.Lang.t("\n&7(chiede conferma)", "\n&7(asks for confirmation)")));
        }
        line.addExtra(new TextComponent(" "));
        line.addExtra(button("&7[INFO]", "/prisma info " + name, dev.prisma.ac.gui.Lang.t("&7Buffer e flag di tutti i check", "&7Buffers and flags of all checks")));

        for (UUID uuid : plugin.getAlertViewers()) {
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer != null && viewer.hasPermission("prisma.punish")) {
                viewer.spigot().sendMessage(line);
            }
        }
        plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[suggerimento] ", "[suggestion] ") + name + dev.prisma.ac.gui.Lang.t(" ha raggiunto ", " reached ") + step.getKey()
                + " (vl " + MathUtil.round(vl, 1) + ", " + check.getName() + dev.prisma.ac.gui.Lang.t("): lo decide lo staff", "): staff decides"));
    }

    /**
     * Per-check punishment: the player has reached {@code flags} flags of
     * {@code check}, that check's threshold. In manual mode staff decides.
     */
    public void suggestCheck(PlayerData data, Check check, int flags, PunishReason reason) {
        String name = data.getName();
        TextComponent line = new TextComponent(TextComponent.fromLegacyText(dev.prisma.ac.staff.Text.color(
                dev.prisma.ac.staff.Text.PREFIX + "&f" + name + dev.prisma.ac.gui.Lang.t(" &7ha fatto &c", " &7reached &c") + flags + dev.prisma.ac.gui.Lang.t(" flag &7di &f", " flags &7on &f")
                        + check.getName() + " ")));
        line.addExtra(button(dev.prisma.ac.gui.Lang.t("&c&l[PUNISCI]", "&c&l[PUNISH]"), "/pban " + name, dev.prisma.ac.gui.Lang.t("&7Apre il menu punizioni di &f", "&7Opens the punishment menu for &f") + name));
        if (reason != null) {
            line.addExtra(new TextComponent(" "));
            line.addExtra(button(dev.prisma.ac.gui.Lang.t("&6[APPLICA: ", "&6[APPLY: ") + reason.getName() + "]", "/pban " + name + " " + reason.getId(),
                    dev.prisma.ac.gui.Lang.t("&7Applica subito &f", "&7Immediately apply &f") + reason.getName() + dev.prisma.ac.gui.Lang.t("\n&7(chiede conferma)", "\n&7(asks for confirmation)")));
        }
        for (UUID uuid : plugin.getAlertViewers()) {
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer != null && viewer.hasPermission("prisma.punish")) {
                viewer.spigot().sendMessage(line);
            }
        }
        plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[suggerimento] ", "[suggestion] ") + name + ": " + flags + dev.prisma.ac.gui.Lang.t(" flag di ", " flags on ") + check.getName()
                + dev.prisma.ac.gui.Lang.t(" (soglia del check): lo decide lo staff", " (check threshold): staff decides"));
    }

    /**
     * Result of a test. {@code staff} = who launched it (may be
     * null); {@code everyone} = also to all staff with alerts on.
     */
    public void report(UUID staff, boolean everyone, String message) {
        String text = dev.prisma.ac.staff.Text.color(dev.prisma.ac.staff.Text.PREFIX + message);
        if (staff != null) {
            Player player = Bukkit.getPlayer(staff);
            if (player != null) {
                player.sendMessage(text);
            }
        }
        if (everyone) {
            for (UUID uuid : plugin.getAlertViewers()) {
                if (uuid.equals(staff)) {
                    continue;
                }
                Player viewer = Bukkit.getPlayer(uuid);
                if (viewer != null) {
                    viewer.sendMessage(text);
                }
            }
        }
        plugin.getLogger().info(org.bukkit.ChatColor.stripColor(text));
    }

    private static TextComponent button(String label, String command, String hover) {
        TextComponent button = new TextComponent(TextComponent.fromLegacyText(
                dev.prisma.ac.staff.Text.color(label)));
        button.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        button.setHoverEvent(hoverOf(hover));
        return button;
    }

    private static HoverEvent hoverOf(String legacy) {
        BaseComponent[] parts = TextComponent.fromLegacyText(dev.prisma.ac.staff.Text.color(legacy));
        return new HoverEvent(HoverEvent.Action.SHOW_TEXT, new Text(parts));
    }
}
