package dev.prisma.ac.sus;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The SUS LIST: who is most likely to be cheating, right now.
 *
 * <h3>Why VL is not enough</h3>
 * Total VL goes down slowly and rewards those who have been playing for hours: a clean
 * player with three hours of noise can have more VL than a cheater who joined five
 * minutes ago. Staff need the opposite: <b>who is flagging NOW, and how
 * serious the flags are</b>. That is why the score is separate:
 * <ul>
 *   <li><b>check weight</b>: the vlWeight from the config (killaura 4, reach 3,
 *       aim 1-2...), times 1.5 if the check is punishable (the deterministic ones);</li>
 *   <li><b>variety</b>: flags in several different categories (aim + movement +
 *       combat) in the last 5 minutes multiply the score, up to
 *       x2. A miscalibrated check makes noise on its own; a client full of modules
 *       lights up checks that have nothing to do with one another;</li>
 *   <li><b>decay</b>: the score halves every {@code halfLifeMinutes}
 *       (10 by default). Whoever has stopped sinks to the bottom of the list on their own.</li>
 * </ul>
 *
 * Whoever exceeds {@code notifyScore} is reported to staff members with alerts
 * on, with clickable [TP] and [INFO] buttons in chat.
 *
 * THREADING: flags arrive from the Netty thread and from the main thread, the GUI reads
 * from the main thread. Everything is synchronized on the instance: there are only a few
 * flags per second, the cost is zero.
 */
public final class SuspicionService {

    /** A recent flag, for the GUI. */
    public static final class Flag {
        public final long at;
        public final String check;
        public final String category;
        public final String info;

        Flag(long at, String check, String category, String info) {
            this.at = at;
            this.check = check;
            this.category = category;
            this.info = info;
        }
    }

    /** Snapshot of a suspect, safe to pass to the GUI. */
    public static final class Suspect {
        public final UUID uuid;
        public final String name;
        public final double score;
        public final long lastFlagAt;
        public final List<Flag> recent;
        public final Map<String, Integer> counts;
        public final long offlineSince;

        Suspect(UUID uuid, String name, double score, long lastFlagAt, List<Flag> recent,
                Map<String, Integer> counts, long offlineSince) {
            this.uuid = uuid;
            this.name = name;
            this.score = score;
            this.lastFlagAt = lastFlagAt;
            this.recent = recent;
            this.counts = counts;
            this.offlineSince = offlineSince;
        }

        public boolean isOnline() {
            return offlineSince == 0L;
        }
    }

    private static final class Entry {
        final UUID uuid;
        String name;
        double score;
        long updatedAt;
        long lastFlagAt;
        long notifiedAt;
        long offlineSince;
        final Deque<Flag> recent = new ArrayDeque<>();
        /** Flags per check in the last 10 minutes (for the "check recenti" (recent checks) list). */
        final Deque<Flag> window = new ArrayDeque<>();

        Entry(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    private static final dev.prisma.ac.Settings FACTORY = new dev.prisma.ac.Settings();

    private final PrismaPlugin plugin;
    private final Map<UUID, Entry> entries = new HashMap<>();

    private volatile double halfLifeMillis = 10 * 60_000.0;
    private volatile double minScore = 4.0;
    private volatile double mediumScore = 12.0;
    private volatile double highScore = 25.0;
    private volatile double notifyScore = 25.0;
    private volatile long notifyCooldown = 5 * 60_000L;
    private volatile long keepOffline = 15 * 60_000L;
    private volatile double punishableBonus = 1.5;
    private volatile Map<String, Double> multipliers = new HashMap<>();

    public SuspicionService(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        this.halfLifeMillis = Math.max(0.5, config.getDouble("sus.halfLifeMinutes", 10.0)) * 60_000.0;
        this.minScore = config.getDouble("sus.minScore", 4.0);
        this.mediumScore = config.getDouble("sus.mediumScore", 12.0);
        this.highScore = config.getDouble("sus.highScore", 25.0);
        this.notifyScore = config.getDouble("sus.notifyScore", 25.0);
        this.notifyCooldown = (long) (config.getDouble("sus.notifyCooldownMinutes", 5.0) * 60_000L);
        this.keepOffline = (long) (config.getDouble("sus.keepOfflineMinutes", 15.0) * 60_000L);
        this.punishableBonus = config.getDouble("sus.punishableBonus", 1.5);
        Map<String, Double> fresh = new HashMap<>();
        ConfigurationSection section = config.getConfigurationSection("sus.multipliers");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                fresh.put(key, section.getDouble(key, 1.0));
            }
        }
        this.multipliers = fresh;
    }

    // =====================================================================
    //  input: every violation of every check
    // =====================================================================

    /** From any thread. */
    public void onViolation(PlayerData data, Check check, String info) {
        if (plugin != null && plugin.getVanish() != null && plugin.getVanish().isVanished(data.getUuid())) {
            // Staff in vanish: flies, teleports, passes through things. Not a suspect.
            return;
        }
        // Without a plugin (bench) the default values are used.
        dev.prisma.ac.Settings settings = plugin != null ? plugin.getSettings() : FACTORY;
        double weight = settings.getCheckValue(check.getName(), "vlWeight", 1.0);
        if (settings.getCheckValue(check.getName(), "punishable", 0.0) >= 0.5) {
            weight *= punishableBonus;
        }
        Double multiplier = multipliers.get(check.getName());
        if (multiplier != null) {
            weight *= multiplier;
        }
        if (weight <= 0.0) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        boolean crossed;
        double score;
        String name;
        synchronized (this) {
            Entry entry = entries.computeIfAbsent(data.getUuid(), k -> new Entry(k, data.getName()));
            entry.name = data.getName();
            double before = decayed(entry, now);
            Flag flag = new Flag(now, check.getName(), check.getCategory(), info == null ? "" : info);
            entry.window.addLast(flag);
            trim(entry, now);
            entry.recent.addFirst(flag);
            while (entry.recent.size() > 8) {
                entry.recent.removeLast();
            }
            entry.score = before + weight * diversity(entry, now);
            entry.updatedAt = now;
            entry.lastFlagAt = now;
            score = entry.score;
            name = entry.name;
            crossed = before < notifyScore && score >= notifyScore && now - entry.notifiedAt > notifyCooldown;
            if (crossed) {
                entry.notifiedAt = now;
            }
        }
        if (crossed && plugin != null && plugin.isEnabled()) {
            final double shown = score;
            final String who = name;
            Bukkit.getScheduler().runTask(plugin, () -> notifyStaff(who, shown));
        }
    }

    /**
     * Variety multiplier: 1 with a single category, +0.3 for each
     * additional category in the last 5 minutes, at most 2.
     */
    private double diversity(Entry entry, long now) {
        Set<String> categories = new HashSet<>();
        for (Flag flag : entry.window) {
            if (now - flag.at <= 5 * 60_000L) {
                categories.add(flag.category);
            }
        }
        return Math.min(2.0, 1.0 + 0.3 * Math.max(0, categories.size() - 1));
    }

    private void trim(Entry entry, long now) {
        while (!entry.window.isEmpty() && now - entry.window.peekFirst().at > 10 * 60_000L) {
            entry.window.removeFirst();
        }
        while (entry.window.size() > 200) {
            entry.window.removeFirst();
        }
    }

    private double decayed(Entry entry, long now) {
        if (entry.updatedAt == 0L) {
            return 0.0;
        }
        double elapsed = Math.max(0L, now - entry.updatedAt);
        return entry.score * Math.pow(0.5, elapsed / halfLifeMillis);
    }

    // =====================================================================
    //  output: GUI, chat
    // =====================================================================

    /** The suspects above the threshold: online ones first, then by score. */
    public synchronized List<Suspect> snapshot() {
        long now = dev.prisma.ac.util.Clock.millis();
        List<Suspect> out = new ArrayList<>();
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry entry = it.next();
            double score = decayed(entry, now);
            boolean gone = entry.offlineSince != 0L && now - entry.offlineSince > keepOffline;
            if (gone || score < 0.25) {
                it.remove();
                continue;
            }
            if (score < minScore) {
                continue;
            }
            trim(entry, now);
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (Flag flag : entry.window) {
                counts.merge(flag.check, 1, Integer::sum);
            }
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
            sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            Map<String, Integer> ordered = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> e : sorted) {
                ordered.put(e.getKey(), e.getValue());
            }
            out.add(new Suspect(entry.uuid, entry.name, score, entry.lastFlagAt,
                    new ArrayList<>(entry.recent), ordered, entry.offlineSince));
        }
        out.sort(Comparator.comparing((Suspect s) -> !s.isOnline())
                .thenComparing(s -> -s.score));
        return out;
    }

    /**
     * Periodic cleanup (main thread, every minute): without it, anyone who flagged once
     * would stay in memory until someone opens the list.
     */
    public synchronized void prune() {
        long now = dev.prisma.ac.util.Clock.millis();
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry entry = it.next();
            boolean gone = entry.offlineSince != 0L && now - entry.offlineSince > keepOffline;
            if (gone || decayed(entry, now) < 0.25) {
                it.remove();
            } else {
                trim(entry, now);
            }
        }
    }

    /** Current score (0 if not on the list). */
    public synchronized double scoreOf(UUID uuid) {
        Entry entry = entries.get(uuid);
        return entry == null ? 0.0 : decayed(entry, dev.prisma.ac.util.Clock.millis());
    }

    public synchronized Suspect find(UUID uuid) {
        for (Suspect suspect : snapshot()) {
            if (suspect.uuid.equals(uuid)) {
                return suspect;
            }
        }
        return null;
    }

    public synchronized void onQuit(UUID uuid) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.offlineSince = dev.prisma.ac.util.Clock.millis();
        }
    }

    public synchronized void onJoin(UUID uuid) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.offlineSince = 0L;
        }
    }

    public synchronized boolean clear(UUID uuid) {
        return entries.remove(uuid) != null;
    }

    public synchronized int clearAll() {
        int size = entries.size();
        entries.clear();
        return size;
    }

    public String level(double score) {
        if (score >= highScore) {
            return dev.prisma.ac.gui.Lang.t("alto", "high");
        }
        if (score >= mediumScore) {
            return dev.prisma.ac.gui.Lang.t("medio", "medium");
        }
        return dev.prisma.ac.gui.Lang.t("basso", "low");
    }

    public String color(double score) {
        if (score >= highScore) {
            return "&c";
        }
        if (score >= mediumScore) {
            return "&6";
        }
        return "&e";
    }

    public double getMinScore() {
        return minScore;
    }

    public double getHalfLifeMinutes() {
        return halfLifeMillis / 60_000.0;
    }

    /** "[Sus] Nome sale a 27.3 (alto)  [TP] [INFO]" to those who have alerts on. */
    private void notifyStaff(String name, double score) {
        String head = ChatColor.translateAlternateColorCodes('&', "&8[&cSus&8] &f" + name
                + dev.prisma.ac.gui.Lang.t(" &7e' salito a ", " &7has risen to ") + color(score) + round(score) + " &8(" + level(score) + ") ");
        for (UUID uuid : plugin.getAlertViewers()) {
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer == null || !viewer.hasPermission("prisma.sus")) {
                continue;
            }
            viewer.spigot().sendMessage(line(head, name));
        }
        plugin.getLogger().info("[sus] " + name + dev.prisma.ac.gui.Lang.t(" sospetto ", " suspicion ") + round(score));
    }

    /** A chat line with the clickable buttons. */
    public BaseComponent[] line(String text, String name) {
        TextComponent base = new TextComponent(TextComponent.fromLegacyText(text));
        TextComponent tp = legacy("&a[TP]");
        tp.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/sus tp " + name));
        tp.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new Text(ChatColor.translateAlternateColorCodes('&', dev.prisma.ac.gui.Lang.t("&7Teletrasportati da &f", "&7Teleport to &f") + name
                        + (plugin.getConfig().getBoolean("sus.vanishOnTeleport", true) ? " &7(in vanish)" : "")))));
        TextComponent space = new TextComponent(" ");
        TextComponent info = legacy("&b[INFO]");
        info.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/sus info " + name));
        info.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new Text(ChatColor.translateAlternateColorCodes('&', dev.prisma.ac.gui.Lang.t("&7Flag recenti e stato di &f", "&7Recent flags and status of &f") + name))));
        return new BaseComponent[]{base, tp, space, info};
    }

    /** Text with & codes already converted into components (Spigot-compatible). */
    public static TextComponent legacy(String text) {
        return new TextComponent(TextComponent.fromLegacyText(ChatColor.translateAlternateColorCodes('&', text)));
    }

    public static String round(double value) {
        return String.valueOf(Math.round(value * 10.0) / 10.0);
    }

    public static String ago(long at) {
        long seconds = Math.max(0L, (dev.prisma.ac.util.Clock.millis() - at) / 1000L);
        if (seconds < 60) {
            return seconds + dev.prisma.ac.gui.Lang.t("s fa", "s ago");
        }
        if (seconds < 3600) {
            return (seconds / 60) + dev.prisma.ac.gui.Lang.t(" min fa", " min ago");
        }
        return (seconds / 3600) + dev.prisma.ac.gui.Lang.t(" h fa", " h ago");
    }
}
