package dev.prisma.ac.punish;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Punishment ladder: warning, kick, temporary ban, ban.
 *
 * <h3>The three safeguards, and why they exist</h3>
 * An anticheat that issues a wrong ban does more damage than one that does not exist. The
 * affected player has no way to defend themselves, you have no way to verify, and
 * often you do not even find out: someone banned unfairly does not open a
 * ticket, they leave. For this reason:
 *
 * <ul>
 *   <li><b>Only "punishable" checks count.</b> The score that leads to a ban
 *       is separate from the alert score. Only the checks you
 *       marked as reliable go into it: by default these are the two deterministic ones
 *       ({@code badpackets} and {@code invalid}), the ones with no thresholds to tune.
 *       The others keep flagging without ever leading to a ban.</li>
 *   <li><b>Dry run.</b> With {@code dryRun: true} the plugin writes in the log
 *       exactly what it would have done, without doing it. Keep it on for a few
 *       days: if a name you know shows up during that period, you avoided an
 *       unfair ban and learned which threshold is wrong.</li>
 *   <li><b>File log.</b> Every punishment, even simulated, ends up in
 *       punishments.log with date, player, check and score. Without a
 *       trace you cannot answer "why did you ban me" nor notice
 *       a check gone haywire.</li>
 * </ul>
 *
 * <h3>GUI: manual by default, automatic on request</h3>
 * When a player reaches a step:
 * <ul>
 *   <li>automatic punishments off ({@code punish.enabled: false}), or
 *       the check that brought them there is in manual mode
 *       ({@code autoPunish: 0}): staff receive a clickable
 *       [PUNISCI] message and decide themselves. This is the default behavior;</li>
 *   <li>automatic punishments on and check in automatic mode: the
 *       punishment starts by itself, as before.</li>
 * </ul>
 * A step can specify a reason from the /punish menu ({@code motivo: killaura}):
 * that way the automatic punishment uses the same durations and repeat offenses as the staff.
 */
public final class PunishmentService {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** A step of the ladder: above {@code vl} points, run {@code command}. */
    public static final class Step {
        final String key;
        final double vl;
        final String command;
        final boolean builtInBan;
        final String banReason;
        final long banMinutes;
        final String reasonId;

        Step(String key, double vl, String command, boolean builtInBan, String banReason, long banMinutes,
             String reasonId) {
            this.key = key;
            this.vl = vl;
            this.command = command;
            this.builtInBan = builtInBan;
            this.banReason = banReason;
            this.banMinutes = banMinutes;
            this.reasonId = reasonId;
        }

        public String getKey() {
            return key;
        }

        public double getVl() {
            return vl;
        }

        /** The /punish menu reason used by this step, or null. */
        public String getReasonId() {
            return reasonId;
        }

        /** Short description for staff. */
        public String describe() {
            if (reasonId != null && !reasonId.isEmpty()) {
                return dev.prisma.ac.gui.Lang.t("motivo '", "reason '") + reasonId + "'";
            }
            if (builtInBan) {
                return banMinutes > 0 ? "ban " + banMinutes + " min" : dev.prisma.ac.gui.Lang.t("ban permanente", "permanent ban");
            }
            return command == null || command.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuna azione", "no action") : "/" + command;
        }
    }

    private final PrismaPlugin plugin;
    private final File logFile;
    private final Map<UUID, Long> lastPunishment = new ConcurrentHashMap<>();
    /** Last step suggested to staff and when: no spam of the same step. */
    private final Map<UUID, double[]> lastSuggestion = new ConcurrentHashMap<>();
    /** Score of only the checks in automatic mode: [points, last update]. */
    private final Map<UUID, double[]> autoScore = new ConcurrentHashMap<>();
    /** Last step executed automatically and when. */
    private final Map<UUID, double[]> lastExecuted = new ConcurrentHashMap<>();

    private volatile List<Step> ladder = new ArrayList<>();
    private volatile boolean enabled;
    private volatile boolean dryRun = true;
    private volatile long cooldownMillis = 30000L;

    public PunishmentService(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.logFile = new File(plugin.getDataFolder(), "punishments.log");
    }

    public void load(FileConfiguration config) {
        this.enabled = config.getBoolean("punish.enabled", false);
        this.dryRun = config.getBoolean("punish.dryRun", true);
        this.cooldownMillis = (long) (config.getDouble("punish.cooldownSeconds", 30.0) * 1000.0);

        List<Step> fresh = new ArrayList<>();
        ConfigurationSection ladderSection = config.getConfigurationSection("punish.ladder");
        if (ladderSection != null) {
            for (String key : ladderSection.getKeys(false)) {
                ConfigurationSection step = ladderSection.getConfigurationSection(key);
                if (step == null) {
                    continue;
                }
                fresh.add(new Step(
                        key,
                        step.getDouble("vl", 20.0),
                        step.getString("command", ""),
                        step.getBoolean("builtInBan", false),
                        step.getString("reason", dev.prisma.ac.gui.Lang.t("Comportamento sospetto", "Suspicious behavior")),
                        (long) step.getDouble("banMinutes", 0.0),
                        dev.prisma.ac.compat.ConfigUpgrade.stepReasonId(step)));
            }
        }
        // From the highest step to the lowest: only the most severe one reached is applied.
        fresh.sort((a, b) -> Double.compare(b.vl, a.vl));
        this.ladder = fresh;
    }

    /**
     * Evaluates whether the player has reached a step. Callable from any
     * thread: whatever touches Bukkit is deferred to the main thread.
     *
     * <p>GUI: two scores.
     * <ul>
     *   <li>the one from {@link PlayerData#getPunishVl()} (all the checks that
     *       count) decides the SUGGESTIONS to staff;</li>
     *   <li>one with only the checks in automatic mode decides the AUTOMATIC
     *       punishments. This way a check in manual mode cannot lead to an
     *       automatic punishment by "lending" its points to another.</li>
     * </ul>
     * A flag from a check that does not count (alert only) evaluates nothing.
     */
    public void evaluate(PlayerData data, Check check) {
        List<Step> steps = ladder;
        if (steps.isEmpty()) {
            return;
        }
        dev.prisma.ac.Settings settings = plugin.getSettings();
        if (settings.getCheckValue(check.getName(), "punishable", 0.0) < 0.5) {
            return;
        }
        boolean checkAuto = settings.getCheckValue(check.getName(), "autoPunish", 1.0) >= 0.5;
        long now = dev.prisma.ac.util.Clock.millis();
        double autoVl = updateAutoScore(data.getUuid(),
                checkAuto ? settings.getCheckValue(check.getName(), "vlWeight", 1.0) : 0.0, now);

        if (enabled) {
            Step automatic = highest(steps, autoVl);
            if (automatic != null) {
                punishAutomatically(data, check, automatic, autoVl, now);
                return;
            }
        }
        double vl = data.getPunishVl();
        Step reached = highest(steps, vl);
        if (reached != null) {
            suggest(data, check, reached, vl);
        }
    }

    /** The highest step reached (the ladder is ordered from the highest), or null. */
    private static Step highest(List<Step> steps, double vl) {
        for (Step step : steps) {
            if (vl >= step.vl) {
                return step;
            }
        }
        return null;
    }

    /**
     * The score of only the automatic checks, with the same decay over time as
     * the PlayerData one (0.005 every half second = 0.01 per second).
     */
    private double updateAutoScore(UUID uuid, double add, long now) {
        double[] state = autoScore.computeIfAbsent(uuid, k -> new double[]{0.0, now});
        synchronized (state) {
            double seconds = Math.max(0.0, (now - (long) state[1]) / 1000.0);
            state[0] = Math.max(0.0, state[0] - seconds * 0.01) + add;
            state[1] = now;
            return state[0];
        }
    }

    private void punishAutomatically(PlayerData data, Check check, Step step, double vl, long now) {
        // One punishment at a time: without this, three flags in the same second
        // would run the same command three times.
        Long last = lastPunishment.get(data.getUuid());
        if (last != null && now - last < cooldownMillis) {
            return;
        }
        // The same step does not repeat for 10 minutes (a warning every 30 s
        // would fill history and chat); a higher step goes through immediately.
        double[] done = lastExecuted.get(data.getUuid());
        if (done != null && done[0] >= step.vl && now - (long) done[1] < 600_000L) {
            return;
        }
        lastPunishment.put(data.getUuid(), now);
        lastExecuted.put(data.getUuid(), new double[]{step.vl, now});

        final String line = LocalDateTime.now().format(STAMP)
                + " | " + data.getName()
                + " | " + check.getCategory() + " " + check.getName()
                + " | vl=" + Math.round(vl * 10.0) / 10.0
                + dev.prisma.ac.gui.Lang.t(" | soglia=", " | threshold=") + step.vl
                + (dryRun ? dev.prisma.ac.gui.Lang.t(" | PROVA A VUOTO", " | DRY RUN")
                : plugin.getStaff() != null && plugin.getStaff().getBanwave().isEnabled()
                ? dev.prisma.ac.gui.Lang.t(" | ESEGUITA (se e' un ban: in coda banwave)", " | EXECUTED (if it is a ban: queued in the banwave)") : dev.prisma.ac.gui.Lang.t(" | ESEGUITA", " | EXECUTED"));

        Bukkit.getScheduler().runTask(plugin, () -> {
            log(line);
            if (dryRun) {
                plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[prova a vuoto] avrei punito ", "[dry run] would have punished ") + data.getName()
                        + " (" + check.getName() + ", vl " + Math.round(vl) + ")");
                return;
            }
            execute(data, step);
        });
    }

    /** The player left: the scores restart from zero like those of PlayerData. */
    public void forget(UUID uuid) {
        autoScore.remove(uuid);
        lastExecuted.remove(uuid);
        lastSuggestion.remove(uuid);
        lastPunishment.remove(uuid);
    }

    /**
     * Manual mode: staff receive a message with [PUNISCI]. The same
     * step repeats at most every 5 minutes; a higher step arrives
     * immediately.
     */
    private void suggest(PlayerData data, Check check, Step step, double vl) {
        if (!plugin.getSettings().isSuggestPunishments() || plugin.getStaff() == null) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        double[] last = lastSuggestion.get(data.getUuid());
        if (last != null && last[0] >= step.vl && now - (long) last[1] < 300_000L) {
            return;
        }
        lastSuggestion.put(data.getUuid(), new double[]{step.vl, now});
        Bukkit.getScheduler().runTask(plugin, () ->
                plugin.getStaff().getAlerts().suggestPunishment(data, check, step, vl));
    }

    private void execute(PlayerData data, Step step) {
        Player online = org.bukkit.Bukkit.getPlayer(data.getUuid());
        if (plugin.getStaff() != null
                && plugin.getStaff().getPunishments().punishedRecently(data.getName(), 10_000L)) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Punizione automatica su ", "Automatic punishment of ") + data.getName()
                    + dev.prisma.ac.gui.Lang.t(" saltata: e' appena stato punito.", " skipped: they were just punished."));
            return;
        }
        if (online != null && online.hasPermission("prisma.immune")) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Punizione automatica su ", "Automatic punishment of ") + data.getName()
                    + dev.prisma.ac.gui.Lang.t(" saltata: ha prisma.immune.", " skipped: they have prisma.immune."));
            return;
        }
        // Banwave on: bans do not start immediately, they go into the queue.
        dev.prisma.ac.staff.Banwave wave = plugin.getStaff() != null ? plugin.getStaff().getBanwave() : null;
        String source = dev.prisma.ac.gui.Lang.t("scala: ", "ladder: ") + step.key;
        // GUI: a reason from the /punish menu (durations, repeat offenses, history).
        if (step.reasonId != null && !step.reasonId.isEmpty() && plugin.getStaff() != null) {
            dev.prisma.ac.staff.PunishReason reason =
                    plugin.getStaff().getPunishments().getReason(step.reasonId);
            if (reason != null && wave != null && wave.offerReason(data.getUuid(), data.getName(), reason, source)) {
                return;
            }
            if (reason != null) {
                String error = plugin.getStaff().getPunishments().apply(data.getName(), reason, "PrismaAC");
                if (error != null) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Punizione automatica su ", "Automatic punishment of ") + data.getName()
                            + dev.prisma.ac.gui.Lang.t(" non applicata: ", " not applied: ") + error);
                }
                return;
            }
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Il gradino '", "Step '") + step.key + dev.prisma.ac.gui.Lang.t("' usa il motivo '", "' uses reason '") + step.reasonId
                    + dev.prisma.ac.gui.Lang.t("' che non esiste in punishments.yml: uso il comando/ban del gradino.", "' which does not exist in punishments.yml: using the step's command/ban."));
        }

        if (step.builtInBan && wave != null
                && wave.offerBan(data.getUuid(), data.getName(), step.banReason, step.banMinutes * 60_000L, source)) {
            return;
        }
        if (step.builtInBan) {
            if (plugin.getTools() != null) {
                // 0.12: the evidence before the kick
                plugin.getTools().onPunish(data.getUuid(), data.getName(), step.banReason, "PrismaAC (" + source + ")",
                        true);
            }
            // Bukkit's internal ban: works even without a moderation plugin.
            Date expiry = step.banMinutes > 0
                    ? new Date(dev.prisma.ac.util.Clock.millis() + step.banMinutes * 60000L)
                    : null;
            Bukkit.getBanList(BanList.Type.NAME)
                    .addBan(data.getName(), step.banReason, expiry, "PrismaAC");
            if (wave != null) {
                wave.bannedElsewhere(data.getUuid(), data.getName(), step.banMinutes * 60_000L);
            }
            Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
            if (player != null) {
                player.kickPlayer(step.banReason);
            }
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Bannato ", "Banned ") + data.getName() + ": " + step.banReason);
            return;
        }

        if (step.command == null || step.command.isEmpty()) {
            return;
        }
        if (wave != null && wave.offerCommand(data.getUuid(), data.getName(), step.command, source)) {
            return;
        }
        // 0.12.1 (security): a name like "@a" (offline server) does not go into a console command
        String command = dev.prisma.ac.util.ConsoleCommands.withPlayer(step.command, data.getName(), plugin.getLogger(),
                dev.prisma.ac.gui.Lang.t("scala di punizioni", "punishment ladder"));
        if (command == null) {
            return;
        }
        if (plugin.getTools() != null) {
            // 0.12: the evidence, if the command is a ban (or a kick, with replay.onKick)
            boolean ban = dev.prisma.ac.staff.BanwaveQueue.looksLikeBan(step.command);
            if (ban || command.toLowerCase(java.util.Locale.ROOT).startsWith("kick")) {
                plugin.getTools().onPunish(data.getUuid(), data.getName(), command, "PrismaAC (" + source + ")", ban);
            }
        }
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
        if (wave != null && dev.prisma.ac.staff.BanwaveQueue.looksLikeBan(step.command)) {
            wave.bannedElsewhere(data.getUuid(), data.getName(), 0L); // banned: no longer needed in the queue
        }
        plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Eseguito su ", "Executed on ") + data.getName() + ": " + command);
    }

    /** Appends a line to punishments.log. */
    public void log(String line) {
        try {
            Files.write(logFile.toPath(),
                    (line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a scrivere punishments.log: ", "Cannot write punishments.log: ")
                    + exception.getMessage());
        }
    }

    /** The steps, from the highest to the lowest. */
    public List<Step> getLadder() {
        return ladder;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public boolean isEnabled() {
        return enabled;
    }
}
