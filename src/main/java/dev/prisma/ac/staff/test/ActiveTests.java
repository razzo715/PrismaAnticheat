package dev.prisma.ac.staff.test;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The active tests: a command for staff, optionally automatic.
 *
 * <pre>
 *   /prisma test &lt;player&gt; autototem   moves the totem and measures the reaction
 *   /prisma test &lt;player&gt; knockback   gives a push and measures the displacement
 *   /prisma test &lt;player&gt; bot         an invisible bot above the back of the head (also /bot check)
 *   /prisma test &lt;player&gt; lure        an invisible decoy in front of the crosshair (aimbot, aim assist)
 * </pre>
 *
 * Automatic mode:
 * <ul>
 *   <li>autototem: it is test C of the check ({@code checks.autototem.challenge});
 *       with 1 the check runs it by itself when the reaction is suspicious, with 0
 *       only staff launch it;</li>
 *   <li>knockback: {@code tests.knockback.auto}; with true it starts by itself
 *       when the velocity check flags (once every cooldownSeconds per
 *       player), so staff immediately get a second measurement;</li>
 *   <li>bot (0.12): {@code checks.aurabot.challenge}; with 1 it starts by itself
 *       when an aim or combat check flags someone who is
 *       fighting (once every cooldownSeconds per player).</li>
 *   <li>lure: {@code checks.lure.auto}; with 1 it starts by itself while the player fights (a hit in the last
 *       2 s), once every {@code everySeconds} per player.</li>
 * </ul>
 *
 * Everything from the MAIN THREAD.
 */
public final class ActiveTests implements Listener {

    public static final List<String> TYPES = List.of("autototem", "knockback", "bot", "lure");

    /**
     * 0.12: the checks that start the bot by themselves: those that see an
     * aimbot or a killaura. Not the unrelated ones (totem, armor,
     * crystals, knockback, criticals, mace).
     */
    private static final java.util.Set<String> BOT_TRIGGERS = java.util.Set.of(
            "killaura", "reaction", "silentaura", "switchaura", "hitbox", "reach", "handnoclip",
            "keepsprint", "triggerbot", "backtrack", "autoclicker",
            // 0.12.1: the weak killaura signals (never punishable): the bot acts as a safe confirmation
            "lockpoint");

    private final PrismaPlugin plugin;
    private final Map<UUID, ActiveTest> running = new HashMap<>();
    private final Map<UUID, Long> lastAutoKnockback = new HashMap<>();
    private final Map<UUID, Long> lastAutoBot = new HashMap<>();
    private final Map<UUID, Long> lastAutoLure = new HashMap<>();
    private int scanTicks;
    private BukkitTask task;

    private volatile boolean knockbackAuto;
    private volatile double knockbackStrength = 0.4;
    private volatile long knockbackCooldownMs = 300_000L;

    public ActiveTests(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        knockbackAuto = config.getBoolean("tests.knockback.auto", false);
        knockbackStrength = Math.max(0.1, Math.min(1.5, config.getDouble("tests.knockback.strength", 0.4)));
        knockbackCooldownMs = (long) (Math.max(10.0, config.getDouble("tests.knockback.cooldownSeconds", 300.0))
                * 1000.0);
    }

    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public void disable() {
        if (task != null) {
            task.cancel();
        }
        for (ActiveTest test : new ArrayList<>(running.values())) {
            test.abort("spegnimento");
        }
        running.clear();
    }

    /**
     * Launches a test.
     *
     * @param staff who requests it (null = console or automatic)
     * @return null if started, otherwise the reason why it does not start.
     */
    public String start(String type, Player target, UUID staff, boolean automatic) {
        if (running.containsKey(target.getUniqueId())) {
            return dev.prisma.ac.gui.Lang.t("c'e' gia' una prova in corso su ", "a test is already running on ") + target.getName();
        }
        PlayerData data = plugin.getDataManager().get(target.getUniqueId());
        if (data == null) {
            return target.getName() + dev.prisma.ac.gui.Lang.t(" non e' ancora tracciato dall'anticheat", " is not tracked by the anticheat yet");
        }
        ActiveTest test;
        switch (type.toLowerCase(java.util.Locale.ROOT)) {
            case "autototem":
            case "totem":
                test = new TotemTest(plugin, target, data, staff, automatic);
                break;
            case "knockback":
            case "kb":
            case "velocity": {
                KnockbackTest kb = new KnockbackTest(plugin, target, data, staff, automatic, knockbackStrength);
                String error = kb.launch();
                if (error != null) {
                    return dev.prisma.ac.gui.Lang.t("prova knockback impossibile ora: ", "knockback test not possible now: ") + target.getName() + " " + error;
                }
                test = kb;
                break;
            }
            case "lure":
            case "esca":
            case "aimbot":
            case "assist": {
                LureTest lure = new LureTest(plugin, target, data, staff, automatic);
                String error = launch(lure, lure::launch);
                if (error != null) {
                    return dev.prisma.ac.gui.Lang.t("prova esca impossibile ora: ", "lure test not possible now: ") + target.getName() + " " + error;
                }
                test = lure;
                break;
            }
            case "bot":
            case "aurabot":
            case "killaura":
            case "aura": {
                BotTest bot = new BotTest(plugin, target, data, staff, automatic);
                String error = launch(bot, bot::launch);
                if (error != null) {
                    return dev.prisma.ac.gui.Lang.t("prova bot impossibile ora: ", "bot test not possible now: ") + target.getName() + " " + error;
                }
                test = bot;
                break;
            }
            default:
                return dev.prisma.ac.gui.Lang.t("prova sconosciuta: ", "unknown test: ") + type + dev.prisma.ac.gui.Lang.t(" (disponibili: ", " (available: ") + String.join(", ", TYPES) + ")";
        }
        running.put(target.getUniqueId(), test);
        if (!automatic) {
            dev.prisma.ac.staff.Audit.log(staff, dev.prisma.ac.log.StaffAudit.TEST, target.getName(),
                    type.toLowerCase(java.util.Locale.ROOT));
        }
        return null;
    }

    /**
     * Starts a test; if its start throws, whatever it already sent or registered is taken back (a bot left registered
     * would block every later bot and lure test on that player until a restart).
     */
    private static String launch(ActiveTest test, java.util.function.Supplier<String> start) {
        try {
            return start.get();
        } catch (RuntimeException error) {
            try {
                test.abort("errore");
            } catch (RuntimeException ignored) {
                // nothing more to take back
            }
            return dev.prisma.ac.gui.Lang.t("errore all'avvio: ", "error at start: ") + error;
        }
    }

    public boolean isRunning(UUID uuid) {
        return running.containsKey(uuid);
    }

    /** 0.12 (/bot stop): stops the test in progress. @return the name of the test, null if there was none. */
    public String stop(UUID uuid) {
        ActiveTest test = running.remove(uuid);
        if (test == null) {
            return null;
        }
        test.abort(dev.prisma.ac.gui.Lang.t("fermata dallo staff", "stopped by staff"));
        return test.name();
    }

    /** 0.12 (/bot list): who has a bot on them right now. */
    public List<String> botTargets() {
        List<String> names = new ArrayList<>();
        for (ActiveTest test : running.values()) {
            if (test instanceof BotTest) {
                names.add(test.target.getName());
            }
        }
        return names;
    }

    public boolean isKnockbackAuto() {
        return knockbackAuto;
    }

    public double getKnockbackStrength() {
        return knockbackStrength;
    }

    /** From the main thread, on every violation: the automatic tests. */
    public void onViolation(PlayerData data, Check check) {
        botOnViolation(data, check);
        if (!knockbackAuto || !check.getName().equals("velocity")) {
            return;
        }
        Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
        if (player == null || running.containsKey(player.getUniqueId())) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        Long last = lastAutoKnockback.get(player.getUniqueId());
        if (last != null && now - last < knockbackCooldownMs) {
            return;
        }
        lastAutoKnockback.put(player.getUniqueId(), now);
        // A moment later: the hit that caused the flag is still in flight.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) {
                String error = start("knockback", player, null, true);
                if (error != null) {
                    plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[prova automatica] ", "[automatic test] ") + error);
                }
            }
        }, 30L);
    }

    /**
     * 0.12: the automatic bot. Only if they are fighting right now (a disabled aura
     * hits nothing) and no more than once every cooldownSeconds.
     */
    private void botOnViolation(PlayerData data, Check check) {
        if (!check.getCategory().equals("Aim") && !BOT_TRIGGERS.contains(check.getName())) {
            return;
        }
        dev.prisma.ac.Settings settings = plugin.getSettings();
        if (!settings.isCheckEnabled("aurabot") || settings.getCheckValue("aurabot", "challenge", 1.0) < 0.5
                || !data.isInCombat(3000L)) {
            return;
        }
        Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
        if (player == null || running.containsKey(player.getUniqueId())) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        long cooldown = (long) (Math.max(10.0, settings.getCheckValue("aurabot", "cooldownSeconds", 120.0)) * 1000.0);
        Long last = lastAutoBot.get(player.getUniqueId());
        if (last != null && now - last < cooldown) {
            return;
        }
        lastAutoBot.put(player.getUniqueId(), now);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) {
                String error = start("bot", player, null, true);
                if (error != null) {
                    plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[prova automatica] ", "[automatic test] ") + error);
                }
            }
        }, 10L);
    }

    /**
     * The automatic lure test: once a second, everyone who is fighting (a hit in the last 2 s) and has had no lure test
     * for everySeconds gets one. Silent when it cannot start (creative, a wall in front, another test running).
     */
    private void autoLure() {
        dev.prisma.ac.Settings settings = plugin.getSettings();
        if (!settings.isCheckEnabled("lure") || settings.getCheckValue("lure", "auto", 1.0) < 0.5) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        long every = (long) (Math.max(10.0, settings.getCheckValue("lure", "everySeconds", 30.0)) * 1000.0);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (running.containsKey(player.getUniqueId()) || player.hasPermission("prisma.bypass")) {
                continue;
            }
            PlayerData data = plugin.getDataManager().get(player.getUniqueId());
            if (data == null || !data.isInCombat(2000L)) {
                continue;
            }
            Long last = lastAutoLure.get(player.getUniqueId());
            if (last != null && now - last < every) {
                continue;
            }
            lastAutoLure.put(player.getUniqueId(), now);
            start("lure", player, null, true);
        }
    }

    private void tick() {
        if (++scanTicks >= 20) {
            scanTicks = 0;
            autoLure();
        }
        if (running.isEmpty()) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        Iterator<Map.Entry<UUID, ActiveTest>> iterator = running.entrySet().iterator();
        while (iterator.hasNext()) {
            ActiveTest test = iterator.next().getValue();
            boolean done;
            try {
                done = !test.target.isOnline() || test.tick(now);
            } catch (RuntimeException error) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Prova ", "Test ") + test.name() + dev.prisma.ac.gui.Lang.t(" interrotta: ", " interrupted: ") + error);
                test.abort("errore");
                done = true;
            }
            if (done) {
                iterator.remove();
            }
        }
    }

    /**
     * Autototem: never die because of the test. Before a lethal hit
     * is applied (HIGHEST, after the other plugins that can change the
     * damage) the totem goes back into the hand and Minecraft pops it by itself.
     * A margin of 2 hearts of health: better to give it back one hit early.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLethalDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getEntity();
        ActiveTest test = running.get(player.getUniqueId());
        if (test == null || player.getHealth() - event.getFinalDamage() > 4.0) {
            return;
        }
        if (test.onLethalDamage()) {
            running.remove(player.getUniqueId());
            test.report(dev.prisma.ac.gui.Lang.t("&7Prova ", "&7Test ") + test.name() + dev.prisma.ac.gui.Lang.t(" su &f", " on &f") + player.getName()
                    + dev.prisma.ac.gui.Lang.t(" &7interrotta: stava per prendere un colpo mortale, il totem e' tornato in mano.", " &7interrupted: they were about to take a lethal hit, the totem is back in their hand."));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player) {
            ActiveTest test = running.get(event.getEntity().getUniqueId());
            if (test != null) {
                test.disturbed = true;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        ActiveTest test = running.remove(event.getPlayer().getUniqueId());
        if (test != null) {
            test.abort("uscito");
            test.report(dev.prisma.ac.gui.Lang.t("&7Prova ", "&7Test ") + test.name() + dev.prisma.ac.gui.Lang.t(" su &f", " on &f") + event.getPlayer().getName()
                    + dev.prisma.ac.gui.Lang.t(" &7interrotta: e' uscito dal server.", " &7interrupted: they left the server."));
        }
        lastAutoKnockback.remove(event.getPlayer().getUniqueId());
        lastAutoBot.remove(event.getPlayer().getUniqueId());
        lastAutoLure.remove(event.getPlayer().getUniqueId());
        BotGuardListener.forget(event.getPlayer().getUniqueId());
    }
}
