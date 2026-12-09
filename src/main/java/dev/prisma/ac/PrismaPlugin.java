package dev.prisma.ac;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.command.PrismaCommand;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.listener.ConnectionListener;
import dev.prisma.ac.listener.RotationListener;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.ml.AimModel;
import dev.prisma.ac.record.RecorderService;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.PluginCommand;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class PrismaPlugin extends JavaPlugin {

    private static PrismaPlugin instance;

    private final DataManager dataManager = new DataManager();
    private final Settings settings = new Settings();
    private RecorderService recorder;
    private final AimModel model = new AimModel();
    private dev.prisma.ac.punish.PunishmentService punishments;
    private dev.prisma.ac.esp.VisibilityService visibility;
    private dev.prisma.ac.esp.AntiXrayService antiXray;
    private dev.prisma.ac.esp.FakeStatsFilter fakeStats;
    /** staff appointed by an operator without op (/prisma staff) */
    private dev.prisma.ac.staff.StaffAppointments appointments;
    /** GUI: GUI, staff punishments, clickable alerts, active tests. */
    private dev.prisma.ac.staff.StaffModule staff;
    /** 0.12: flag history, statistics, replay, zones, packet limiter. */
    private dev.prisma.ac.staff.StaffTools tools;
    /** /prisma target, the strafing zombie to try the aim alone. */
    private dev.prisma.ac.staff.test.StrafeTargets strafeTargets;
    /** v8.2: staff vanish, sus list and its command. */
    private dev.prisma.ac.vanish.VanishService vanish;
    private dev.prisma.ac.sus.SuspicionService suspicion;
    private dev.prisma.ac.sus.SusCommand susCommand;
    private dev.prisma.ac.modcheck.ModCheckService modCheck;
    private final Set<UUID> alertViewers = ConcurrentHashMap.newKeySet();
    /** Players' hitboxes tick by tick (main thread only), for the hitbox check. */
    private final dev.prisma.ac.data.EntityHistory entityHistory = new dev.prisma.ac.data.EntityHistory();
    /** Server tick counter, for fast bow. */
    private long serverTick;
    /** v4: world sampler on the player's bounding box, at the two positions. */
    private final dev.prisma.ac.listener.WorldSampler sampler = new dev.prisma.ac.listener.WorldSampler();

    public static PrismaPlugin getInstance() {
        return instance;
    }

    /**
     * 0.12.1: PacketEvents is an optional dependency (softdepend): if it is missing, PrismaAC does not start but
     * downloads it (PacketEventsInstaller) and asks for a restart. All the code that uses it lives in PacketEventsHook.
     */
    private boolean packetEventsPresent;

    @Override
    public void onLoad() {
        instance = this;
        packetEventsPresent = getServer().getPluginManager().getPlugin("packetevents") != null;
        if (packetEventsPresent) {
            // PacketEvents must be built in onLoad, before any player connects.
            dev.prisma.ac.compat.PacketEventsHook.load(this);
        }
    }

    /** 0.12.1: without PacketEvents it is downloaded into plugins/ and PrismaAC stops until the restart. */
    private void installPacketEvents() {
        getLogger().severe(dev.prisma.ac.gui.Lang.t("PacketEvents manca: PrismaAC non puo' partire senza.", "PacketEvents is missing: PrismaAC cannot start without it."));
        if (!getConfig().getBoolean("packetevents.autoInstall", true)) {
            getLogger().severe(dev.prisma.ac.gui.Lang.t("Mettilo tu in plugins/: packetevents-spigot-", "Put it in plugins/ yourself: packetevents-spigot-") + dev.prisma.ac.compat.PacketEventsInstaller.VERSION
                    + dev.prisma.ac.gui.Lang.t(".jar da https://github.com/retrooper/packetevents/releases (packetevents.autoInstall e' spento).", ".jar from https://github.com/retrooper/packetevents/releases (packetevents.autoInstall is off)."));
            return;
        }
        try {
            String done = dev.prisma.ac.compat.PacketEventsInstaller.install(getDataFolder().getParentFile(),
                    dev.prisma.ac.compat.PacketEventsInstaller::httpGet);
            getLogger().severe(done + dev.prisma.ac.gui.Lang.t(". RIAVVIA IL SERVER una volta: al prossimo avvio PrismaAC parte.", ". RESTART THE SERVER once: PrismaAC will start on the next boot."));
        } catch (java.io.IOException error) {
            getLogger().severe(dev.prisma.ac.gui.Lang.t("Installazione automatica non riuscita: ", "Automatic installation failed: ") + error.getMessage()
                    + dev.prisma.ac.gui.Lang.t(". Mettilo tu in plugins/: packetevents-spigot-", ". Put it in plugins/ yourself: packetevents-spigot-") + dev.prisma.ac.compat.PacketEventsInstaller.VERSION
                    + dev.prisma.ac.gui.Lang.t(".jar da https://github.com/retrooper/packetevents/releases", ".jar from https://github.com/retrooper/packetevents/releases"));
        }
    }

    /** Version of the config.yml of this build. */
    /**
     * 0.12: 14 (grouped alerts, logs, stats, replay, zones, autoarmor, packetlimit).
     * 0.12.1: 15 (superknockback, jumpreset, pingspoof, mountspeed).
     * 0.12.1: 16 (physics, brand and channels, the 55 modcheck keys).
     * 0.12.1: 17 (player reports, true/false votes: stats.minVotes).
     * 0.12.1: 18 (mitigation: corrections after a flag; simulation.setback on).
     * 0.12.1: 19 (modcheck: action automatic kick/ban, actionMaxPerHour; mitigation.useCancelMs).
     * 0.12.1: 20 (jumpreset: sliding window 13 out of 14).
     * 0.12.1: 21, 22 and 27 (keys not in this build).
     * 0.12.1: 23 (packetlimit: tabCompletePerSecond 15 -> 60).
     * 0.12.1: 24 (packetevents.autoInstall).
     * 0.12.1: 25 (staffCommands; alert-click /ban -> /pban).
     * 0.12.1: 26 (badpackets tickEnd: 1.21.2+ client without tick end).
     * 0.12.1: 28 (bedrock.mode: Bedrock decided by Floodgate; badpackets pongSkip, attackUnknown, tickEndStopMoves).
     * 0.12.1: 29 (physics.shorterWeight: stopping short of the predicted movement is not an advantage).
     * 0.12.1: 30 (timerdeficit: Timer under 1.0, observation only).
     * 0.12.1: 31 (edgetiming: Eagle and automatic parkour, observation only).
     * 0.12.1: 32 (droppedattack: new check, alerts 0 and punishable 0).
     * 0.12.1: 33 (projectileaim: ballistic aim, observation only).
     * 0.12.1: 36 (autoweapon: slot change after the hit in the same tick, observation only;
     *         34 and 35 were taken by other changes).
     * 0.12.1: 37 (autoweapon A and B: the reaction to the shield and the way back, observation only).
     * 0.12.1: 38 (clutch: new check, alerts 0 and punishable 0).
     * 0.12.1: 39 (movefix: silent rotations seen from the movement, observation only).
     * 0.12.1: 40 (stillsnap: one tick from a still view into the hitbox, observation only).
     * 0.12.1: 41 (stillsnap: alerts on after the live test, buffer 3 -> 4).
     * 0.12.1: 42 (stillsnap.engageDistance: judged before the first hit, toward the player nearest to the crosshair).
     * 0.12.1: 43 (determinism: neighbors of any fight, 16 -> 32, maxNeighborDistance 2.0 -> 0; maxPitchScore
     *         (0 = off, the factory value) and minPitchQuanta: the pitch judged on its own).
     * 0.12.1: 44 (hugeturn: huge one-tick turns in combat, there and back or onto the target; alerts on,
     *         punishable 0 and mitigate 0).
     * 0.12.1: 45 (fixedrange: the aim locks on and lets go always at the same distance; alerts on, punishable 0
     *         and mitigate 0).
     * 0.12.1: 46 (afkmacro: anti-AFK macros, new check; alerts on, punishable 0).
     * 0.12.1: 47 (autofish: AutoFish, the rod pulled as soon as a fish bites, new check; alerts 0, punishable 0).
     * 0.12.1: 48 (smartcrit: the hit held back to the first critical tick of the jump, new check; alerts 0,
     *         punishable 0 and mitigate 0).
     * 0.12.1: 49 (afkmacro: randomSnaps and pureSnaps, random gestures of the view out of combat; punishable 0).
     * 0.12.1: 50 (baritone D: #mine, the pitch at a constant step with a yaw snap; rateQuanta, rateRun, rateJump,
     *         rateBuffer, rateDecay; punishable 0).
     * 0.12.1: 51 (boatphysics: the exact engine for a boat steered by its rider, on the ground, on ice and on
     *         still water, new check; alerts 0, punishable 0, no correction).
     * 0.12.1: 52 (speed.walkSpeed 0.10 -> 0.22, the walking distance per tick on out-of-model ground such as the
     *         top of a boat; timer B no longer counts the position reply to a teleport).
     * 0.12.1: 53 (noslow.walkSpeed 0.10 -> 0.22, the same walking distance for the item in use on out-of-model
     *         ticks; in a liquid noslow follows the previous tick, currents included).
     * 0.12.1: 54 (horsephysics: the exact engine for a horse, a donkey or a mule steered by its rider, new check;
     *         alerts 0, punishable 0, no correction).
     * 0.12.1: 55 (autoclicker alerts/punishable + separate buffer and reward for B/C/D: maxBufferB, rewardB,
     *         maxBufferC, rewardC, maxBufferD, rewardD).
     * 0.12.1: 57 (model: a sum of the blocks' evidence with a threshold from falseFlagHours, halfLife and maxBlock,
     *         always in combat; maxBuffer and combatOnly removed).
     * 0.12.1: 58 (pigphysics: the exact engine for a pig steered with a carrot on a stick, new check; alerts 0,
     *         punishable 0, no correction).
     * 0.12.1: 59 (striderphysics: the exact engine for a strider steered with a warped fungus on a stick, new
     *         check; alerts 0, punishable 0, no correction).
     * 0.12.1: 60 (riptidephysics: the exact engine for a Riptide trident launch and the spin after it, new check;
     *         alerts 0, punishable 0, no correction).
     * 0.12.1: 61 (resourcepack: an answer to the server's resource pack that no real client sends, new check;
     *         A SUCCESSFULLY_LOADED without DOWNLOADED, B minLoadMs off; alerts 0, punishable 0).
     * 0.12.1: 62 (antiEsp.entities.locatorBar and locatorBarStep: a hidden player stays on the locator bar as a
     *         direction only, rounded to 5 degrees).
     * 0.12.1: 63 (English names: the default ladder ids warning/kick/tempban, a step's reasonId, gui.theme
     *         dark/classic, client-brand.mode observe/alert/off, the modcheck prefix notice:; the old ones are
     *         still read).
     * 0.12.3: 64 (rnn: three windows in a row above the threshold to flag, history 3 and needed 3; a config
     *         still at 0.12.2's 2 and 2 gets them).
     */
    private static final int CONFIG_VERSION = 64;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!packetEventsPresent) {
            installPacketEvents();
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        migrateConfig();
        dev.prisma.ac.platform.Platform.set(new dev.prisma.ac.compat.BukkitPlatform(this));
        dev.prisma.ac.compat.BukkitPlatform.loadSettings(settings, getConfig());
        // before any service reads its data file (the staff module saves the default punishments.yml)
        dev.prisma.ac.log.DataFiles.migrate(getDataFolder(), getLogger());
        this.recorder = new RecorderService(getDataFolder());
        // the starting model in the jar, only when the server has no model.yml: a retrained one is never replaced
        AimModel.installDefault(getDataFolder(), getLogger());
        this.model.load(new java.io.File(getDataFolder(), "model.yml"), getLogger());
        // v10: MX's aim network (weights in the jar)
        dev.prisma.ac.ml.rnn.RnnService.start(getLogger());
        this.punishments = new dev.prisma.ac.punish.PunishmentService(this);
        this.punishments.load(getConfig());
        this.visibility = new dev.prisma.ac.esp.VisibilityService(this);
        this.visibility.load(getConfig());
        // v9: anti-xray and fake health/armor
        this.antiXray = new dev.prisma.ac.esp.AntiXrayService(this);
        this.antiXray.load(getConfig());
        this.fakeStats = new dev.prisma.ac.esp.FakeStatsFilter();
        this.fakeStats.load(new dev.prisma.ac.compat.BukkitConfigView(getConfig()));
        // v10: trap sign for cheat clients
        this.modCheck = new dev.prisma.ac.modcheck.ModCheckService(this, dataManager);
        this.modCheck.load(getConfig());

        this.vanish = new dev.prisma.ac.vanish.VanishService(this);
        this.vanish.load(getConfig());
        this.suspicion = new dev.prisma.ac.sus.SuspicionService(this);
        this.suspicion.load(getConfig());
        this.appointments = new dev.prisma.ac.staff.StaffAppointments(this);

        // the packet listeners and the PacketEvents startup (0.12.1: in PacketEventsHook)
        dev.prisma.ac.compat.PacketEventsHook.start(dataManager, antiXray, fakeStats, visibility);

        getServer().getPluginManager().registerEvents(new ConnectionListener(dataManager), this);
        getServer().getPluginManager().registerEvents(
                new dev.prisma.ac.listener.WorldListener(dataManager), this);
        getServer().getPluginManager().registerEvents(new KnockbackWalls(), this);
        // 0.12.1: the corrections after a flag (cancelled blocks and clicks, safe position)
        getServer().getPluginManager().registerEvents(
                new dev.prisma.ac.mitigation.MitigationListener(dataManager), this);
        // 0.12: End crystals and anchors (autocrystal, autoanchor) and the TickTape stamps
        dev.prisma.ac.listener.CrystalAnchorListener crystalAnchor =
                new dev.prisma.ac.listener.CrystalAnchorListener(dataManager);
        getServer().getPluginManager().registerEvents(crystalAnchor, this);
        crystalAnchor.start(this);
        dev.prisma.ac.listener.PhysicsListener physics = new dev.prisma.ac.listener.PhysicsListener(dataManager);
        getServer().getPluginManager().registerEvents(physics, this);
        getServer().getPluginManager().registerEvents(antiXray, this);
        getServer().getPluginManager().registerEvents(visibility, this);
        getServer().getPluginManager().registerEvents(modCheck, this);
        modCheck.trackOnline();
        // 0.12: every 2 ticks (before 10): the "mouse moved in the last
        // 200 ms" window checked every 500 ms missed almost every chance.
        Bukkit.getScheduler().runTaskTimer(this, modCheck::tick, 40L, 2L);
        antiXray.trackOnline();
        appointments.applyOnline();
        // v8.1: Paper's rocket event only if it exists (not on Spigot).
        if (dev.prisma.ac.compat.Compat.PAPER_ELYTRA_EVENT) {
            getServer().getPluginManager().registerEvents(
                    new dev.prisma.ac.listener.PaperElytraListener(physics), this);
        }
        // 0.12.1: anti-ESP on entity arrival (no flashes of mobs spawning underground), Paper only
        if (dev.prisma.ac.compat.Compat.PAPER_TRACK_EVENT) {
            getServer().getPluginManager().registerEvents(new dev.prisma.ac.esp.PaperTrackListener(visibility), this);
        }
        getLogger().info(dev.prisma.ac.gui.Lang.t("Piattaforma: ", "Platform: ") + dev.prisma.ac.compat.Compat.platform());

        PluginCommand command = getCommand("prisma");
        if (command != null) {
            PrismaCommand executor = new PrismaCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        // GUI: /prisma settings, /punish, /pban, /punban, /pkick, /prisma test.
        // 0.12: before staff, which reloads it together with the rest of the config.
        this.tools = new dev.prisma.ac.staff.StaffTools(this);
        this.tools.enable();
        this.staff = new dev.prisma.ac.staff.StaffModule(this);
        this.staff.enable();
        // also removes the targets a crash left behind
        this.strafeTargets = new dev.prisma.ac.staff.test.StrafeTargets(this);
        this.strafeTargets.enable();
        // ---- v8.2: vanish and sus list ----
        getServer().getPluginManager().registerEvents(
                new dev.prisma.ac.vanish.VanishListener(this, vanish), this);
        getServer().getPluginManager().registerEvents(new dev.prisma.ac.sus.SusMenu.Events(), this);
        PluginCommand vanishCommand = getCommand("pvanish"); // 0.12.1: /vanish is a shortcut (StaffCommandLabels)
        if (vanishCommand != null) {
            dev.prisma.ac.vanish.VanishCommand executor = new dev.prisma.ac.vanish.VanishCommand(vanish);
            vanishCommand.setExecutor(executor);
            vanishCommand.setTabCompleter(executor);
        }
        this.susCommand = new dev.prisma.ac.sus.SusCommand(this, suspicion);
        PluginCommand sus = getCommand("sus");
        if (sus != null) {
            sus.setExecutor(susCommand);
            sus.setTabCompleter(susCommand);
        }
        vanish.enable();
        Bukkit.getScheduler().runTaskTimer(this, vanish::tick, 20L, 1L);
        Bukkit.getScheduler().runTaskTimer(this, dev.prisma.ac.sus.SusMenu::refreshAll, 40L, 40L);
        Bukkit.getScheduler().runTaskTimer(this, suspicion::prune, 1200L, 1200L);

        // Players already online (hot reload) must be registered by hand.
        for (Player player : Bukkit.getOnlinePlayers()) {
            dataManager.create(player.getUniqueId(), player.getName());
        }

        // Sync task: reads from the main thread the information
        // that we cannot touch from the Netty thread (vehicle, ping, VL decay).
        Bukkit.getScheduler().runTaskTimer(this, this::syncTask, 20L, 10L);

        // The support under the feet is sampled EVERY tick: it is four block
        // reads per player, it costs very little, and with 2 ticks the data
        // arrived 100 ms old. In those ticks whoever was on the ground appeared
        // suspended and fly flagged people standing still.
        Bukkit.getScheduler().runTaskTimer(this, this::groundTask, 20L, 1L);
        Bukkit.getScheduler().runTaskTimer(this, () -> visibility.tick(), 40L, 1L);

        // The target is updated much more often than the rest: every 2 ticks.
        // At 10 ticks the direction aged by half a second and the target
        // had already moved. It runs only for those who are fighting.
        Bukkit.getScheduler().runTaskTimer(this, this::targetTask, 20L, 2L);

        // Recorded traces are written to disk off the main thread.
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, recorder::flushAll, 100L, 100L);

        warnAboutMissingSections();

        getLogger().info(dev.prisma.ac.gui.Lang.t("PrismaAC abilitato.", "PrismaAC enabled."));
    }

    @Override
    public void onDisable() {
        if (!packetEventsPresent) {
            // 0.12.1: stopped at startup because PacketEvents was missing: nothing had started
            return;
        }
        // First of all: nobody must stay invisible after shutdown.
        if (visibility != null) {
            visibility.showAll();
        }
        if (vanish != null) {
            // Staff in vanish also become visible again (with persist on, at the
            // next startup they go back into vanish on their own).
            vanish.disable();
        }
        // The open sus list menus: after a /reload nobody would handle them
        // anymore and the items could be taken.
        dev.prisma.ac.sus.SusMenu.closeAll();
        if (strafeTargets != null) {
            strafeTargets.disable(); // the strafe targets are not left in the world
        }
        if (staff != null) {
            staff.disable();
        }
        if (tools != null) {
            tools.disable(); // the queued flag history goes to disk
        }
        dev.prisma.ac.compat.PacketEventsHook.terminate();
        dev.prisma.ac.ml.rnn.RnnService.stop();
        if (recorder != null) {
            recorder.stopAll();
        }
        dataManager.clear();
    }

    /**
     * Updates a config.yml from a previous version.
     *
     * saveDefaultConfig() does not touch an existing file: whoever updates the
     * plugin keeps the old values. For almost everything that is fine (they are
     * YOUR thresholds), but some v7 factory defaults were the cause of the
     * simulation false positives. Here: (1) backup copy of the file, (2) the
     * old factory values known to be wrong are updated ONLY if they are
     * still the factory ones (if you changed them, yours stay),
     * (3) the new keys and sections are added.
     */
    private void migrateConfig() {
        org.bukkit.configuration.file.FileConfiguration config = getConfig();
        int version = config.getInt("config-version", 0);
        if (version >= CONFIG_VERSION) {
            return;
        }
        java.io.File file = new java.io.File(getDataFolder(), "config.yml");
        try {
            if (file.exists()) {
                java.nio.file.Files.copy(file.toPath(),
                        new java.io.File(getDataFolder(), "config-backup-v" + version + ".yml").toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.io.IOException error) {
            getLogger().warning(dev.prisma.ac.gui.Lang.t("Copia di sicurezza del config non riuscita: ", "Config backup failed: ") + error.getMessage()
                    + dev.prisma.ac.gui.Lang.t(" - il config NON viene aggiornato.", " - the config is NOT being updated."));
            return;
        }
        java.io.InputStream stream = getResource("config.yml");
        if (stream == null) {
            return;
        }
        org.bukkit.configuration.file.YamlConfiguration defaults =
                org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                        new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));

        // Old factory values that must be changed: they are touched ONLY if
        // they are still the factory ones (if you changed them, they stay).
        java.util.Map<String, Object> oldFactory = new java.util.LinkedHashMap<>();
        // v7 -> v8: they caused the simulation false positives
        oldFactory.put("checks.simulation.threshold", 0.01);
        oldFactory.put("checks.simulation.decay", 0.99);
        oldFactory.put("checks.simulation.maxAdvantage", 1.0);
        oldFactory.put("checks.simulation.maxBuffer", 6.0);
        oldFactory.put("checks.simulation.reward", 0.02);
        // v8 -> v9: the hitbox check changed its measure (exact hitbox, not +0.1)
        oldFactory.put("checks.hitbox.maxMiss", 0.05);
        oldFactory.put("checks.hitbox.nearMissDistance", 0.02);
        oldFactory.put("checks.hitbox.nearMissRatio", 0.7);
        // v9: player anti-ESP was off by default
        oldFactory.put("antiEsp.enabled", Boolean.FALSE);
        oldFactory.put("antiEsp.stagger", 4);
        // v9.2: fewer fake ores; alerts with the VL color and the ping; the
        // click on the alert opens /ban
        oldFactory.put("antiEsp.blocks.fake.density", 0.08);
        // (0.12.1, 25: the click on the alert is /pban, see below)
        oldFactory.put("alert-format",
                "&8[&bPrisma&8] &f%player% &7ha fallito &f%check% &8(&7%info%&8) &8[&c%vl%&8]");
        // 0.12.1 (23): command suggestions arrive at ~30 per second when scrolling the chat with the arrow keys
        oldFactory.put("checks.packetlimit.tabCompletePerSecond", 15);
        // 0.12.1 (20): jumpreset always looks at the last 14 attempts (before, blocks of 20 with 19 robotic)
        oldFactory.put("checks.jumpreset.window", 20);
        oldFactory.put("checks.jumpreset.minRobotic", 19);
        // 0.12.1 (18): the simulation setback, now that there is the common safe position (mitigation)
        oldFactory.put("checks.simulation.setback", 0);
        // 0.12.1 (16): the modcheck keys, if the list is still the factory one (the 3 from Meteor)
        oldFactory.put("checks.modcheck.keys", java.util.Arrays.asList(
                "Meteor Client=key.meteor-client.open-gui",
                "Meteor Client=key.meteor-client.open-commands",
                "Meteor Client=keybind:key.meteor-client.open-gui"));
        int corrected = 0;
        // The corrections below all come from version 29 or earlier: a config already at 29 has had them, and its
        // values equal to an old factory one are the admin's choice (antiEsp.enabled: false, setback: 0).
        boolean before29 = version < 29;
        if (!before29) {
            oldFactory.clear();
        }
        // 0.12.1 (25): the click on the alert goes to the PrismaAC command: /ban (and /punish) can belong to
        // LiteBans or Essentials, and "/ban Mario" there is a real permanent ban. The two old factory
        // values (v9.1 /punish, v9.2 /ban) become /pban.
        String click = config.getString("alert-click", null);
        if (before29 && defaults.isSet("alert-click") && ("/punish %player%".equals(click) || "/ban %player%".equals(click))) {
            config.set("alert-click", defaults.getString("alert-click"));
            corrected++;
        }
        // 0.12.1 (41): stillsnap passed its live test and sends alerts; buffer 3 -> 4. Only a config at
        // 40 has the section, with the factory values alerts 0 and buffer 3: the jar no longer has the alerts key,
        // so removing it turns the alerts on. Older configs get the whole section from the jar below.
        if (version == 40) {
            String still = "checks.stillsnap.";
            if (config.isSet(still + "alerts") && !defaults.isSet(still + "alerts")
                    && Math.abs(config.getDouble(still + "alerts") - 0.0) < 1.0e-9) {
                config.set(still + "alerts", null);
                corrected++;
            }
            if (config.isSet(still + "buffer") && defaults.isSet(still + "buffer")
                    && Math.abs(config.getDouble(still + "buffer") - 3.0) < 1.0e-9) {
                config.set(still + "buffer", defaults.get(still + "buffer"));
                corrected++;
            }
        }
        // 0.12.1 (43): determinism compares ticks of any fight. With 16 neighbours of the same fight
        // within distance 2.0 no real recording ever got a score (NaN on all of them): the old factory values
        // become the new ones, if they are still the factory ones.
        if (version < 43) {
            String det = "checks.determinism.";
            double[] oldDet = {16.0, 2.0};
            String[] detKeys = {"neighbors", "maxNeighborDistance"};
            for (int i = 0; i < detKeys.length; i++) {
                String path = det + detKeys[i];
                if (config.isSet(path) && defaults.isSet(path)
                        && Math.abs(config.getDouble(path) - oldDet[i]) < 1.0e-9) {
                    config.set(path, defaults.get(path));
                    corrected++;
                }
            }
        }
        // 0.12.1 (52): the speed walking maximum was the speed attribute (0.10), not the distance per tick: walking
        // on top of a boat settles at 0.216 and was flagged. Only the old factory value is changed.
        String walkPath = "checks.speed.walkSpeed";
        if (version < 52 && config.isSet(walkPath) && defaults.isSet(walkPath)
                && Math.abs(config.getDouble(walkPath) - 0.10) < 1.0e-9) {
            config.set(walkPath, defaults.get(walkPath));
            corrected++;
        }
        // 0.12.1 (53): the noslow walking maximum was the speed attribute too (0.10): walking diagonally with an
        // item in use on an out-of-model tick goes at 0.061, over 0.10 x 0.2. Only 0.10 is changed.
        String noSlowWalkPath = "checks.noslow.walkSpeed";
        if (version < 53 && config.isSet(noSlowWalkPath) && defaults.isSet(noSlowWalkPath)
                && Math.abs(config.getDouble(noSlowWalkPath) - 0.10) < 1.0e-9) {
            config.set(noSlowWalkPath, defaults.get(noSlowWalkPath));
            corrected++;
        }
        // 0.12.1 (57): the model check sums the evidence of its blocks. Its old buffer (maxBuffer) and
        // combatOnly are no longer read, so they are removed whatever their value; the new keys come from the jar.
        if (version < 57) {
            for (String dead : new String[] {"checks.model.maxBuffer", "checks.model.combatOnly"}) {
                if (config.isSet(dead) && !defaults.isSet(dead)) {
                    config.set(dead, null);
                    corrected++;
                }
            }
        }
        // 0.12.1 (63): the ladder ids, a step's reason key and the values of gui.theme, client-brand.mode and the
        // modcheck notice keys get their English names; the admin's values stay. Before the pass that
        // adds the jar's keys, which leaves the ladder alone when the server has one.
        if (version < 63) {
            corrected += dev.prisma.ac.compat.ConfigUpgrade.to63(config);
        }
        // 0.12.3 (64): the MX network (rnn) flags with three windows in a row above the threshold, not two: a legit
        // player was flagged at 2 of 2 with p 0.615. Only a config still at the old factory 2 and 2 is changed.
        if (version < 64) {
            corrected += dev.prisma.ac.compat.ConfigUpgrade.to64(config, defaults);
        }
        for (java.util.Map.Entry<String, Object> entry : oldFactory.entrySet()) {
            String path = entry.getKey();
            if (!config.isSet(path) || !defaults.isSet(path)) {
                continue;
            }
            Object current = config.get(path);
            Object old = entry.getValue();
            boolean same;
            if (old instanceof Boolean || old instanceof String) {
                same = old.equals(current);
            } else if (old instanceof java.util.List) {
                same = current instanceof java.util.List && old.equals(new java.util.ArrayList<>((java.util.List<?>) current));
            } else {
                same = current instanceof Number
                        && Math.abs(((Number) current).doubleValue() - ((Number) old).doubleValue()) < 1.0e-9;
            }
            if (same) {
                config.set(path, defaults.get(path));
                corrected++;
            }
        }
        int added = dev.prisma.ac.compat.ConfigUpgrade.addMissing(config, defaults);
        config.set("config-version", CONFIG_VERSION);
        saveConfig();
        getLogger().info(dev.prisma.ac.gui.Lang.t("config.yml aggiornato dalla versione ", "config.yml updated from version ") + version + dev.prisma.ac.gui.Lang.t(" alla ", " to ") + CONFIG_VERSION
                + ": " + corrected + dev.prisma.ac.gui.Lang.t(" valori corretti, ", " values corrected, ") + added + dev.prisma.ac.gui.Lang.t(" chiavi nuove. Copia del vecchio: config-backup-v", " new keys. Copy of the old one: config-backup-v")
                + version + dev.prisma.ac.gui.Lang.t(".yml. Per avere anche i commenti dei check nuovi, rinomina config.yml e riavvia.", ".yml. To also get the comments of the new checks, rename config.yml and restart."));
    }

    /**
     * Lists the checks that have no section in the server's config.yml.
     *
     * It happens to whoever updates the plugin: saveDefaultConfig() does not
     * overwrite an existing file, so the new sections do not appear. Those
     * checks now stay active anyway with the factory values, but it is right
     * that you know, because the thresholds you see in the file are not all
     * the ones in use.
     */
    private void warnAboutMissingSections() {
        PlayerData probe = new PlayerData(new java.util.UUID(0L, 0L), "probe");
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (Check check : probe.getChecks()) {
            if (!settings.hasSection(check.getName())) {
                missing.add(check.getName());
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        getLogger().warning(dev.prisma.ac.gui.Lang.t("Questi check girano con i valori di fabbrica perche' ", "These checks are running with factory values because ")
                + dev.prisma.ac.gui.Lang.t("il tuo config.yml non ha la loro sezione: ", "your config.yml does not have their section: ") + String.join(", ", missing));
        getLogger().warning(dev.prisma.ac.gui.Lang.t("Sono ATTIVI lo stesso. Per poterne cambiare le soglie, ", "They are ACTIVE anyway. To be able to change their thresholds, ")
                + dev.prisma.ac.gui.Lang.t("rinomina config.yml e riavvia: il plugin ne rigenera uno completo.", "rename config.yml and restart: the plugin regenerates a complete one."));
    }

    /** Only the terrain context, every tick. Deliberately very lightweight. */
    private void groundTask() {
        serverTick++;
        // History of the hitboxes of ALL players: whoever hits sees the
        // target as it was one ping ago, and we need to know where it was.
        for (Player player : Bukkit.getOnlinePlayers()) {
            org.bukkit.util.BoundingBox box = player.getBoundingBox();
            if (box != null) {
                entityHistory.record(player.getEntityId(), box.getMinX(), box.getMinY(), box.getMinZ(),
                        box.getMaxX(), box.getMaxY(), box.getMaxZ());
                // v8.2: hitbox dimensions for the client's view (triggerbot); a shrink is held for 1.5 s
                // who can be the target of an engagement by distance (a player the others see and fight)
                boolean spectator = player.getGameMode() == org.bukkit.GameMode.SPECTATOR;
                boolean engageable = !spectator && !player.isDead() && !player.isInvisible()
                        && (vanish == null || !vanish.isVanished(player))
                        && !dev.prisma.ac.compat.Floodgate.isBedrock(player.getUniqueId());
                dev.prisma.ac.data.ClientEntityView.noteDimensions(player.getEntityId(), box.getWidthX(),
                        box.getHeight(), dev.prisma.ac.util.Clock.millis(),
                        !spectator && !player.isInsideVehicle(), engageable);
            }
        }
        entityHistory.endTick();
        // 0.12.1: the real size of the mobs near players (spider, golem, chicken, baby, big or small slime)
        // BEFORE the hit: triggerbot, backtrack and reach B look at the mob even before hitting it, and a
        // mob without a size is not judged (see ClientEntityView.dims). Every 5 ticks, 12 blocks around.
        if (serverTick % 5 == 0) {
            long nowMs = dev.prisma.ac.util.Clock.millis();
            for (Player player : Bukkit.getOnlinePlayers()) {
                for (org.bukkit.entity.Entity near : player.getNearbyEntities(12.0, 8.0, 12.0)) {
                    if (near instanceof org.bukkit.entity.LivingEntity && !(near instanceof Player)) {
                        org.bukkit.util.BoundingBox nb = near.getBoundingBox();
                        dev.prisma.ac.data.ClientEntityView.noteMobDimensions(near.getEntityId(),
                                nb.getWidthX(), nb.getHeight(), nowMs);
                    }
                }
            }
        }
        if (serverTick % 200 == 0) {
            dev.prisma.ac.data.ClientEntityView.pruneMobDimensions(dev.prisma.ac.util.Clock.millis(), 60_000L);
        }
        if (serverTick % 200 == 0) {
            java.util.Set<Integer> online = new java.util.HashSet<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                online.add(player.getEntityId());
            }
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.keySet().retainAll(online);
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            Location location = player.getLocation();
            dev.prisma.ac.data.MovementContext context = data.getContext();
            try {
                // v4: support, water, cobwebs, ladders, friction, ceilings and
                // walls, on the player's bounding BOX and at the two positions (the one
                // accepted by the server and the last one arrived from Netty).
                sampler.sampleTick(player, data);
            } catch (Throwable error) {
                // A strange block from a plugin must not switch off the anticheat
                // for everyone: this player's sample is skipped.
                getLogger().log(java.util.logging.Level.FINE, dev.prisma.ac.gui.Lang.t("campione saltato per ", "sample skipped for ") + player.getName(), error);
            }
            context.insideBlock = isInsideBlock(player, context.noclipCells);
            // 0.12: how long they have been inside a Nether portal (inventory D)
            context.portalSince = isInsidePortal(player)
                    ? (context.portalSince != 0L ? context.portalSince : dev.prisma.ac.util.Clock.millis()) : 0L;

            // The adjacent walls for the velocity check: knockback against a
            // wall does not move anyone.
            if (context.velocityPending) {
                sampleWalls(location, context, data.getPendingVelocities().maxUngraded());
            }

            // Fast break: the damage per tick that the server computes NOW for
            // the block being dug.
            dev.prisma.ac.check.world.BreakCheck breaking = data.getBreakCheck();
            if (breaking.isDigging()) {
                int[] target = breaking.getTarget();
                if (player.getWorld().isChunkLoaded(target[0] >> 4, target[2] >> 4)) {
                    breaking.sampleDamage(player.getWorld().getBlockAt(target[0], target[1], target[2])
                            .getBreakSpeed(player));
                }
            }

            sampleVehicle(player, context);
            // the blocks and the entities around a boat the player steers, for the boat engine
            try {
                sampleBoat(player, data);
            } catch (Throwable error) {
                // a strange block or entity must not stop the loop for the others: this tick has no snapshot
                data.getBoatPhysicsCheck().sample(null, true);
            }
            // the same for a horse, a donkey or a mule, with the horse's values
            try {
                sampleHorse(player, data.getHorsePhysicsCheck(), HORSE);
            } catch (Throwable error) {
                data.getHorsePhysicsCheck().sample(null, true, null);
            }
            // and for a pig steered with a carrot on a stick, with the pig's speed and boost
            try {
                sampleHorse(player, data.getPigPhysicsCheck(), PIG);
            } catch (Throwable error) {
                data.getPigPhysicsCheck().sample(null, true, null);
            }
            // and for a strider steered with a warped fungus on a stick, warm and cold
            try {
                sampleHorse(player, data.getStriderPhysicsCheck(), STRIDER);
            } catch (Throwable error) {
                data.getStriderPhysicsCheck().sample(null, true, null);
            }
            // Auto totem: windows after the pop, clicks with the inventory closed, test.
            data.getAutoTotemCheck().tick(new dev.prisma.ac.compat.BukkitPlayerHandle(player));
            // 0.12: anti cactus, against the real block shapes (and the prick)
            try {
                dev.prisma.ac.listener.CactusShapes.judge(player, data);
            } catch (Throwable error) {
                // a strange player must not stop the loop for the others
            }

            // One transaction per tick: it is the timer's clock and the signal
            // that tells the velocity check when a knockback has arrived.
            data.getTransactions().send();
        }
    }

    /**
     * Can the player STEER the vehicle they are on? Same rules as
     * vanilla (who is the "controlling passenger"). Unknown = not
     * judged: better silent than wrong on the mobs of future versions.
     */
    private int vehicleControl(Player player, Entity vehicle, String type,
                               dev.prisma.ac.data.MovementContext context) {
        final int yes = dev.prisma.ac.data.MovementContext.CONTROL_YES;
        final int no = dev.prisma.ac.data.MovementContext.CONTROL_NO;
        final int unknown = dev.prisma.ac.data.MovementContext.CONTROL_UNKNOWN;
        java.util.List<Entity> passengers = vehicle.getPassengers();
        boolean first = passengers != null && !passengers.isEmpty()
                && passengers.get(0).getEntityId() == player.getEntityId();
        try {
            if (type.contains("BOAT") || type.contains("RAFT")) {
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti", "the front seat");
                return first ? yes : no;
            }
            if (type.contains("MINECART")) {
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("controllo (i carrelli non si guidano)", "control (minecarts cannot be steered)");
                return no;
            }
            if (vehicle instanceof org.bukkit.entity.Llama) {
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("controllo (i lama non si guidano)", "control (llamas cannot be steered)");
                return no;
            }
            if (vehicle instanceof org.bukkit.entity.Steerable) {
                // pig and strider: saddle AND the rod with the bait in hand
                String stick = stickFor(type);
                if (!((org.bukkit.entity.Steerable) vehicle).hasSaddle()) {
                    context.vehicleMissing = dev.prisma.ac.gui.Lang.t("sella", "a saddle");
                    return no;
                }
                if (!holding(player, stick)) {
                    context.vehicleMissing = stick.toLowerCase().replace('_', ' ') + dev.prisma.ac.gui.Lang.t(" in mano", " in hand");
                    return no;
                }
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti", "the front seat");
                return first ? yes : no;
            }
            if (vehicle instanceof org.bukkit.entity.AbstractHorse) {
                org.bukkit.inventory.ItemStack saddle =
                        ((org.bukkit.entity.AbstractHorse) vehicle).getInventory().getSaddle();
                boolean saddled = saddle != null && saddle.getType() != null
                        && saddle.getType().name().equals("SADDLE");
                if (!saddled) {
                    saddled = equipmentHas(vehicle, "SADDLE", "SADDLE");
                }
                if (!saddled) {
                    context.vehicleMissing = dev.prisma.ac.gui.Lang.t("sella", "a saddle");
                    return no;
                }
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti", "the front seat");
                return first ? yes : no;
            }
            if (type.contains("HAPPY_GHAST")) {
                if (!equipmentHas(vehicle, "BODY", "HARNESS")) {
                    context.vehicleMissing = "imbracatura";
                    return no;
                }
                return yes;
            }
            // Other mobs with the saddle in its slot (1.21.5+).
            if (equipmentHas(vehicle, "SADDLE", "SADDLE")) {
                context.vehicleMissing = dev.prisma.ac.gui.Lang.t("il posto davanti", "the front seat");
                return first ? yes : no;
            }
        } catch (Throwable missingApi) {
            return unknown;
        }
        return unknown;
    }

    private static String stickFor(String type) {
        return type.equals("STRIDER") ? "WARPED_FUNGUS_ON_A_STICK" : "CARROT_ON_A_STICK";
    }

    /**
     * for a saddled pig or strider the player rides in front, the hotbar slots (bit 0 = slot 0 ... bit 8)
     * and the off hand (bit 9) that hold its stick; 0 for any other vehicle. Netty compares it with the slot of the
     * packets, which can be ahead of this tick's sample.
     */
    private static int stickSlots(Player player, Entity vehicle, String type) {
        try {
            if (!(vehicle instanceof org.bukkit.entity.Steerable)
                    || !((org.bukkit.entity.Steerable) vehicle).hasSaddle()) {
                return 0;
            }
            java.util.List<Entity> passengers = vehicle.getPassengers();
            if (passengers == null || passengers.isEmpty()
                    || passengers.get(0).getEntityId() != player.getEntityId()) {
                return 0;
            }
            String stick = stickFor(type);
            org.bukkit.inventory.PlayerInventory inventory = player.getInventory();
            int mask = 0;
            for (int slot = 0; slot < 9; slot++) {
                if (isItem(inventory.getItem(slot), stick)) {
                    mask |= 1 << slot;
                }
            }
            if (isItem(inventory.getItemInOffHand(), stick)) {
                mask |= 1 << 9;
            }
            return mask;
        } catch (Throwable missingApi) {
            return 0;
        }
    }

    private static boolean isItem(org.bukkit.inventory.ItemStack item, String material) {
        return item != null && item.getType() != null && item.getType().name().equals(material);
    }

    private static boolean holding(Player player, String material) {
        org.bukkit.inventory.ItemStack main = player.getInventory().getItemInMainHand();
        org.bukkit.inventory.ItemStack off = player.getInventory().getItemInOffHand();
        return (main != null && main.getType() != null && main.getType().name().equals(material))
                || (off != null && off.getType() != null && off.getType().name().equals(material));
    }

    private static boolean equipmentHas(Entity entity, String slotName, String itemName) {
        if (!(entity instanceof org.bukkit.entity.LivingEntity)) {
            return false;
        }
        try {
            org.bukkit.inventory.EntityEquipment equipment = ((org.bukkit.entity.LivingEntity) entity).getEquipment();
            if (equipment == null) {
                return false;
            }
            org.bukkit.inventory.ItemStack item =
                    equipment.getItem(org.bukkit.inventory.EquipmentSlot.valueOf(slotName));
            return item != null && item.getType() != null && item.getType().name().contains(itemName);
        } catch (Throwable notSupported) {
            return false;
        }
    }

    /**
     * Walls in contact (or almost) in the four directions, at the feet and at the head.
     * v9.4: as far as the pending knockback can reach (a wind charge moves
     * up to ~1.2 blocks in one tick, a sprint hit 0.7-0.9) and also
     * at the height to which the knockback lifts the player.
     */
    private void sampleWalls(Location location, dev.prisma.ac.data.MovementContext context, double[] pending) {
        World world = location.getWorld();
        if (world == null) {
            return;
        }
        double x = location.getX();
        double y = location.getY();
        double z = location.getZ();
        // edge of the bounding box (0.3) + knockback: the last sampled point is the first one beyond
        double reach = Math.min(2.0, Math.max(0.75, 0.35 + pending[0]));
        double lift = Math.min(1.5, Math.max(0.0, pending[1]));
        context.blockedPosX = wallAt(world, x, y, z, 1, 0, reach, lift);
        context.blockedNegX = wallAt(world, x, y, z, -1, 0, reach, lift);
        context.blockedPosZ = wallAt(world, x, y, z, 0, 1, reach, lift);
        context.blockedNegZ = wallAt(world, x, y, z, 0, -1, reach, lift);
        context.blockedAt = dev.prisma.ac.util.Clock.millis();
    }

    private boolean wallAt(World world, double x, double y, double z, int dirX, int dirZ,
                           double reach, double lift) {
        double[] sides = {-0.29, 0.29};
        for (double d = 0.35; d - 0.45 < reach; d += 0.45) {
            for (int level = 0; level < (lift > 0.3 ? 4 : 2); level++) {
                double h = level == 0 ? 0.1 : level == 1 ? 1.5 : level == 2 ? lift + 0.1 : lift + 1.5;
                for (double side : sides) {
                    double px = x + dirX * d + (dirX == 0 ? side : 0.0);
                    double pz = z + dirZ * d + (dirZ == 0 ? side : 0.0);
                    int fx = (int) Math.floor(px);
                    int fy = (int) Math.floor(y + h);
                    int fz = (int) Math.floor(pz);
                    org.bukkit.block.Block block = world.getBlockAt(fx, fy, fz);
                    if (block != null && !block.isPassable()) {
                        return true;
                    }
                    // fences, walls and closed fence gates stand 1.5 high, and their top half is in
                    // the cell above them, which is passable (a jump next to a fence)
                    if (y + h - fy < 0.5 && tallBelow(world.getBlockAt(fx, fy - 1, fz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A block whose collision rises half a block above its cell: a fence, a wall, a closed fence gate. */
    private static boolean tallBelow(org.bukkit.block.Block block) {
        if (block == null || block.isPassable()) {
            return false;
        }
        org.bukkit.Material type = block.getType();
        return org.bukkit.Tag.FENCES.isTagged(type) || org.bukkit.Tag.WALLS.isTagged(type)
                || org.bukkit.Tag.FENCE_GATES.isTagged(type);
    }

    /**
     * the walls as the server sends a knockback (main thread, right before the velocity packet). The
     * tick's sample comes up to 50 ms later, and with a low ping the knockback movement arrives before it: judged
     * with no wall, a hit into a wall was "not taken".
     */
    public final class KnockbackWalls implements org.bukkit.event.Listener {
        @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
        public void onVelocity(org.bukkit.event.player.PlayerVelocityEvent event) {
            Player player = event.getPlayer();
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                return;
            }
            org.bukkit.util.Vector velocity = event.getVelocity();
            double[] pending = data.getPendingVelocities().maxUngraded();
            sampleWalls(player.getLocation(), data.getContext(), new double[]{
                    Math.max(pending[0], Math.hypot(velocity.getX(), velocity.getZ())),
                    Math.max(pending[1], velocity.getY())});
        }
    }

    /** 0.12.1 (fakelag): behind a proxy the TCP ping is the proxy's, not the player's. Read at startup. */
    private Boolean behindProxy;
    private int syncRuns;

    private void syncTask() {
        if (behindProxy == null) {
            behindProxy = dev.prisma.ac.compat.BukkitProxy.behindProxy();
            if (behindProxy) {
                getLogger().info(dev.prisma.ac.gui.Lang.t("fakelag spento: il server e' dietro un proxy (il ping TCP e' quello del proxy).", "fakelag off: the server is behind a proxy (the TCP ping is the proxy's)."));
            }
        }
        boolean sampleLag = (++syncRuns & 1) == 0; // every second (the task runs every 10 ticks)
        // server struggling: the PINGs go out late because of it, the sample is not the client's
        if (sampleLag && getStaff() != null && getStaff().getTps() < 19.5) {
            sampleLag = false;
        }
        // many players from the same network address = a proxy or a tunnel in front: the TCP ping is its own
        java.util.Map<java.net.InetAddress, Integer> perAddress = new java.util.HashMap<>();
        if (sampleLag && !behindProxy) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                java.net.InetAddress wire = dev.prisma.ac.compat.PacketEventsHook.wireAddress(player);
                if (wire != null) {
                    perAddress.merge(wire, 1, Integer::sum);
                }
            }
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            data.setInVehicle(player.isInsideVehicle());
            if (sampleLag) {
                double tcp = -1.0;
                if (!behindProxy) {
                    Object channel = dev.prisma.ac.compat.PacketEventsHook.channel(player);
                    java.net.InetAddress wire = dev.prisma.ac.compat.PacketEventsHook.wireAddress(player);
                    java.net.InetAddress real = player.getAddress() == null ? null : player.getAddress().getAddress();
                    // the connection does not come from the player: local or private address (proxy on the same
                    // machine), different from the player's (address forwarding), or shared by many
                    boolean relayed = wire == null || dev.prisma.ac.staff.AltGuard.sharedOrLocal(wire)
                            || (real != null && !real.equals(wire)) || perAddress.getOrDefault(wire, 0) >= 3;
                    tcp = channel == null || relayed ? -1.0 : dev.prisma.ac.util.TcpRtt.millis(channel);
                }
                data.getFakeLagCheck().onSample(tcp, data.getTransactions().minRttMs());
            }
            // 0.12: whoever holds back keepalives (ping spoof) still keeps the real transaction ping
            data.setTransactionPing(data.getPingSpoofCheck().correctedPing(
                    dev.prisma.ac.compat.PacketEventsHook.ping(player)));

            // Slow decay of the total VL: without this, whoever plays long
            // enough ends up accumulating noise until the ban.
            data.decayVl(0.02);
        }
    }

    /**
     * Samples the DIRECTION toward the target. Runs on the main thread every 2 ticks,
     * only for those who are fighting.
     *
     * It does not compute any angle: the Netty thread does that on every packet.
     * The first version computed the "before" and "after" angle here, and on a
     * real trace it turned out they were always the same number for 500ms in a row,
     * making the check unusable.
     */
    private void targetTask() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            // Flags that the Netty thread cannot read by itself.
            data.updateMovementFlags(
                    player.getAllowFlight() || player.isFlying()
                            || player.getGameMode() == org.bukkit.GameMode.CREATIVE
                            || player.getGameMode() == org.bukkit.GameMode.SPECTATOR,
                    player.isGliding(),
                    player.getLocation().getBlock().isLiquid()
                            || player.getEyeLocation().getBlock().isLiquid(),
                    player.hasPotionEffect(org.bukkit.potion.PotionEffectType.LEVITATION)
                            || player.hasPotionEffect(org.bukkit.potion.PotionEffectType.SLOW_FALLING)
                            || player.hasPotionEffect(org.bukkit.potion.PotionEffectType.JUMP_BOOST),
                    player.getGameMode() == org.bukkit.GameMode.SPECTATOR);

            data.setEntityId(player.getEntityId());
            sampleMovementContext(player, data);
            try {
                sampler.sampleSlow(player, data);
            } catch (Throwable error) {
                getLogger().log(java.util.logging.Level.FINE, dev.prisma.ac.gui.Lang.t("attributi non letti per ", "attributes not read for ") + player.getName(), error);
            }

            if (!data.isInCombat(1000L)) {
                data.clearTarget();
                continue;
            }
            int targetId = data.getLastAttackedEntityId();
            if (targetId < 0) {
                continue;
            }

            // getNearbyEntities instead of scanning the whole world: the target
            // is necessarily within hitting range, so a few blocks are enough.
            Entity target = null;
            for (Entity entity : player.getWorld().getNearbyEntities(player.getLocation(), 8.0, 8.0, 8.0)) {
                if (entity.getEntityId() == targetId) {
                    target = entity;
                    break;
                }
            }
            if (target == null) {
                continue;
            }

            Location eye = player.getEyeLocation();
            Location targetLocation = target.getLocation();
            double dx = targetLocation.getX() - eye.getX();
            double dy = (targetLocation.getY() + target.getHeight() * 0.5) - eye.getY();
            double dz = targetLocation.getZ() - eye.getZ();

            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) Math.toDegrees(Math.atan2(-dy, Math.sqrt(dx * dx + dz * dz)));

            // Valid 150ms: a little more than the 2-tick interval, so if the task
            // skips a round the check stops instead of using old data.
            data.updateTarget(yaw, pitch, 150L);
            // History for the rough reach compensation.
            data.pushTargetPosition(targetId, targetLocation.getX(),
                    targetLocation.getY() + target.getHeight() * 0.5,
                    targetLocation.getZ());
        }
    }

    /**
     * Fills the movement context. Runs on the main thread every 2 ticks.
     *
     * Block types are compared by NAME instead of with an enum: block names
     * change little between Minecraft versions, while the enum constants
     * disappear and no longer compile. Less elegant, much more
     * resistant to a server update.
     */
    private void sampleMovementContext(Player player, PlayerData data) {
        dev.prisma.ac.data.MovementContext context = data.getContext();

        context.sprinting = player.isSprinting();
        context.sneaking = player.isSneaking();
        context.usingItem = player.isHandRaised();
        // 0.12.1: since when the server has seen the item in use (multiaction A and B)
        if (!context.usingItem) {
            context.usingSince = 0L;
        } else if (context.usingSince == 0L) {
            context.usingSince = dev.prisma.ac.util.Clock.millis();
        }
        context.riptiding = player.isRiptiding();
        context.riptideSamples++; // after the flag (RiptideWindow), one writer: this thread
        try {
            context.weaving = player.hasPotionEffect(org.bukkit.potion.PotionEffectType.WEAVING);
        } catch (Throwable oldServer) {
            context.weaving = false; // before 1.21 the effect does not exist
        }

        String feet = blockName(player.getLocation());
        String eyes = blockName(player.getEyeLocation());
        context.inWater = feet.contains("WATER") || eyes.contains("WATER");
        context.onClimbable = feet.contains("LADDER") || feet.contains("VINE")
                || feet.contains("SCAFFOLDING") || feet.contains("TWISTING")
                || feet.contains("WEEPING");
        // 0.12.1: the ice is UNDER the feet (before, the feet block was checked, i.e. the air above the
        // ice: onIce was almost never true and speed did not give the ice margin)
        context.onIce = feet.contains("ICE")
                || blockName(player.getLocation().subtract(0.0, 0.500001, 0.0)).contains("ICE");


        context.speedAmplifier = amplifier(player, org.bukkit.potion.PotionEffectType.SPEED);
        context.slownessAmplifier = amplifier(player, org.bukkit.potion.PotionEffectType.SLOWNESS);
        context.jumpBoostAmplifier = amplifier(player, org.bukkit.potion.PotionEffectType.JUMP_BOOST);
        context.dolphinsGrace = player.hasPotionEffect(org.bukkit.potion.PotionEffectType.DOLPHINS_GRACE);
        context.depthStrider = depthStrider(player);
        context.swiftSneak = swiftSneak(player);
        // Entities in contact: each one can push the player. In a
        // PvP brawl these are real displacements the client did not decide.
        // Also above the head (EntityContact): a strider on the lava pushes a
        // player swimming up under it, a boat on the water stops one.
        int pushers = 0;
        int hard = 0;
        Location here = player.getLocation();
        double[] region = dev.prisma.ac.physics.EntityContact.region(here.getX(), here.getY(), here.getZ(),
                player.getBoundingBox().getMaxY());
        for (Entity nearby : player.getWorld().getNearbyEntities(new org.bukkit.util.BoundingBox(region[0],
                region[1], region[2], region[3], region[4], region[5]))) {
            if (nearby.getEntityId() == player.getEntityId()) {
                continue;
            }
            // Only "solid" entities push: items on the ground, arrows and experience
            // orbs do not.
            String kind = nearby.getType().name();
            if (nearby instanceof org.bukkit.entity.LivingEntity || kind.contains("BOAT")
                    || kind.contains("RAFT") || kind.contains("MINECART")) {
                org.bukkit.util.BoundingBox box = nearby.getBoundingBox();
                // strict, like the bench (touching faces do not push)
                if (dev.prisma.ac.physics.EntityContact.overlaps(region, new double[]{box.getMinX(),
                        box.getMinY(), box.getMinZ(), box.getMaxX(), box.getMaxY(), box.getMaxZ()})) {
                    pushers++;
                }
                // solid for the player's movement: collided with, stood on, swum up against
                if (kind.contains("BOAT") || kind.contains("RAFT") || kind.equals("SHULKER")
                        || kind.equals("HAPPY_GHAST")) {
                    hard++;
                }
            }
        }
        // 0.12: the server does not see the aurabot test's bot, but the
        // client does and pushes it away like a real player.
        dev.prisma.ac.staff.test.AuraBot bot = dev.prisma.ac.staff.test.AuraBot.of(player.getUniqueId());
        if (bot != null) {
            Location at = player.getLocation();
            if (bot.mayPush(at.getX(), at.getY(), at.getZ(), dev.prisma.ac.util.Clock.millis(),
                    Math.max(500L, data.getTransactionPing() + 400L))) {
                pushers++;
            }
        }
        context.nearbyPushers = pushers;
        context.nearbyHardColliders = hard;

    }

    /**
     * Boat: support and water by looking at the WORLD under the boat. Never
     * vehicle.isOnGround(): since 1.21.4 the server copies it from the client's
     * packet, so a boat fly declares it true and acquits itself.
     * Runs every tick, because the boat packets arrive every tick.
     */
    private void sampleVehicle(Player player, dev.prisma.ac.data.MovementContext context) {
        Entity vehicle = player.getVehicle();
        if (vehicle == null) {
            context.inBoat = false;
            context.vehicleSupported = true;
            context.vehicleId = -1;
            context.vehicleControl = dev.prisma.ac.data.MovementContext.CONTROL_UNKNOWN;
            context.vehicleStickSlots = 0;
            context.vehicleGround = "";
            return;
        }
        String type = vehicle.getType().name();
        long now = dev.prisma.ac.util.Clock.millis();
        if (context.vehicleId != vehicle.getEntityId()) {
            context.vehicleMountedAt = now;
        }
        context.vehicleId = vehicle.getEntityId();
        context.lastVehicleAt = now;
        context.vehicleTypeName = type;

        // No saddle: can they really steer it?
        int control = vehicleControl(player, vehicle, type, context);
        context.vehicleControl = control;
        if (control == dev.prisma.ac.data.MovementContext.CONTROL_YES) {
            context.vehicleControlAt = now;
        }
        // where the stick is, for the moves that arrive before the main thread sees a slot change
        context.vehicleStickSlots = stickSlots(player, vehicle, type);

        if (!(type.contains("BOAT") || type.contains("RAFT"))) {
            context.inBoat = false;
            context.vehicleSupported = true;
            context.vehicleGround = "";
            return;
        }
        context.inBoat = true;
        context.vehicleY = vehicle.getLocation().getY();

        org.bukkit.util.BoundingBox box = vehicle.getBoundingBox();
        World world = vehicle.getWorld();
        if (box == null || world == null) {
            context.vehicleSupportedAt = now;
            context.vehicleGround = "";
            return;
        }
        double[] xs = {box.getMinX() + 0.01, (box.getMinX() + box.getMaxX()) / 2, box.getMaxX() - 0.01};
        double[] zs = {box.getMinZ() + 0.01, (box.getMinZ() + box.getMaxZ()) / 2, box.getMaxZ() - 0.01};
        // Empty before the loop: without a block at the centre the last boat's ground must not stay. Kept in a
        // local and written once, because the recorder reads the field from the Netty thread.
        String ground = "";
        boolean supported = false;
        boolean water = false;
        boolean bounce = false;
        for (double x : xs) {
            for (double z : zs) {
                int bx = (int) Math.floor(x);
                int bz = (int) Math.floor(z);
                org.bukkit.block.Block below = world.getBlockAt(bx, (int) Math.floor(box.getMinY() - 0.05), bz);
                if (below != null) {
                    String name = below.getType().name();
                    if (x == xs[1] && z == zs[1]) {
                        // what the centre of the boat rests on (the #VEHICLE rows of /prisma record)
                        ground = name;
                    }
                    if (!below.isPassable()) {
                        supported = true;
                    }
                    if (name.contains("SLIME") || name.contains("BED") || name.contains("HONEY")) {
                        bounce = true;
                    }
                }
                // Water inside the boat or up to half a block below: it floats.
                for (double dy : new double[]{0.1, -0.3, -0.6}) {
                    org.bukkit.block.Block b = world.getBlockAt(bx, (int) Math.floor(box.getMinY() + dy), bz);
                    if (b != null) {
                        String name = b.getType().name();
                        if (b.isLiquid() || name.contains("WATER") || name.contains("BUBBLE")
                                || name.contains("KELP") || name.contains("SEAGRASS")) {
                            water = true;
                        }
                    }
                }
            }
        }
        context.vehicleGround = ground;
        context.vehicleSupported = supported || water;
        if (supported) {
            context.vehicleSupportedAt = now;
        }
        if (water) {
            context.vehicleWaterAt = now;
        }
        if (bounce) {
            context.vehicleBounceAt = now;
        }
    }

    /** false once the server turned out not to have Paper's Leashable (Spigot). */
    private static volatile boolean leashApi = true;

    /**
     * for a boat the player steers, the blocks around it and whether something that can move it is
     * close: a mob, another boat, a minecart, an end crystal, a leash. The boat engine knows the blocks only:
     * with one of those close it does not judge. The snapshot is the boat's own (it goes ahead of the boat, and
     * it is compared with its own previous one), never the player's.
     */
    private void sampleBoat(Player player, PlayerData data) {
        dev.prisma.ac.check.movement.BoatPhysicsCheck boat = data.getBoatPhysicsCheck();
        double[] range = boat.range();
        if (range == null) {
            return;
        }
        Entity vehicle = player.getVehicle();
        if (vehicle == null) {
            boat.sample(null, true);
            return;
        }
        World world = vehicle.getWorld();
        boolean disturbed = leashed(vehicle);
        if (!disturbed) {
            for (Entity nearby : world.getNearbyEntities(new org.bukkit.util.BoundingBox(
                    range[0], range[1], range[2], range[3], range[4], range[5]))) {
                if (nearby.getEntityId() == vehicle.getEntityId() || vehicle.equals(nearby.getVehicle())
                        || nearby.isDead()) {
                    continue;
                }
                if (nearby instanceof Player
                        && ((Player) nearby).getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                    continue;
                }
                String kind = nearby.getType().name();
                if (nearby instanceof org.bukkit.entity.LivingEntity || kind.contains("BOAT")
                        || kind.contains("RAFT") || kind.contains("MINECART") || kind.equals("END_CRYSTAL")) {
                    disturbed = true;
                    break;
                }
            }
        }
        boat.sample(new dev.prisma.ac.physics.BukkitBlocks(world), disturbed);
    }

    /**
     * for a horse, a donkey or a mule the player steers, as {@link #sampleBoat}: the blocks around it,
     * whether something that can move it is close, and the horse's values (attributes and effects) this tick.
     * the same for a pig ({@link dev.prisma.ac.listener.PigSampler}) and a strider
     * ({@link dev.prisma.ac.listener.StriderSampler}), as {@code mount} says.
     */
    private void sampleHorse(Player player, dev.prisma.ac.check.movement.HorsePhysicsCheck horse, int mount) {
        if (mount == STRIDER) {
            // as the pig's below
            Entity ridden = player.getVehicle();
            ((dev.prisma.ac.check.movement.StriderPhysicsCheck) horse).phantom(
                    ridden == null ? 0 : dev.prisma.ac.listener.StriderSampler.phantomTotal(ridden),
                    ridden == null ? null : dev.prisma.ac.listener.StriderSampler.speeds(ridden));
        }
        if (mount == PIG) {
            // the pig's boost is kept even when this rider is not judged: the next one may be
            Entity ridden = player.getVehicle();
            ((dev.prisma.ac.check.movement.PigPhysicsCheck) horse).phantom(
                    ridden == null ? 0 : dev.prisma.ac.listener.PigSampler.phantomTotal(ridden),
                    ridden == null ? Double.NaN : dev.prisma.ac.listener.PigSampler.movementSpeed(ridden));
        }
        double[] range = horse.range();
        if (range == null) {
            return;
        }
        Entity vehicle = player.getVehicle();
        if (vehicle == null) {
            horse.sample(null, true, null);
            return;
        }
        World world = vehicle.getWorld();
        boolean disturbed = leashed(vehicle);
        if (!disturbed) {
            for (Entity nearby : world.getNearbyEntities(new org.bukkit.util.BoundingBox(
                    range[0], range[1], range[2], range[3], range[4], range[5]))) {
                if (nearby.getEntityId() == vehicle.getEntityId() || vehicle.equals(nearby.getVehicle())
                        || nearby.isDead()) {
                    continue;
                }
                if (nearby instanceof Player
                        && ((Player) nearby).getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                    continue;
                }
                String kind = nearby.getType().name();
                if (nearby instanceof org.bukkit.entity.LivingEntity || kind.contains("BOAT")
                        || kind.contains("RAFT") || kind.contains("MINECART") || kind.equals("END_CRYSTAL")) {
                    disturbed = true;
                    break;
                }
            }
        }
        horse.sample(new dev.prisma.ac.physics.BukkitBlocks(world), disturbed,
                mount == STRIDER ? dev.prisma.ac.listener.StriderSampler.read(vehicle)
                        : mount == PIG ? dev.prisma.ac.listener.PigSampler.read(vehicle)
                        : dev.prisma.ac.listener.HorseSampler.read(vehicle));
    }

    /** whose values {@link #sampleHorse} reads. */
    private static final int HORSE = dev.prisma.ac.physics.HorsePhysics.Tracker.HORSE;
    private static final int PIG = dev.prisma.ac.physics.HorsePhysics.Tracker.PIG;
    private static final int STRIDER = dev.prisma.ac.physics.HorsePhysics.Tracker.STRIDER;

    /** Is the vehicle on a leash? A leash pulls the boat, and the boat engine does not know it. */
    private static boolean leashed(Entity vehicle) {
        if (!leashApi) {
            return false;
        }
        try {
            return vehicle instanceof io.papermc.paper.entity.Leashable
                    && ((io.papermc.paper.entity.Leashable) vehicle).isLeashed();
        } catch (LinkageError error) {
            leashApi = false;
            return false;
        }
    }

    /**
     * Does the player's bounding box touch that of a non-passable block?
     *
     * The BOXES are compared, not the cells: a player on a slab is in the
     * slab's cell but above its box, and with a cell-to-cell comparison they
     * would appear to be inside a block. This way instead slabs, stairs, walls
     * and gates come out right on their own.
     *
     * The player's bounding box is shrunk by 1/16: without that, simply
     * standing on a block counts as contact, because the feet touch
     * the top face exactly.
     *
     * only the low part of the box, as tall as the crawling one (NoClipCheck.judgedBox). The client
     * always has a pose that fits where that part is free; the server's pose can be a standing one for a while.
     *
     * a block that changed while the player's whole box (shrunk the same way) was already inside it (a
     * door closed on them, by their click or by the server) does not count while they stay in it: vanilla lets
     * them stand in it and walk out ({@link dev.prisma.ac.check.movement.NoClipCells}). So every cell of the whole
     * box is read, also the passable ones (an open fence gate has no shape and can close), from the layer under
     * the box: a fence, a wall or a gate there is 1.5 high and reaches into the box (vanilla's collision reads that
     * layer too). Before, the shapes of that layer were not read.
     */
    private boolean isInsideBlock(Player player, dev.prisma.ac.check.movement.NoClipCells cells) {
        World world = player.getWorld();
        if (world == null) {
            return false;
        }
        org.bukkit.util.BoundingBox full = player.getBoundingBox();
        double s = dev.prisma.ac.check.movement.NoClipCheck.SHRINK;
        org.bukkit.util.BoundingBox body = new org.bukkit.util.BoundingBox(full.getMinX() + s, full.getMinY() + s,
                full.getMinZ() + s, full.getMaxX() - s, full.getMaxY() - s, full.getMaxZ() - s);
        double[] b = dev.prisma.ac.check.movement.NoClipCheck.judgedBox(full.getMinX(), full.getMinY(),
                full.getMinZ(), full.getMaxX(), full.getMaxY(), full.getMaxZ());
        org.bukkit.util.BoundingBox box = new org.bukkit.util.BoundingBox(b[0], b[1], b[2], b[3], b[4], b[5]);

        boolean inside = false;
        cells.begin(world);
        try {
            for (int x = (int) Math.floor(body.getMinX()); x <= (int) Math.floor(body.getMaxX()); x++) {
                for (int y = (int) Math.floor(body.getMinY()) - 1; y <= (int) Math.floor(body.getMaxY()); y++) {
                    for (int z = (int) Math.floor(body.getMinZ()); z <= (int) Math.floor(body.getMaxZ()); z++) {
                        org.bukkit.block.Block block = world.getBlockAt(x, y, z);
                        boolean inBody = false;
                        boolean inJudged = false;
                        // Blocks one can legitimately be inside: scaffolding and powder snow.
                        String name = block.getType().name();
                        if (!block.isPassable() && !name.contains("SCAFFOLDING") && !name.contains("POWDER_SNOW")) {
                            // 0.12.1 (found with a Baritone test run): the COLLISION shape, not the outline. getBoundingBox() is the
                            // selection box: soul sand (and mud) is full in outline but 14/16 tall in collision, and
                            // anyone walking on it was "inside a solid block" at every step.
                            // The shape is relative to the block: the boxes are moved into its coordinates.
                            org.bukkit.util.VoxelShape shape = block.getCollisionShape();
                            inBody = shape.overlaps(body.clone().shift(-x, -y, -z));
                            inJudged = inBody && shape.overlaps(box.clone().shift(-x, -y, -z));
                        }
                        if (!cells.held(x, y, z, block.getBlockData(), inBody) && inJudged) {
                            inside = true;
                        }
                    }
                }
            }
        } finally {
            cells.end();
        }
        return inside;
    }

    /**
     * 0.12: does the player's bounding box overlap a Nether portal?
     * Like vanilla: the thin shape of the portal counts, not the cell.
     */
    private boolean isInsidePortal(Player player) {
        World world = player.getWorld();
        if (world == null) {
            return false;
        }
        org.bukkit.util.BoundingBox box = player.getBoundingBox();
        for (int x = (int) Math.floor(box.getMinX()); x <= (int) Math.floor(box.getMaxX()); x++) {
            for (int y = (int) Math.floor(box.getMinY()); y <= (int) Math.floor(box.getMaxY()); y++) {
                for (int z = (int) Math.floor(box.getMinZ()); z <= (int) Math.floor(box.getMaxZ()); z++) {
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    org.bukkit.block.Block block = world.getBlockAt(x, y, z);
                    if (block.getType() != org.bukkit.Material.NETHER_PORTAL) {
                        continue;
                    }
                    org.bukkit.util.BoundingBox shape = block.getBoundingBox();
                    if (shape == null || shape.getVolume() <= 0.0 || shape.overlaps(box)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private String blockName(Location location) {
        org.bukkit.block.Block block = location.getBlock();
        return block == null ? "" : block.getType().name();
    }

    /** Depth Strider level on the boots, 0 if absent. */
    private int depthStrider(Player player) {
        org.bukkit.inventory.ItemStack boots = player.getInventory().getBoots();
        if (boots == null) {
            return 0;
        }
        return boots.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.DEPTH_STRIDER);
    }

    private int swiftSneak(Player player) {
        org.bukkit.inventory.ItemStack leggings = player.getInventory().getLeggings();
        if (leggings == null) {
            return 0;
        }
        return leggings.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.SWIFT_SNEAK);
    }

    private int amplifier(Player player, org.bukkit.potion.PotionEffectType type) {
        org.bukkit.potion.PotionEffect effect = player.getPotionEffect(type);
        return effect == null ? 0 : effect.getAmplifier() + 1;
    }

    /** Called by the Netty thread when a check exceeds the threshold. */
    public void handleViolation(PlayerData data, Check check, String info) {
        if (!isEnabled()) {
            return; // v10: async computations finished after shutdown
        }
        Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
        if (player != null && player.hasPermission("prisma.bypass")) {
            return;
        }

        String message = ChatColor.translateAlternateColorCodes('&', settings.getAlertFormat()
                .replace("%player%", data.getName())
                .replace("%check%", check.getCategory() + " " + check.getName())
                .replace("%info%", info)
                .replace("%vl%", String.valueOf(MathUtil.round(data.getTotalVl(), 1))));

        // Back on the main thread: from here on the Bukkit API is touched.
        Bukkit.getScheduler().runTask(this, () -> {
            if (staff != null) {
                // Clickable alerts (colors, ping, tps, client), Discord, automatic
                // tests, per-check punishments, VL reset.
                staff.onViolation(data, check, info);
            } else {
                for (UUID uuid : alertViewers) {
                    Player viewer = Bukkit.getPlayer(uuid);
                    if (viewer != null) {
                        viewer.sendMessage(message);
                    }
                }
            }
            if (tools != null) {
                // 0.12: history on file and statistics; in the console only with logs.console: true
                tools.onFlag(data, check, info);
            } else {
                getLogger().info("[flag] " + data.getName() + " -> " + check.getName() + " (" + info + ")");
            }
        });

        // v8.2: every flag feeds the sus list.
        if (suspicion != null) {
            suspicion.onViolation(data, check, info);
        }

        // The punishment ladder decides by itself whether it is time to intervene.
        punishments.evaluate(data, check);
    }

    /**
     * v10: notice to the staff WITHOUT a violation (no VL, no punishment
     * ladder). For information that is not evidence, such as "this client
     * blocks translations".
     */
    public void sendNotice(PlayerData data, String label, String info) {
        if (!isEnabled()) {
            return;
        }
        Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
        if (player != null && player.hasPermission("prisma.bypass")) {
            return;
        }
        // its own format: the normal alert's "ha fallito" (failed) would be false here
        String format = getConfig().getString("notice-format",
                "&8[&bPrisma&8] &f%player% &7- &f%check% &8(&7%info%&8) &8%ping%ms");
        String message = ChatColor.translateAlternateColorCodes('&', format
                .replace("%player%", data.getName())
                .replace("%check%", label)
                .replace("%info%", info)
                .replace("%vl%", String.valueOf(MathUtil.round(data.getTotalVl(), 1)))
                .replace("%ping%", String.valueOf(data.getTransactionPing())));
        Bukkit.getScheduler().runTask(this, () -> {
            for (UUID uuid : alertViewers) {
                Player viewer = Bukkit.getPlayer(uuid);
                if (viewer != null) {
                    viewer.sendMessage(message);
                }
            }
            getLogger().info("[info] " + data.getName() + " -> " + label + " (" + info + ")");
        });
    }

    /** Debug messages to the staff who are watching a player. */
    public void sendDebug(PlayerData data, String message) {
        String formatted = ChatColor.translateAlternateColorCodes('&',
                "&8[&bD&8] &f" + data.getName() + " &8| " + message);
        for (UUID uuid : data.getDebugViewers()) {
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer != null) {
                viewer.sendMessage(formatted);
            }
        }
    }

    public DataManager getDataManager() {
        return dataManager;
    }

    public Settings getSettings() {
        return settings;
    }

    public dev.prisma.ac.listener.WorldSampler getSampler() {
        return sampler;
    }

    public dev.prisma.ac.data.EntityHistory getEntityHistory() {
        return entityHistory;
    }

    public long getServerTick() {
        return serverTick;
    }

    public RecorderService getRecorder() {
        return recorder;
    }

    public AimModel getModel() {
        return model;
    }

    public dev.prisma.ac.punish.PunishmentService getPunishments() {
        return punishments;
    }

    public dev.prisma.ac.esp.AntiXrayService getAntiXray() {
        return antiXray;
    }

    public dev.prisma.ac.esp.FakeStatsFilter getFakeStats() {
        return fakeStats;
    }

    public dev.prisma.ac.modcheck.ModCheckService getModCheck() {
        return modCheck;
    }

    public dev.prisma.ac.esp.VisibilityService getVisibility() {
        return visibility;
    }

    public dev.prisma.ac.staff.StaffAppointments getAppointments() {
        return appointments;
    }

    public Set<UUID> getAlertViewers() {
        return alertViewers;
    }

    /** GUI: the staff part (GUI, punishments, tests). Null before onEnable. */
    /** 0.12: flag history, statistics, replay, zones. Null before onEnable. */
    public dev.prisma.ac.staff.StaffTools getTools() {
        return tools;
    }

    public dev.prisma.ac.staff.StaffModule getStaff() {
        return staff;
    }

    public dev.prisma.ac.staff.test.StrafeTargets getStrafeTargets() {
        return strafeTargets;
    }

    public dev.prisma.ac.vanish.VanishService getVanish() {
        return vanish;
    }

    public dev.prisma.ac.sus.SuspicionService getSuspicion() {
        return suspicion;
    }

    public dev.prisma.ac.sus.SusCommand getSusCommand() {
        return susCommand;
    }
}
