package dev.prisma.ac.util;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Punishment durations as staff type them and as other plugins' commands want them, shared by the Bukkit plugin
 * (staff/Text) and the Fabric mod. The long form ("30 giorni") is {@link dev.prisma.ac.log.ToolText#duration}.
 */
public final class Durations {

    private Durations() {
    }

    /**
     * Reads a duration: a number alone is days; otherwise units {@code s}, {@code m}, {@code h}, {@code d},
     * {@code 30m}, {@code 2w} (weeks), {@code 1mo} (30 days), {@code y}, also combined ({@code 1d12h});
     * {@code perm} (or {@code permanente}, {@code forever}, 0, -1) is permanent.
     *
     * @return milliseconds, 0 = permanent, -1 = invalid.
     */
    public static long parse(String raw) {
        if (raw == null) {
            return -1L;
        }
        String text = raw.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return -1L;
        }
        if (text.equals("perm") || text.equals("permanente") || text.equals("per sempre")
                || text.equals("permanent") || text.equals("forever")
                || text.equals("0") || text.equals("-1")) {
            return 0L;
        }
        // Just a number: days.
        if (text.chars().allMatch(Character::isDigit)) {
            try {
                return Long.parseLong(text) * 86_400_000L;
            } catch (NumberFormatException error) {
                return -1L;
            }
        }
        long total = 0L;
        int i = 0;
        while (i < text.length()) {
            int start = i;
            while (i < text.length() && Character.isDigit(text.charAt(i))) {
                i++;
            }
            if (start == i) {
                return -1L;
            }
            long amount;
            try {
                amount = Long.parseLong(text.substring(start, i));
            } catch (NumberFormatException error) {
                return -1L;
            }
            int unitStart = i;
            while (i < text.length() && Character.isLetter(text.charAt(i))) {
                i++;
            }
            String unit = text.substring(unitStart, i);
            long factor;
            switch (unit) {
                case "s": factor = 1_000L; break;
                case "m": case "min": factor = 60_000L; break;
                case "h": case "o": case "ore": factor = 3_600_000L; break;
                case "d": case "g": case "gg": factor = 86_400_000L; break;
                case "w": case "sett": factor = 7L * 86_400_000L; break;
                case "mo": case "mesi": case "mese": factor = 30L * 86_400_000L; break;
                case "y": case "a": case "anni": factor = 365L * 86_400_000L; break;
                default: return -1L;
            }
            total += amount * factor;
        }
        return total > 0L ? total : -1L;
    }

    /** The short form, for other plugins' commands: 30d, 12h, 45m, perm. */
    public static String shortForm(long millis) {
        if (millis <= 0L) {
            return "perm";
        }
        long minutes = Math.max(1L, Math.round(millis / 60_000.0));
        if (minutes % 1440L == 0) {
            return (minutes / 1440L) + "d";
        }
        if (minutes % 60L == 0) {
            return (minutes / 60L) + "h";
        }
        return minutes + "m";
    }

    /** dd/MM/yyyy HH:mm, as on the ban screen. */
    public static String date(long epochMillis) {
        return new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY).format(new Date(epochMillis));
    }
}
