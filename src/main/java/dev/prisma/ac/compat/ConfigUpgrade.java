package dev.prisma.ac.compat;

import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The config.yml keys and values of older builds under their English names (config version 63), and the
 * pass that adds the jar's new keys to a server's config.yml.
 *
 * <p>The readers still take the old values (see {@link #stepReasonId}, {@code Theme.isDark},
 * {@code ClientChannelService.Mode.parse}, {@code SignProbe.Key.parse}): a part pasted by hand keeps working.
 */
public final class ConfigUpgrade {

    public static final String LADDER = "punish.ladder";
    /** The MX network's rule: flags with {@code needed} windows above the threshold among the last {@code history}. */
    public static final String RNN_HISTORY = "checks.rnn.history";
    public static final String RNN_NEEDED = "checks.rnn.needed";
    /** The key of a ladder step's reason (an id of punishments.yml). */
    public static final String STEP_REASON = "reasonId";
    /** The same key in older builds. */
    public static final String OLD_STEP_REASON = "motivo";
    /** The ids of the default ladder steps in older builds: old, new. */
    private static final String[][] LADDER_IDS = {{"avviso", "warning"}, {"espulsione", "kick"},
            {"ban-temporaneo", "tempban"}};
    private static final String[][] THEMES = {{"scuro", "dark"}, {"classico", "classic"}};
    private static final String[][] BRAND_MODES = {{"osserva", "observe"}, {"avvisa", "alert"}, {"spento", "off"}};
    private static final String MODCHECK_KEYS = "checks.modcheck.keys";
    private static final String OLD_NOTICE = "avviso:";
    private static final String NOTICE = "notice:";

    private ConfigUpgrade() {
    }

    /**
     * To version 63: the default ladder ids (avviso, espulsione, ban-temporaneo -> warning, kick, tempban, kept
     * when the new id is taken), a step's {@code motivo} -> {@code reasonId}, {@code gui.theme} scuro/classico ->
     * dark/classic, {@code client-brand.mode} osserva/avvisa/spento -> observe/alert/off, and the modcheck keys'
     * {@code avviso:} -> {@code notice:}. The admin's values stay as they are.
     *
     * @return how many keys or values changed
     */
    public static int to63(ConfigurationSection config) {
        int changed = ladder(config);
        changed += value(config, "gui.theme", THEMES);
        changed += value(config, "client-brand.mode", BRAND_MODES);
        List<?> keys = config.getList(MODCHECK_KEYS);
        if (keys != null) {
            List<Object> fresh = new ArrayList<>(keys.size());
            int notices = 0;
            for (Object entry : keys) {
                String renamed = entry instanceof String line ? noticeKey(line) : null;
                if (renamed != null) {
                    notices++;
                }
                fresh.add(renamed != null ? renamed : entry);
            }
            if (notices > 0) {
                config.set(MODCHECK_KEYS, fresh);
                changed += notices;
            }
        }
        return changed;
    }

    /**
     * To version 64: the MX network ({@code rnn}) flags with three windows in a row above the threshold, not two.
     * Both keys change together, and only when they are still 0.12.2's factory 2 and 2: an admin's own rule stays.
     *
     * @return how many keys changed
     */
    public static int to64(ConfigurationSection config, ConfigurationSection defaults) {
        if (!config.isSet(RNN_HISTORY) || !config.isSet(RNN_NEEDED) || !defaults.isSet(RNN_HISTORY)
                || !defaults.isSet(RNN_NEEDED)) {
            return 0;
        }
        if (Math.abs(config.getDouble(RNN_HISTORY) - 2.0) > 1.0e-9 || Math.abs(config.getDouble(RNN_NEEDED) - 2.0) > 1.0e-9) {
            return 0;
        }
        config.set(RNN_HISTORY, defaults.get(RNN_HISTORY));
        config.set(RNN_NEEDED, defaults.get(RNN_NEEDED));
        return 2;
    }

    /**
     * Adds the keys of the jar's config.yml that the server's does not have. The ladder steps only when the server
     * has no ladder: the admin's steps are the whole ladder, and the jar's would come back next to them.
     *
     * @return how many keys were added
     */
    public static int addMissing(ConfigurationSection config, ConfigurationSection defaults) {
        // get with an explicit default reads the server's own file, not the jar's defaults behind getConfig()
        boolean ownLadder = config.get(LADDER, null) instanceof ConfigurationSection;
        int added = 0;
        for (String key : defaults.getKeys(true)) {
            if (defaults.isConfigurationSection(key) || config.isSet(key)
                    || (ownLadder && key.startsWith(LADDER + "."))) {
                continue;
            }
            config.set(key, defaults.get(key));
            added++;
        }
        return added;
    }

    /** A ladder step's reason id: {@code reasonId}, or the {@code motivo} of older builds; "" when none. */
    public static String stepReasonId(ConfigurationSection step) {
        if (step == null) {
            return "";
        }
        String id = step.getString(STEP_REASON, null);
        return id != null ? id : step.getString(OLD_STEP_REASON, "");
    }

    /** "Name=avviso:key" -> "Name=notice:key"; null when the line has no old prefix. */
    static String noticeKey(String line) {
        int eq = line.indexOf('=');
        int start = eq + 1;
        while (start < line.length() && line.charAt(start) == ' ') {
            start++;
        }
        if (eq <= 0 || !line.regionMatches(true, start, OLD_NOTICE, 0, OLD_NOTICE.length())) {
            return null;
        }
        return line.substring(0, start) + NOTICE + line.substring(start + OLD_NOTICE.length());
    }

    private static int ladder(ConfigurationSection config) {
        // The server's own ladder only: getConfigurationSection would create an empty one when the ladder is just
        // in the jar's defaults, and that empty ladder would be saved.
        ConfigurationSection ladder = config.get(LADDER, null) instanceof ConfigurationSection own ? own : null;
        if (ladder == null) {
            return 0;
        }
        List<String> ids = new ArrayList<>(ladder.getKeys(false));
        Map<String, Object> steps = new LinkedHashMap<>();
        int changed = 0;
        for (String id : ids) {
            Object value = ladder.get(id);
            String target = id;
            for (String[] pair : LADDER_IDS) {
                if (pair[0].equals(id) && !ids.contains(pair[1])) {
                    target = pair[1];
                    changed++;
                }
            }
            if (value instanceof ConfigurationSection step) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (String key : step.getKeys(false)) {
                    Object v = step.get(key);
                    if (key.equals(OLD_STEP_REASON) && step.get(STEP_REASON, null) == null) {
                        copy.put(STEP_REASON, v);
                        changed++;
                    } else {
                        copy.put(key, v instanceof ConfigurationSection inner ? toMap(inner) : v);
                    }
                }
                value = copy;
            }
            steps.put(target, value);
        }
        if (changed > 0) {
            config.set(LADDER, null);
            config.createSection(LADDER, steps);
        }
        return changed;
    }

    private static Map<String, Object> toMap(ConfigurationSection section) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : section.getKeys(false)) {
            Object v = section.get(key);
            out.put(key, v instanceof ConfigurationSection inner ? toMap(inner) : v);
        }
        return out;
    }

    private static int value(ConfigurationSection config, String path, String[][] pairs) {
        String current = config.isString(path) ? config.getString(path) : null;
        if (current == null) {
            return 0;
        }
        String text = current.trim().toLowerCase(Locale.ROOT);
        for (String[] pair : pairs) {
            if (pair[0].equals(text)) {
                config.set(path, pair[1]);
                return 1;
            }
        }
        return 0;
    }
}
