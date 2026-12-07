package dev.prisma.ac.staff;

import com.github.retrooper.packetevents.PacketEvents;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.ChatInput;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.gui.MenuListener;
import dev.prisma.ac.staff.test.ActiveTests;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Everything the staff needs, in one place: settings GUI,
 * /ban /unban /kick, staff chat, freeze, clickable alerts,
 * Discord, active tests, per-check punishments, VL reset.
 *
 * The plugin creates it in onEnable and passes the violations to it; the rest of
 * the code (checks, engine) does not know about it.
 */
public final class StaffModule {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final PrismaPlugin plugin;
    private final ConfigEditor editor;
    private final StaffPunishments punishments;
    private final Alerts alerts;
    private final ActiveTests tests;
    private final ChatInput chat;
    private final StaffChat staffChat;
    private final FreezeService freeze;
    private final DiscordWebhook discord;
    private final ClientBrands brands;
    /** 0.12.1: client brands and channels (log, statistics, rules) */
    private final dev.prisma.ac.client.ClientChannelService channels;
    /** 0.12.1: player reports (/segnala, /report, report plugins) */
    private final Reports reports;
    private final Banwave banwave;
    /** 0.12.1: the watched players (/prisma watch). */
    private final Watchlist watchlist;
    /** 0.12.1: alt accounts after a ban (/prisma alts). */
    private final AltGuard alts;
    /** 0.12.1: /ban /kick /freeze /vanish /sc only if no other plugin uses them */
    private final StaffCommandLabels labels;

    /** Flags per check since the last reset: player -> check -> how many. Main thread only. */
    private final Map<UUID, Map<String, Integer>> checkFlags = new HashMap<>();
    /** Last flag of each player (for the VL reset). Main thread only. */
    private final Map<UUID, Long> lastFlag = new HashMap<>();

    /** Measured TPS: timestamps of the last 100 ticks. */
    private final long[] ticks = new long[100];
    private int tickIndex;
    private int tickCount;

    public StaffModule(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.editor = new ConfigEditor(plugin);
        this.punishments = new StaffPunishments(plugin);
        this.alerts = new Alerts(plugin);
        this.tests = new ActiveTests(plugin);
        this.chat = new ChatInput(plugin);
        this.staffChat = new StaffChat(plugin);
        this.freeze = new FreezeService(plugin);
        this.discord = new DiscordWebhook(plugin);
        this.brands = new ClientBrands(plugin);
        this.channels = new dev.prisma.ac.client.ClientChannelService(plugin);
        this.reports = new Reports(plugin);
        this.banwave = new Banwave(plugin);
        this.watchlist = new Watchlist(plugin);
        this.alts = new AltGuard(plugin);
        this.labels = new StaffCommandLabels(plugin);
    }

    public void enable() {
        editor.load();
        punishments.load();
        banwave.loadFile();
        loadConfig(plugin.getConfig());
        tests.enable();
        banwave.enable();
        freeze.enable();
        watchlist.enable();
        alts.enable();
        Bukkit.getPluginManager().registerEvents(new MenuListener(), plugin);
        Bukkit.getPluginManager().registerEvents(chat, plugin);
        Bukkit.getPluginManager().registerEvents(new BanScreenListener(plugin), plugin);
        Bukkit.getPluginManager().registerEvents(new StaffListener(plugin), plugin);
        Bukkit.getPluginManager().registerEvents(staffChat, plugin);
        Bukkit.getPluginManager().registerEvents(freeze, plugin);
        Bukkit.getPluginManager().registerEvents(brands, plugin);
        PacketEvents.getAPI().getEventManager().registerListener(brands);
        channels.enable();
        reports.enable();

        PunishCommands commands = new PunishCommands(plugin);
        register("pban", commands, commands);
        register("punban", commands, commands);
        register("pkick", commands, commands);
        register("pstaffchat", staffChat, staffChat);
        register("pfreeze", freeze, freeze);
        register("banwave", banwave, banwave);
        // 0.12: /bot check <player>, the invisible bot for killaura
        dev.prisma.ac.staff.test.BotCommand bot = new dev.prisma.ac.staff.test.BotCommand(plugin);
        register("bot", bot, bot);
        register("segnala", reports, reports);

        // Anti-xray "hidden below the deepslate": each player's floor.
        if (plugin.getAntiXray() != null) {
            new dev.prisma.ac.esp.DepthTracker(plugin).enable();
        }

        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::resetIdleViolations, 600L, 600L);
        // 0.12.1: on the first tick all plugins are enabled: we know who already has /ban, /kick, /vanish...
        Bukkit.getScheduler().runTask(plugin, () -> {
            labelsReady = true;
            labels.apply(plugin.getConfig());
        });
    }

    /** the command shortcuts are registered from the first tick (before that, not all plugins are enabled) */
    private boolean labelsReady;

    private void register(String name, CommandExecutor executor, TabCompleter completer) {
        PluginCommand command = plugin.getCommand(name);
        if (command != null) {
            command.setExecutor(executor);
            command.setTabCompleter(completer);
        } else {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Comando /", "Command /") + name + dev.prisma.ac.gui.Lang.t(" mancante in plugin.yml", " missing from plugin.yml"));
        }
    }

    /** The parts that read config.yml. */
    private void loadConfig(FileConfiguration config) {
        tests.load(config);
        staffChat.load(config);
        freeze.load(config);
        discord.load(config);
        brands.load(config);
        channels.load(config);
        reports.load(config);
        banwave.load(config);
        watchlist.load(config);
        alts.load(config);
        if (labelsReady) {
            labels.apply(config); // /prisma reload: staffCommands may have changed
        }
        // 0.12: history, replay, zones, alert grouping
        if (plugin.getTools() != null) {
            plugin.getTools().load(config);
        }
    }

    public void disable() {
        // 0.12: the change made from the GUI in the last second goes to disk
        editor.flushSave();
        tests.disable();
        alts.disable();
        channels.disable();
        labels.disable();
        discord.stop();
        // No menu must stay open on a disabled plugin.
        Menu.closeAll();
    }

    /** Like /prisma reload for the staff part: rereads punishments.yml and the list of checks. */
    public void reload() {
        editor.load();
        punishments.load();
        banwave.loadFile();
        watchlist.loadFile();
        loadConfig(plugin.getConfig());
    }

    /** After a change made from the GUI (config already in memory). */
    public void applyConfig() {
        loadConfig(plugin.getConfig());
    }

    /** Full reload from disk, like /prisma reload. */
    public void reloadAll() {
        editor.flushSave(); // 0.12: first write what the GUI has pending
        plugin.reloadConfig();
        dev.prisma.ac.compat.BukkitPlatform.loadSettings(plugin.getSettings(), plugin.getConfig());
        plugin.getModel().load(new java.io.File(plugin.getDataFolder(), "model.yml"), plugin.getLogger());
        plugin.getPunishments().load(plugin.getConfig());
        plugin.getVisibility().showAll();
        plugin.getVisibility().load(plugin.getConfig());
        plugin.getAntiXray().load(plugin.getConfig());
        plugin.getFakeStats().load(new dev.prisma.ac.compat.BukkitConfigView(plugin.getConfig()));
        reload();
    }

    // ------------------------------------------------------------------
    // Violations (main thread)
    // ------------------------------------------------------------------

    /**
     * Every flag, from the main thread: clickable alert, Discord, automatic
     * tests, per-check punishment.
     */
    public void onViolation(PlayerData data, Check check, String info) {
        UUID uuid = data.getUuid();
        lastFlag.put(uuid, System.currentTimeMillis());
        alerts.alert(data, check, info, alerts.format(data, check, info));
        if (plugin.getSettings().getCheckValue(check.getName(), "alerts", 1.0) >= 0.5) {
            discord.alert(data.getName(), check.getCategory() + " " + check.getName(), info,
                    data.getTotalVl(), data.getTransactionPing());
        }
        if (!plugin.getSettings().isSilent()) {
            tests.onViolation(data, check);
        }
        checkPunishment(data, check);
    }

    /**
     * Per-check punishment: "after N flags of this check, this reason".
     * Manual (or automatic punishments off): the staff receives [PUNISCI].
     * Automatic: the reason is applied (in dry run, only the log).
     */
    private void checkPunishment(PlayerData data, Check check) {
        String name = check.getName();
        String base = "checks." + name + ".";
        FileConfiguration cfg = plugin.getConfig();
        int after = (int) Math.round(plugin.getSettings().getCheckValue(name, "punishAfter", 0.0));
        if (after <= 0) {
            return;
        }
        int mode = Levels.punishMode(plugin.getSettings().getCheckValue(name, "punishable", 0.0),
                plugin.getSettings().getCheckValue(name, "autoPunish", 1.0));
        if (mode == Levels.ONLY_ALERT) {
            return;
        }
        Map<String, Integer> counts = checkFlags.computeIfAbsent(data.getUuid(), k -> new HashMap<>());
        int count = counts.merge(name, 1, Integer::sum);
        if (count < after) {
            return;
        }
        counts.put(name, 0); // start over: another N flags for another punishment
        PunishReason reason = punishments.getReason(cfg.getString(base + "punishReason", defaultReason(check)));
        boolean automatic = mode == Levels.AUTOMATIC && plugin.getPunishments().isEnabled();
        if (!automatic || reason == null) {
            alerts.suggestCheck(data, check, count, reason);
            return;
        }
        // Banwave on: the ban goes into the queue (only once per player).
        boolean wave = banwave.isEnabled() && reason.getType() == PunishReason.Type.BAN;
        if (wave && !plugin.getPunishments().isDryRun()) {
            // only once per player; the log line is written by the banwave
            banwave.offerReason(data.getUuid(), data.getName(), reason, name + ", " + count + dev.prisma.ac.gui.Lang.t(" flag", " flags"));
            return;
        }
        String line = LocalDateTime.now().format(STAMP) + " | " + data.getName() + " | " + check.getCategory()
                + " " + name + " | " + count + dev.prisma.ac.gui.Lang.t(" flag | motivo=", " flags | reason=") + reason.getId()
                + (plugin.getPunishments().isDryRun() ? dev.prisma.ac.gui.Lang.t(" | PROVA A VUOTO", " | DRY RUN") : dev.prisma.ac.gui.Lang.t(" | ESEGUITA", " | EXECUTED"));
        plugin.getPunishments().log(line);
        if (plugin.getPunishments().isDryRun()) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[prova a vuoto] avrei applicato '", "[dry run] would have applied '") + reason.getId() + dev.prisma.ac.gui.Lang.t("' a ", "' to ") + data.getName()
                    + " (" + count + dev.prisma.ac.gui.Lang.t(" flag di ", " flags from ") + name + ")");
            return;
        }
        // already gone (banned a moment ago by the punishment ladder or by the staff): no duplicates
        if (org.bukkit.Bukkit.getPlayer(data.getUuid()) == null
                || punishments.punishedRecently(data.getName(), 10_000L)) {
            return;
        }
        String error = punishments.apply(data.getName(), reason, "PrismaAC");
        if (error != null) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Punizione di ", "Punishment from ") + name + dev.prisma.ac.gui.Lang.t(" su ", " on ") + data.getName() + dev.prisma.ac.gui.Lang.t(" non applicata: ", " not applied: ") + error);
        }
    }

    /** The most suitable reason for a check, if none is chosen in the config. */
    public static String defaultReason(Check check) {
        return defaultReason(check.getName(), check.getCategory());
    }

    /** The ids of a new install; on a server with the Italian ids of older builds {@link PunishReason#find} finds those. */
    public static String defaultReason(String name, String category) {
        switch (name) {
            case "autototem": return "autototem";
            case "velocity": case "jumpreset": return "antiknockback";
            case "reach": case "hitbox": return "reach";
            case "autoclicker": return "autoclicker";
            case "scaffold": case "breaking": case "nuker": case "airplace": case "abortbreaking": return "scaffold";
            case "baritone": case "autofish": return "bot";
            case "autocrystal": case "autoanchor": return "crystal";
            case "blink": case "pingspoof": case "fakelag": case "autorespawn": case "derp": case "vehicleonehit": return "bug-abuse";
            case "modcheck": return "client";
            default: break;
        }
        switch (category) {
            case "Aim": case "Combat": return "killaura";
            case "Movement": return "movement";
            case "World": case "Scaffold": return "scaffold";
            default: return "killaura";
        }
    }

    /**
     * VL reset: whoever has not flagged for {@code violation-reset.minutes} minutes
     * goes back to zero (total VL, punishment VL, per-check counts).
     */
    private void resetIdleViolations() {
        FileConfiguration cfg = plugin.getConfig();
        if (!cfg.getBoolean("violation-reset.enabled", true)) {
            return;
        }
        long idle = (long) (Math.max(1.0, cfg.getDouble("violation-reset.minutes", 8.0)) * 60_000L);
        long now = System.currentTimeMillis();
        java.util.Iterator<Map.Entry<UUID, Long>> it = lastFlag.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Long> entry = it.next();
            if (now - entry.getValue() < idle) {
                continue;
            }
            it.remove();
            UUID uuid = entry.getKey();
            checkFlags.remove(uuid);
            PlayerData data = plugin.getDataManager().get(uuid);
            if (data != null) {
                data.decayVl(Double.MAX_VALUE / 4); // decayVl does not go below zero
            }
            plugin.getPunishments().forget(uuid);
        }
    }

    /** The player has left. */
    void forget(UUID uuid) {
        checkFlags.remove(uuid);
        lastFlag.remove(uuid);
    }

    private void tick() {
        ticks[tickIndex] = System.nanoTime();
        tickIndex = (tickIndex + 1) % ticks.length;
        if (tickCount < ticks.length) {
            tickCount++;
        }
    }

    /** TPS of the last 5 seconds (max 20). */
    public double getTps() {
        if (tickCount < 2) {
            return 20.0;
        }
        int newest = (tickIndex - 1 + ticks.length) % ticks.length;
        int oldest = tickCount < ticks.length ? 0 : tickIndex;
        double seconds = (ticks[newest] - ticks[oldest]) / 1.0e9;
        if (seconds <= 0) {
            return 20.0;
        }
        return Math.min(20.0, (tickCount - 1) / seconds);
    }

    // ------------------------------------------------------------------

    public ConfigEditor getEditor() {
        return editor;
    }

    public StaffPunishments getPunishments() {
        return punishments;
    }

    public Alerts getAlerts() {
        return alerts;
    }

    public ActiveTests getTests() {
        return tests;
    }

    public ChatInput getChat() {
        return chat;
    }

    public StaffChat getStaffChat() {
        return staffChat;
    }

    public Banwave getBanwave() {
        return banwave;
    }

    public FreezeService getFreeze() {
        return freeze;
    }

    public DiscordWebhook getDiscord() {
        return discord;
    }

    public Watchlist getWatchlist() {
        return watchlist;
    }

    public AltGuard getAlts() {
        return alts;
    }

    public ClientBrands getBrands() {
        return brands;
    }

    public dev.prisma.ac.client.ClientChannelService getChannels() {
        return channels;
    }

    public Reports getReports() {
        return reports;
    }
}
