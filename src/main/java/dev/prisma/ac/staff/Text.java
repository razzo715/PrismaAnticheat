package dev.prisma.ac.staff;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Small text utilities for staff: colors, durations, dates, line wrapping. */
public final class Text {

    public static final String PREFIX = dev.prisma.ac.log.ToolText.PREFIX;

    private Text() {
    }

    public static String color(String text) {
        return text == null ? "" : ChatColor.translateAlternateColorCodes('&', text);
    }

    public static void send(CommandSender sender, String message) {
        if (sender != null) {
            sender.sendMessage(color(message));
        }
    }

    public static void prefixed(CommandSender sender, String message) {
        send(sender, PREFIX + message);
    }

    // ------------------------------------------------------------------
    // Durations
    // ------------------------------------------------------------------

    /**
     * Parses a duration: {@code 7} (days), {@code 7d}, {@code 12h},
     * {@code 30m}, {@code 2w} (weeks), {@code 1mo} (30 days),
     * {@code perm}. They can be combined: {@code 1d12h}.
     *
     * @return milliseconds, 0 = permanent, -1 = invalid.
     */
    public static long parseDuration(String raw) {
        return dev.prisma.ac.util.Durations.parse(raw);
    }

    /** "30 giorni", "12 ore", "1 giorno e 6 ore", "permanente" (30 days, 12 hours, 1 day and 6 hours, permanent). */
    public static String formatDuration(long millis) {
        return dev.prisma.ac.log.ToolText.duration(millis);
    }

    /** The short form, for other plugins' commands: 30d, 12h, 45m. */
    public static String shortDuration(long millis) {
        return dev.prisma.ac.util.Durations.shortForm(millis);
    }

    public static String formatDate(long epochMillis) {
        return dev.prisma.ac.util.Durations.date(epochMillis);
    }

    // ------------------------------------------------------------------
    // Lore
    // ------------------------------------------------------------------

    /** Splits a long text into lines of ~{@code width} characters, with a color in front. */
    public static List<String> wrap(String text, int width, String color) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return lines;
        }
        StringBuilder line = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            if (line.length() > 0 && line.length() + word.length() + 1 > width) {
                lines.add(color + line);
                line.setLength(0);
            }
            if (line.length() > 0) {
                line.append(' ');
            }
            line.append(word);
        }
        if (line.length() > 0) {
            lines.add(color + line);
        }
        return lines;
    }

    /** Number without useless zeros: 4.0 -> "4", 0.050 -> "0.05". */
    public static String number(double value) {
        return dev.prisma.ac.log.ToolText.number(value);
    }
}
