package dev.prisma.ac.gui;

import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.YamlConfigView;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: the menu language ({@code gui.language: it | en}) and the explanations of checks and parameters.
 *
 * The explanations live in the jar, {@code lang/it.yml} and {@code lang/en.yml}: for each check what it catches and
 * how, for each parameter what it does and what changes when raising or lowering it (for toggles: on and off).
 * They are written by reading each check's code, not the key name: the same {@code decay} in one check
 * is subtracted on every clean tick (higher = forgets sooner) and in another it is a multiplier (higher =
 * forgets later).
 *
 * The fixed texts of the menu (buttons, hints) are written in the code with {@link #t(String, String)}.
 * If a parameter has no explanation (a key added by hand to config.yml), in Italian the config.yml comment
 * is used, as before.
 */
public final class Lang {

    /** What a parameter does, and what changes when raising it (on) and lowering it (off). */
    public record Param(String what, String up, String down) {
    }

    private static final Map<String, YamlConfigView> FILES = new ConcurrentHashMap<>();

    private Lang() {
    }

    /**
     * {@code it} or {@code en}. 0.12.1: English by default (previously Italian); without the key in config.yml
     * English, with "it" Italian. Without the plugin (in the benches) Italian, as before.
     */
    public static String code() {
        Platform plugin = Platform.get();
        if (plugin == null) {
            // benches: Italian unless -Dprisma.lang=en (to run them once in English and catch broken comparisons)
            return "en".equals(System.getProperty("prisma.lang")) ? "en" : "it";
        }
        // 0.12.1: messages, alerts and flag reasons go through t() too (also on the network thread, every flag and
        // debug line): the config is read at most once per second, not on every call
        long now = System.currentTimeMillis();
        String cached = cachedCode;
        if (cached != null && now - cachedAt < 1000L) {
            return cached;
        }
        String value = plugin.config().getString("gui.language", "en");
        String code = value != null && value.trim().toLowerCase(java.util.Locale.ROOT).startsWith("it") ? "it" : "en";
        cachedCode = code;
        cachedAt = now;
        return code;
    }

    private static volatile String cachedCode;
    private static volatile long cachedAt;

    public static boolean english() {
        return "en".equals(code());
    }

    /** The text in the menu language. */
    public static String t(String italian, String english) {
        return english() ? english : italian;
    }

    /** The explanations file of a language (empty if missing). */
    public static YamlConfigView file(String code) {
        return FILES.computeIfAbsent(code, c -> {
            YamlConfigView yaml = YamlConfigView.empty();
            try (InputStream in = Lang.class.getClassLoader().getResourceAsStream("lang/" + c + ".yml")) {
                if (in != null) {
                    yaml = YamlConfigView.load(new InputStreamReader(in, StandardCharsets.UTF_8));
                }
            } catch (Exception broken) {
                Platform plugin = Platform.get();
                if (plugin != null) {
                    plugin.logger().warning("GUI: lang/" + c + dev.prisma.ac.gui.Lang.t(".yml illeggibile: ", ".yml unreadable: ") + broken);
                }
            }
            return yaml;
        });
    }

    /** What a check catches and how (lines to be wrapped), or empty. */
    public static List<String> checkWhat(String check) {
        return checkWhat(code(), check);
    }

    public static List<String> checkWhat(String code, String check) {
        YamlConfigView yaml = file(code);
        String path = "checks." + check + ".what";
        if (yaml.isList(path)) {
            return new ArrayList<>(yaml.getStringList(path));
        }
        String single = yaml.getString(path);
        return single == null || single.isBlank() ? Collections.emptyList() : List.of(single);
    }

    /** The parameter {@code key} of the check, or null. */
    public static Param param(String check, String key) {
        return param(code(), check, key);
    }

    public static Param param(String code, String check, String key) {
        ConfigView section = file(code).section("checks." + check + ".params." + key);
        if (section == null) {
            return null;
        }
        String what = section.getString("what", "");
        String up = section.getString("up", "");
        String down = section.getString("down", "");
        if (what.isBlank() && up.isBlank() && down.isBlank()) {
            return null;
        }
        return new Param(what, up, down);
    }

    /**
     * The lines of a parameter's explanation, already colored: what it does, then what changes when raising and
     * lowering it (or on and off for toggles).
     */
    public static List<String> paramLines(Param param, boolean toggle) {
        List<String> lines = new ArrayList<>();
        if (!param.what().isBlank()) {
            lines.add("&7" + param.what());
        }
        if (!param.up().isBlank()) {
            lines.add(toggle ? "&a\u25CF &f" + t("Acceso", "On") + "&7: " + param.up()
                    : "&a\u25B2 &f" + t("Alzando", "Higher") + "&7: " + param.up());
        }
        if (!param.down().isBlank()) {
            lines.add(toggle ? "&c\u25CF &f" + t("Spento", "Off") + "&7: " + param.down()
                    : "&c\u25BC &f" + t("Abbassando", "Lower") + "&7: " + param.down());
        }
        return lines;
    }

    /** After editing the files by hand (not needed: they are in the jar). */
    public static void clearCache() {
        FILES.clear();
    }
}
