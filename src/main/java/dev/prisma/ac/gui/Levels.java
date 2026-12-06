package dev.prisma.ac.gui;

import dev.prisma.ac.Settings;

/** Names and colors of the sensitivity levels and of the punishment modes. */
public final class Levels {

    private static final String[] NAMES = {"", "Molto bassa", "Bassa", "Normale", "Alta", "Molto alta"};
    private static final String[] NAMES_EN = {"", "Very low", "Low", "Normal", "High", "Very high"};
    private static final String[] COLORS = {"", "&9", "&b", "&a", "&6", "&c"};

    private Levels() {
    }

    public static int clamp(int level) {
        return Math.max(1, Math.min(5, level));
    }

    public static String name(int level) {
        level = clamp(level);
        return COLORS[level] + (Lang.english() ? NAMES_EN[level] : NAMES[level]);
    }

    /** "Normale (soglie x1)". */
    public static String describe(int level) {
        return name(level) + Lang.t(" &8(soglie x", " &8(thresholds x") + number(Settings.levelFactor(clamp(level))) + ")";
    }

    /**
     * The five levels, from the highest down, the current one marked: what a click moves through. {@code current} 0 =
     * none marked (a check that follows the global level).
     */
    public static java.util.List<String> ladder(int current) {
        java.util.List<String> lines = new java.util.ArrayList<>(5);
        for (int level = 5; level >= 1; level--) {
            boolean here = level == current;
            lines.add((here ? "&f» " : "&8   ") + name(level) + " &8(x" + number(Settings.levelFactor(level)) + ")"
                    + (here ? Lang.t(" &f← ora", " &f← now") : ""));
        }
        return lines;
    }

    /** Number without useless zeros: 4.0 -> "4", 0.050 -> "0.05". */
    public static String number(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e12) {
            return String.valueOf((long) value);
        }
        return java.math.BigDecimal.valueOf(value).setScale(6, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    // ------------------------------------------------------------------
    // Punishment mode of a check
    // ------------------------------------------------------------------

    public static final int ONLY_ALERT = 0;
    public static final int MANUAL = 1;
    public static final int AUTOMATIC = 2;

    public static int punishMode(double punishable, double autoPunish) {
        if (punishable < 0.5) {
            return ONLY_ALERT;
        }
        return autoPunish >= 0.5 ? AUTOMATIC : MANUAL;
    }

    public static String punishName(int mode) {
        switch (mode) {
            case AUTOMATIC:
                return Lang.t("&cAutomatica", "&cAutomatic");
            case MANUAL:
                return Lang.t("&6Manuale &8(decide lo staff)", "&6Manual &8(staff decides)");
            default:
                return Lang.t("&7Solo alert", "&7Alerts only");
        }
    }
}
