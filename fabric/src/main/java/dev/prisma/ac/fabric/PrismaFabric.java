package dev.prisma.ac.fabric;

import dev.prisma.ac.platform.StaffRoster;
import com.github.retrooper.packetevents.PacketEvents;
import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.compat.Floodgate;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.YamlConfigView;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The Fabric server mod's entry point: the same checks, physics and packet listeners as the Bukkit plugin (the
 * platform-independent core), with the Fabric side for what the plugin does on the main thread: config, players
 * joining and leaving, the per-tick sampling of the world, events, alerts, commands, anti-ESP.
 */
public final class PrismaFabric implements DedicatedServerModInitializer {

    private static PrismaFabric instance;

    private final Logger logger = FabricLog.create();
    private final DataManager dataManager = new DataManager();
    private final Settings settings = new Settings();
    private final Alerts alerts = new Alerts(logger);
    private final Punishments punishments = new Punishments(this);
    private File dataFolder;
    private volatile ConfigView config = YamlConfigView.empty();
    /** The config.yml inside the jar, read on first use (see {@link #factory()}). */
    private volatile ConfigView factory;
    private volatile MinecraftServer server;
    private FabricPlatform platform;
    private FabricSampler sampler;
    /** /pban, /punban, /pkick and the punishment history (created once the data folder is known) */
    private FabricPunish punish;
    private dev.prisma.ac.record.RecorderService recorder;
    private final dev.prisma.ac.ml.AimModel aimModel = new dev.prisma.ac.ml.AimModel();
    private final FabricAntiXray antiXray = new FabricAntiXray(this);
    private final FabricVisibility visibility = new FabricVisibility(this);
    private final FabricMounts mounts = new FabricMounts(this);
    private final GuiConfig gui = new GuiConfig(this);
    private final GuiChat chat = new GuiChat(this);
    /** /pfreeze and the frozen players */
    private final FabricFreeze freeze = new FabricFreeze(this);
    /** /psc and the # prefix in chat */
    private final FabricStaffChat staffChat = new FabricStaffChat(this);
    /** /pvanish: who is hidden from the players (and never flagged) */
    private final FabricVanish vanish = new FabricVanish(this);
    private StaffRoster staff;
    private final dev.prisma.ac.esp.FakeStatsFilter fakeStats = new dev.prisma.ac.esp.FakeStatsFilter();
    private dev.prisma.ac.log.FlagLog flagLog;
    /** The staff log (who did what): appointments, exemptions, reloads, settings changes. */
    private dev.prisma.ac.log.StaffAudit audit;
    /** per-check statistics of the last hours (/prisma stats) */
    private dev.prisma.ac.log.FlagStats flagStats;
    private volatile double statsWarnPercent = 20.0;
    private long serverTick;

    public static PrismaFabric get() {
        return instance;
    }

    @Override
    public void onInitializeServer() {
        instance = this;
        dataFolder = FabricLoader.getInstance().getConfigDir().resolve("prismaac").toFile();
        if (!dataFolder.isDirectory() && !dataFolder.mkdirs()) {
            logger.warning("Cannot create " + dataFolder);
        }
        saveDefault("config.yml");
        platform = new FabricPlatform(this, logger);
        staff = new StaffRoster(dataFolder, logger);
        staff.load();
        Perms.staff = staff;
        Platform.set(platform);
        reload();
        // after reload() (the log lines in the configured language), before any service reads its data file
        dev.prisma.ac.log.DataFiles.migrate(dataFolder, logger);
        if (!dev.prisma.ac.log.DataFiles.pick(dataFolder, dev.prisma.ac.log.DataFiles.PUNISHMENTS).exists()) {
            saveDefault(dev.prisma.ac.log.DataFiles.PUNISHMENTS); // not when the old file is still there
        }
        recorder = new dev.prisma.ac.record.RecorderService(dataFolder);
        // the starting model in the jar, only when the server has no model.yml: a retrained one is never replaced
        dev.prisma.ac.ml.AimModel.installDefault(dataFolder, logger);
        aimModel.load(new File(dataFolder, "model.yml"), logger);
        dev.prisma.ac.ml.rnn.RnnService.start(logger);
        flagLog = new dev.prisma.ac.log.FlagLog(dataFolder, logger);
        audit = new dev.prisma.ac.log.StaffAudit(dataFolder, logger);
        dev.prisma.ac.log.StaffAudit.install(audit);
        configureLogs();
        flagLog.start();
        audit.start();
        flagStats = new dev.prisma.ac.log.FlagStats(dev.prisma.ac.log.DataFiles.pick(
                new File(dataFolder, dev.prisma.ac.log.DataFiles.FLAGS), dev.prisma.ac.log.DataFiles.FALSE_POSITIVES));
        flagStats.load(System.currentTimeMillis());
        sampler = new FabricSampler(this);
        punish = new FabricPunish(this);
        punish.load();

        ServerLifecycleEvents.SERVER_STARTING.register(this::onStarting);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> onStopping());
        ServerTickEvents.START_SERVER_TICK.register(s -> platform.drain());
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, srv) -> onJoin(handler.player));
        // DISCONNECT fires once, from whoever comes first: Netty's channelInactive when the client closes, or the main
        // thread. execute runs at once on the main thread and queues from Netty, so the quit is handled on the main
        // thread. Not while the server stops: isStopped is already true before the players are removed, so execute
        // runs on the calling thread and a client that closes by itself during the stop still quits on Netty.
        ServerPlayConnectionEvents.DISCONNECT.register((handler, srv) -> srv.execute(() -> onQuit(handler.player)));
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> {
            FabricCommands.register(dispatcher, this);
            punish.register(dispatcher);
            freeze.register(dispatcher);
            staffChat.register(dispatcher);
            vanish.register(dispatcher);
        });
        FabricEvents.register(this);
        chat.register();
        staffChat.register(); // after the GUI chat: an answer to a menu question is not staff chat
        // join, quit and death messages of a vanished staffer are not broadcast
        net.fabricmc.fabric.api.message.v1.ServerMessageEvents.ALLOW_GAME_MESSAGE.register(
                (srv, message, overlay) -> vanish.allowBroadcast(message));
        logger.info("PrismaAC (Fabric) loaded: config in " + dataFolder);
    }

    /** Reads config.yml again (also /prisma reload). */
    void reload() {
        applyConfig(true);
    }

    /** Reads config.yml again and applies it; the anti-ESP only if {@code antiEsp} (reloading it costs). */
    void applyConfig(boolean antiEsp) {
        File file = new File(dataFolder, "config.yml");
        try (Reader in = new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8)) {
            config = YamlConfigView.load(in);
        } catch (Exception broken) {
            logger.warning("config.yml unreadable, factory values in use: " + broken);
            config = YamlConfigView.empty();
        }
        settings.load(config);
        configureLogs();
        if (punish != null) {
            punish.load(); // punishments.yml and punishment-history.yml, edited by hand
        }
        Floodgate.locator = () -> FabricLoader.getInstance().isModLoaded("floodgate")
                ? PrismaFabric.class.getClassLoader() : null;
        Floodgate.load(config, false);
        fakeStats.load(config);
        freeze.load(config);
        staffChat.load(config);
        vanish.load(config);
        if (antiEsp) {
            visibility.load(config);
            if (server != null) {
                antiXray.load(config); // needs PacketEvents' server version: loaded at server start the first time
            }
        }
    }

    /** The flag history and the statistics: the {@code logs} and {@code stats} sections of config.yml. */
    private void configureLogs() {
        ConfigView c = config;
        statsWarnPercent = Math.max(1.0, c.getDouble("stats.warnPercent", 20.0));
        if (flagLog != null) {
            flagLog.configure(c.getBoolean("logs.enabled", true), c.getInt("logs.keepDays", 30),
                    c.getInt("logs.maxLinesPerPlayer", 20_000));
        }
        if (audit != null) {
            // no Discord webhook on Fabric: audit.discord has nothing to send to
            audit.configure(c.getBoolean("audit.enabled", true), c.getInt("audit.keepDays", 365),
                    c.getBoolean("audit.discord", true), c.getDouble("audit.apiLongSeconds", 60.0),
                    c.getDouble("audit.apiSummaryMinutes", 10.0));
        }
    }

    private void saveDefault(String name) {
        File target = new File(dataFolder, name);
        if (target.exists()) {
            return;
        }
        try (InputStream in = PrismaFabric.class.getClassLoader().getResourceAsStream(name)) {
            if (in != null) {
                Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception broken) {
            logger.warning("Cannot write the default " + name + ": " + broken);
        }
    }

    private void onStarting(MinecraftServer srv) {
        this.server = srv;
        try {
            PacketEvents.getAPI().getEventManager().registerListener(
                    new dev.prisma.ac.listener.RotationListener(dataManager));
            PacketEvents.getAPI().getEventManager().registerListener(
                    new dev.prisma.ac.listener.TeleportMonitor(dataManager));
            PacketEvents.getAPI().getEventManager().registerListener(
                    new dev.prisma.ac.listener.EntityTrackListener(dataManager));
            // keepalive (pingspoof), mount positions and jumps (mountspeed)
            PacketEvents.getAPI().getEventManager().registerListener(
                    new dev.prisma.ac.listener.ExtraPacketListener(dataManager));
            // anti-ESP: chunks and blocks (anti-xray), fake health and equipment
            PacketEvents.getAPI().getEventManager().registerListener(
                    new dev.prisma.ac.esp.EspPacketListener(dataManager, antiXray, fakeStats, null));
            try {
                PlayerData.serverProtocol = PacketEvents.getAPI().getServerManager().getVersion().getProtocolVersion();
            } catch (Throwable unknown) {
                // stays 1.21.11
            }
        } catch (Throwable missing) {
            logger.severe("PrismaAC needs PacketEvents for Fabric (the 'packetevents' mod): the checks are OFF. "
                    + missing);
            return;
        }
        antiXray.load(config);
        vanish.start();
    }

    private void onStopping() {
        vanish.stop();
        visibility.showAll();
        if (flagLog != null) {
            flagLog.shutdown();
        }
        if (audit != null) {
            audit.shutdown();
            if (dev.prisma.ac.log.StaffAudit.get() == audit) {
                dev.prisma.ac.log.StaffAudit.install(null);
            }
            audit = null;
        }
        platform.shutdown();
        dataManager.clear();
        server = null;
    }

    private void onJoin(ServerPlayer player) {
        PlayerData data = dataManager.create(player.getUUID(), player.getGameProfile().name());
        // the JOIN_GAME went out before the data existed: the level loads as after it
        data.onJoin();
        // entities are sent to the client after join, so from here on its view is complete
        try {
            java.util.List<int[]> near = new java.util.ArrayList<>();
            for (Entity e : player.level().getEntities(player, player.getBoundingBox().inflate(160.0))) {
                near.add(new int[]{e.getId(), e instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ? 1 : 0});
                data.getVehicleOneHitCheck().onEntitySpawn(e.getId(), bukkitTypeName(e));
            }
            data.getSeenEntities().addAll(near);
            data.getSeenEntities().markComplete();
        } catch (Throwable ignored) {
            // world not ready: the view stays incomplete
        }
        data.getMitigation().resetTo(player.getX(), player.getY(), player.getZ(), dev.prisma.ac.util.Clock.millis());
        antiXray.track(player);
        staff.rename(player.getUUID(), player.getGameProfile().name());
        punish.onJoin(player);
        freeze.onJoin(player);
        vanish.onJoin(player);
        if (settings.isAlertsByDefault() && Perms.has(player, "prisma.admin")) {
            alerts.add(player.getUUID());
        }
    }

    /** Main thread (see the DISCONNECT registration). */
    private void onQuit(ServerPlayer player) {
        MinecraftServer srv = server();
        ServerPlayer current = srv == null ? null : srv.getPlayerList().getPlayer(player.getUUID());
        if (current != null && current != player) {
            // back in a new session before this queued quit ran: what is kept by UUID now belongs to that session
            return;
        }
        freeze.onQuit(player);
        vanish.onQuit(player);
        dataManager.remove(player.getUUID());
        sampler.forget(player.getUUID());
        alerts.remove(player.getUUID());
        if (flagStats != null) {
            flagStats.forget(player.getUUID());
        }
        antiXray.forget(player.getUUID());
        visibility.onQuit(player); // our locator bar directions of them leave too
        fakeStats.forget(player.getUUID());
        chat.forget(player.getUUID());
        staffChat.forget(player.getUUID());
    }

    private void onTick(MinecraftServer srv) {
        serverTick++;
        sampler.serverTick(srv, serverTick);
        freeze.tick(srv, serverTick);
        vanish.tick(srv, serverTick);
        antiXray.tick(srv, serverTick);
        visibility.tick(srv);
        if (serverTick % 2 == 0) {
            mounts.tick(srv);
        }
        if (serverTick % 100 == 0 && flagLog != null) {
            flagLog.flushAsync();
        }
        if (serverTick % 400 == 0 && flagStats != null) {
            sampleOnline(srv);
        }
        if (serverTick % 100 == 0 && recorder != null) {
            platform.runAsync(recorder::flushAll);
        }
    }

    /** Bukkit-style entity type name (the registry path in upper case: PLAYER, OAK_BOAT, MINECART...). */
    static String bukkitTypeName(Entity e) {
        return net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath()
                .toUpperCase(java.util.Locale.ROOT);
    }

    /** Every flag, main thread: the history and the statistics. */
    void flagLog(PlayerData data, Check check, String info) {
        long now = System.currentTimeMillis();
        if (flagStats != null) {
            flagStats.onFlag(check.getName(), check.getCategory(), data.getUuid(), info, now);
        }
        if (flagLog == null) {
            return;
        }
        ServerPlayer player = player(data.getUuid());
        String world = player == null ? "?" : player.level().dimension().identifier().getPath();
        flagLog.record(data.getUuid(), data.getName(), new dev.prisma.ac.log.FlagLog.Entry(now,
                check.getName(), check.getCategory(), data.getTotalVl(), data.getTransactionPing(), world, info));
    }

    /** Who is online (the denominator of /prisma stats) and their names (for /prisma logs). Main thread. */
    private void sampleOnline(MinecraftServer srv) {
        java.util.List<UUID> online = new java.util.ArrayList<>();
        for (ServerPlayer player : srv.getPlayerList().getPlayers()) {
            online.add(player.getUUID());
            if (flagLog != null) {
                flagLog.remember(player.getUUID(), player.getGameProfile().name());
            }
        }
        flagStats.sampleOnline(online, System.currentTimeMillis());
    }

    // ---- accessors ----

    ServerPlayer player(UUID uuid) {
        MinecraftServer s = server;
        return s == null ? null : s.getPlayerList().getPlayer(uuid);
    }

    MinecraftServer server() {
        return server;
    }

    File dataFolder() {
        return dataFolder;
    }

    Settings settings() {
        return settings;
    }

    ConfigView config() {
        return config;
    }

    /**
     * The factory values: the config.yml inside the jar. Fabric does not migrate the server file, so a check added
     * after that file was written has no section there; what must not fall back to the code default (alerts: 0 of a
     * new check) is read from here.
     */
    ConfigView factory() {
        ConfigView view = factory;
        if (view == null) {
            try (InputStream in = PrismaFabric.class.getClassLoader().getResourceAsStream("config.yml")) {
                view = in == null ? YamlConfigView.empty() : YamlConfigView.load(in);
            } catch (Exception broken) {
                logger.warning("config.yml in the jar unreadable: " + broken);
                view = YamlConfigView.empty();
            }
            factory = view;
        }
        return view;
    }

    Logger logger() {
        return logger;
    }

    DataManager dataManager() {
        return dataManager;
    }

    Alerts alerts() {
        return alerts;
    }

    Punishments punishments() {
        return punishments;
    }

    boolean isVanished(UUID uuid) {
        return vanish.isVanished(uuid);
    }

    FabricVanish vanish() {
        return vanish;
    }

    dev.prisma.ac.record.RecorderService recorder() {
        return recorder;
    }

    dev.prisma.ac.ml.AimModel aimModel() {
        return aimModel;
    }

    FabricPlatform platform() {
        return platform;
    }

    FabricSampler sampler() {
        return sampler;
    }

    FabricAntiXray antiXray() {
        return antiXray;
    }

    FabricVisibility visibility() {
        return visibility;
    }

    StaffRoster staff() {
        return staff;
    }

    FabricFreeze freeze() {
        return freeze;
    }

    FabricStaffChat staffChat() {
        return staffChat;
    }

    FabricPunish punish() {
        return punish;
    }

    dev.prisma.ac.log.StaffAudit audit() {
        return audit;
    }

    dev.prisma.ac.log.FlagLog flagLog() {
        return flagLog;
    }

    dev.prisma.ac.log.FlagStats flagStats() {
        return flagStats;
    }

    double statsWarnPercent() {
        return statsWarnPercent;
    }

    GuiConfig gui() {
        return gui;
    }

    GuiChat chat() {
        return chat;
    }

    long serverTick() {
        return serverTick;
    }
}
