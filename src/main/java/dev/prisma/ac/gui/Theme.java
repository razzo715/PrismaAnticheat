package dev.prisma.ac.gui;

import dev.prisma.ac.platform.Platform;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.12: the look of the menus, in one place.
 *
 * Menus write their texts as always (color codes {@code &}) and this
 * class dresses them up at draw time, according to {@code gui.theme} in the
 * config:
 * <ul>
 *   <li><b>dark</b> (the default; {@code scuro} in older builds): black glass border with two purple panes
 *       at the sides of the top icon, titles "&#10022; PrismaAC &#9475; ...", names
 *       with a small purple arrow, descriptions below a separator line,
 *       green and red dots for on/off, hints "&#187; Click: apri";</li>
 *   <li><b>classic</b> ({@code classico} in older builds): the old colors (gray glass, texts as they were).</li>
 * </ul>
 * In both, the bottom row is the same in every menu: back on the
 * left, close on the right.
 *
 * The symbols are written as Unicode escapes: the sources stay ASCII.
 */
public final class Theme {

    private Theme() {
    }

    private static final String STAR = "✦";
    private static final String BAR = "┃";
    private static final String POINTER = "▸";
    private static final String DOT = "●";
    private static final String GUILLEMET = "»";
    private static final String BACK_ARROW = "◂";
    private static final String CROSS = "✖";
    private static final String SEPARATOR = "&8" + "─".repeat(18);

    /** "Click: apri", "Sinistro: +1", "Shift+click: scrivi", "Q: fabbrica"... */
    private static final Pattern HINT = Pattern.compile(
            "^(Click|Sinistro|Destro|Left|Right|Shift\\+click|Shift|Q)\\s*[:»]\\s*(.*)$");
    /** Several hints on one line, separated by three spaces before the color. */
    private static final Pattern HINT_SPLIT = Pattern.compile("\\s{3,}(?=&)");
    // 0.12.1: the menu words in English too (gui.language: en)
    private static final Pattern ON = Pattern.compile("&a(ACCESO|ATTIVO|acces[oaie]|attiv[oaie]|SI|ON|YES|enabled)\\b");
    private static final Pattern OFF = Pattern.compile("&c(SPENTO|spent[oaie]|NO|OFF|disabled)\\b");
    private static final Pattern CODE = Pattern.compile("&[0-9a-fk-orA-FK-OR]");

    /** Is the dark theme active? (Without the plugin, in the benches: yes.) */
    public static boolean dark() {
        if (!Platform.running()) {
            return true;
        }
        return isDark(Platform.get().config().getString("gui.theme", "dark"));
    }

    /** Every value but "classic" (or the older "classico") is the dark theme. */
    public static boolean isDark(String theme) {
        String t = theme == null ? "" : theme.trim();
        return !t.equalsIgnoreCase("classic") && !t.equalsIgnoreCase("classico");
    }

    /** The glass of the borders and of the empty slots. */
    public static String border() {
        return dark() ? "BLACK_STAINED_GLASS_PANE" : "GRAY_STAINED_GLASS_PANE";
    }

    /** The accent glass at the sides of the top icon (dark theme only). */
    public static String accent() {
        return "PURPLE_STAINED_GLASS_PANE";
    }

    /**
     * The window title. Dark: "&#10022; PrismaAC &#9475; Impostazioni"
     * (the "PrismaAC -" that some titles had in front is removed).
     */
    public static String title(String raw) {
        if (!dark() || raw == null) {
            return raw;
        }
        String rest = raw;
        String plain = strip(rest).trim();
        if (plain.startsWith("PrismaAC")) {
            int dash = rest.indexOf('-');
            rest = dash >= 0 ? rest.substring(dash + 1).trim() : rest.replaceFirst("PrismaAC", "").trim();
        }
        // on the light gray background of the chest, light gray text is unreadable
        rest = rest.replace("&7", "&8");
        if (!rest.startsWith("&")) {
            rest = "&8" + rest;
        }
        return "&8" + STAR + " &5PrismaAC &8" + BAR + " " + rest;
    }

    /** The name of a menu item. */
    public static String name(String name) {
        if (!dark() || name == null || strip(name).trim().isEmpty()) {
            return name;
        }
        // "indietro" (back) and "chiudi" (close) already have their own symbol: no little arrow
        if (!Character.isLetterOrDigit(strip(name).trim().charAt(0))) {
            return name;
        }
        if (name.startsWith("&b")) {
            return "&5" + POINTER + " &f" + name.substring(2);
        }
        return "&5" + POINTER + " " + name;
    }

    /**
     * The description lines (already split, with the {@code &} codes). Dark:
     * separator on top, on/off dots, hints "&#187; Click: apri".
     */
    public static List<String> lore(List<String> lines) {
        if (!dark() || lines.isEmpty()) {
            return lines;
        }
        boolean any = false;
        for (String line : lines) {
            if (line != null && !strip(line).trim().isEmpty()) {
                any = true;
                break;
            }
        }
        if (!any) {
            return lines;
        }
        List<String> out = new ArrayList<>(lines.size() + 2);
        out.add(SEPARATOR);
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            if (isHint(line)) {
                for (String part : HINT_SPLIT.split(line)) {
                    out.add(hint(part));
                }
            } else {
                out.add(status(line));
            }
        }
        return out;
    }

    /** The on/off switch (the first line of the description). */
    public static String toggleLine(boolean on) {
        if (!dark()) {
            return on ? Lang.t("&a&lACCESO", "&a&lON") : Lang.t("&c&lSPENTO", "&c&lOFF");
        }
        return on ? "&a" + DOT + Lang.t(" &aAcceso", " &aOn") : "&c" + DOT + Lang.t(" &7Spento", " &7Off");
    }

    public static String backName() {
        String back = Lang.t("Indietro", "Back");
        return dark() ? "&7" + BACK_ARROW + " " + back : "&7" + back;
    }

    public static String closeName() {
        String close = Lang.t("Chiudi", "Close");
        return dark() ? "&c" + CROSS + " " + close : "&c" + close;
    }

    private static boolean isHint(String line) {
        return HINT.matcher(strip(line).trim()).matches();
    }

    private static String hint(String part) {
        Matcher m = HINT.matcher(strip(part).trim());
        if (!m.matches()) {
            return status(part);
        }
        String action = m.group(2).trim();
        return "&8" + GUILLEMET + " &7" + m.group(1) + (action.isEmpty() ? "" : ": &f" + action);
    }

    private static String status(String line) {
        String out = ON.matcher(line).replaceAll("&a" + DOT + " $1");
        return OFF.matcher(out).replaceAll("&c" + DOT + " $1");
    }

    /** The text without color codes. */
    static String strip(String text) {
        return text == null ? "" : CODE.matcher(text).replaceAll("");
    }
}
