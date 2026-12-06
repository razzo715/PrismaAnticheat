package dev.prisma.ac;

import dev.prisma.ac.platform.ConfigView;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Snapshot of the config.
 *
 * Checks run on Netty threads and Bukkit's FileConfiguration is not
 * designed for concurrent reads during a reload. So on reload we
 * build new maps and swap the (volatile) reference in one go:
 * whoever is reading sees the old one or the new one, never something in between.
 *
 * <h3>Sensitivity (GUI)</h3>
 * Each check has a sensitivity level from 1 to 5, and there is a global one
 * ({@code sensitivity} at the top of the config). The level does not touch the
 * checks' code: it multiplies the "how much evidence is needed" thresholds
 * (maxBuffer and its variants) at read time. Not maxAdvantage: advantage checks
 * use both maxAdvantage and maxBuffer, and scaling both would give the
 * square (level 5 = x0.25 instead of x0.5).
 * <pre>
 *   1 very low     x2.0   twice as much evidence is needed before an alert
 *   2 low          x1.5
 *   3 normal       x1.0   the values written in the config, unchanged
 *   4 high         x0.75
 *   5 very high    x0.5   half the evidence is enough
 * </pre>
 * Global and per-check levels multiply together. Without the plugin (bench) the
 * level is always 3: checks see exactly their factory values.
 */
public final class Settings {

    /** Threshold multiplier per level (index = level). */
    private static final double[] LEVEL_FACTOR = {1.0, 2.0, 1.5, 1.0, 0.75, 0.5};

    /**
     * Silent mode: the keys that act on the player (cancelling hits,
     * sending them back, cancelling a click, moving their totem)
     * are 0. Checks only watch, count and flag.
     */
    private static final Set<String> SILENT_KEYS = Set.of("hitCancelMs", "setback", "cancel", "challenge", "damage");

    /** Cache: is the key an "evidence" threshold to be scaled with sensitivity? */
    private static final Map<String, Boolean> SCALED = new ConcurrentHashMap<>();

    private volatile Snapshot snapshot = new Snapshot();

    private static final class Snapshot {
        final Map<String, Map<String, Double>> values = new HashMap<>();
        /** Names turned off by hand with enabled: false. */
        final Set<String> disabled = new HashSet<>();
        /** Names that actually have a section in the file. */
        final Set<String> known = new HashSet<>();
        /** Final multiplier (global x check) for checks with their own level. */
        final Map<String, Double> factors = new HashMap<>();
        double globalFactor = 1.0;
        String alertFormat = dev.prisma.ac.gui.Lang.t("&8[&bPrisma&8] &f%player% &7ha fallito &f%check% &8(&7%info%&8) &8[&c%vl%&8]", "&8[&bPrisma&8] &f%player% &7failed &f%check% &8(&7%info%&8) &8[&c%vl%&8]");
        String alertClick = "/pban %player%"; // 0.12.1: /ban may belong to another plugin
        boolean silent;
        String punishCommand = "kick %player% Cheating";
        double vlLimit = 20.0;
        boolean punishEnabled = false;
        boolean alertsByDefault = true;
        boolean suggestPunishments = true;

        double factor(String check) {
            Double own = factors.get(check);
            return own == null ? globalFactor : own;
        }
    }

    /** Reads config.yml (any platform). The platform loads its own sections (Floodgate on Bukkit) itself. */
    public void load(ConfigView config) {
        Snapshot fresh = new Snapshot();

        fresh.alertFormat = config.getString("alert-format", fresh.alertFormat);
        fresh.alertClick = config.getString("alert-click", fresh.alertClick);
        fresh.silent = config.getBoolean("silent", false);
        // 0.12.1: the corrections after a flag (mitigation section)
        dev.prisma.ac.mitigation.Mitigation.load(config);
        fresh.punishCommand = config.getString("punish.command", fresh.punishCommand);
        fresh.punishEnabled = config.getBoolean("punish.enabled", false);
        fresh.suggestPunishments = config.getBoolean("punish.suggest", true);
        fresh.vlLimit = config.getDouble("punish.vl-limit", 20.0);
        fresh.alertsByDefault = config.getBoolean("alerts-by-default", true);
        fresh.globalFactor = levelFactor(config.getInt("sensitivity", 3));

        ConfigView checks = config.section("checks");
        if (checks != null) {
            for (String name : checks.keys()) {
                ConfigView section = checks.section(name);
                if (section == null) {
                    continue;
                }
                fresh.known.add(name);
                if (!section.getBoolean("enabled", true)) {
                    fresh.disabled.add(name);
                }
                Map<String, Double> map = new HashMap<>();
                for (String key : section.keys()) {
                    if (section.isNumber(key)) {
                        map.put(key, section.getDouble(key, 0.0));
                    }
                }
                fresh.values.put(name, map);
                if (section.isSet("sensitivity")) {
                    fresh.factors.put(name, fresh.globalFactor * levelFactor(section.getInt("sensitivity", 3)));
                }
            }
        }

        this.snapshot = fresh;
    }

    /** Level 1..5 -> threshold multiplier. Out of range: normal. */
    public static double levelFactor(int level) {
        return level >= 1 && level <= 5 ? LEVEL_FACTOR[level] : 1.0;
    }

    /**
     * The keys that say "how much evidence is needed": maxBuffer and variants
     * (maxBufferNoSwing, challengeMaxBuffer, packetMaxBuffer...). They are the
     * only ones sensitivity touches: the others are physical measures
     * (tolerances, speeds, times) and scaling them would make no sense.
     */
    public static boolean isScaledKey(String key) {
        return SCALED.computeIfAbsent(key, k -> k.startsWith("maxBuffer") || k.endsWith("MaxBuffer"));
    }

    /**
     * A check is active unless it was turned off by hand.
     *
     * It used to be the opposite: active only if the file contained its section.
     * It looks like a nuance, but it was a trap. saveDefaultConfig() does not
     * overwrite an existing config.yml, so anyone who had installed an earlier
     * version of the plugin found every check added afterwards
     * SILENTLY TURNED OFF. No error, no warning: they simply did not
     * watch anything.
     *
     * Now the default is on, and the file is only used to change thresholds or to
     * turn something off on purpose. Missing sections are listed
     * at startup, so you know you are running with the factory values.
     */
    public boolean isCheckEnabled(String name) {
        return !snapshot.disabled.contains(name);
    }

    /** true if the configuration file actually contains this section. */
    public boolean hasSection(String name) {
        return snapshot.known.contains(name);
    }

    public double getCheckValue(String checkName, String key, double fallback) {
        Snapshot current = snapshot;
        if (current.silent && SILENT_KEYS.contains(key)) {
            return 0.0;
        }
        Map<String, Double> map = current.values.get(checkName);
        Double value = map == null ? null : map.get(key);
        double result = value == null ? fallback : value;
        if (isScaledKey(key)) {
            result *= current.factor(checkName);
        }
        return result;
    }

    /** Sensitivity multiplier in use for a check (global x its own). */
    public double getSensitivityFactor(String checkName) {
        return snapshot.factor(checkName);
    }

    /** Silent mode: no mitigations, no setbacks, only watching. */
    public boolean isSilent() {
        return snapshot.silent;
    }

    public String getAlertFormat() {
        return snapshot.alertFormat;
    }

    /** Command run when clicking an alert ("" = none). %player% = the suspect. */
    public String getAlertClick() {
        return snapshot.alertClick;
    }

    public String getPunishCommand() {
        return snapshot.punishCommand;
    }

    public double getVlLimit() {
        return snapshot.vlLimit;
    }

    public boolean isPunishEnabled() {
        return snapshot.punishEnabled;
    }

    /** With punishments on manual: notify staff when a ladder step is reached. */
    public boolean isSuggestPunishments() {
        return snapshot.suggestPunishments;
    }

    public boolean isAlertsByDefault() {
        return snapshot.alertsByDefault;
    }
}
