package dev.prisma.ac.staff;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A preset reason of the /punish menu: "Killaura, ban 30 giorni".
 *
 * The durations are a list for repeat offenses: with {@code 7d, 30d, perm} the
 * first time is 7 days, the second 30, from the third on forever.
 * The times are counted in the player's history, for this reason.
 */
public final class PunishReason {

    public enum Type {
        BAN("Ban", "Ban", "&c"),
        KICK("Espulsione", "Kick", "&6"),
        AVVISO("Avviso", "Warning", "&e");

        /** The Italian name; {@link #label()} gives the one in the plugin language. */
        public final String label;
        public final String labelEnglish;
        public final String color;

        Type(String label, String labelEnglish, String color) {
            this.label = label;
            this.labelEnglish = labelEnglish;
            this.color = color;
        }

        /** The name shown in menus, in the plugin language. */
        public String label() {
            return dev.prisma.ac.gui.Lang.t(label, labelEnglish);
        }

        public Type next() {
            return values()[(ordinal() + 1) % values().length];
        }

        public static Type parse(String raw) {
            if (raw != null) {
                String text = raw.trim().toUpperCase(Locale.ROOT);
                if (text.equals("WARN") || text.equals("WARNING")) {
                    return AVVISO;
                }
                for (Type type : values()) {
                    if (type.name().equals(text)) {
                        return type;
                    }
                }
            }
            return BAN;
        }
    }

    private final String id;
    private String name;
    private Type type;
    /** Durations per repeat offense, in milliseconds; 0 = permanent. */
    private List<Long> durations = new ArrayList<>();
    private String durationsText = "";
    private String reason;
    private String icon;

    /** true if the durations read from the file were not valid and the fallback is used. */
    private boolean invalidDurations;

    public PunishReason(String id, String name, Type type, String durations, String reason, String icon) {
        this.id = id;
        this.name = name;
        this.type = type;
        this.reason = reason;
        this.icon = icon;
        // A ban without durations would be permanent: for permanent you have to
        // write "perm", an empty or forgotten field is not enough.
        if (!setDurations(durations) || (type == Type.BAN && this.durations.isEmpty())) {
            // Never leave a reason without durations (the /punish menu would
            // break) and never turn a typo into a permanent
            // ban: we fall back to a cautious scale and say so in the log.
            invalidDurations = true;
            setDurations("7d, 30d, perm");
        }
    }

    /**
     * "7d, 30d, perm" -> [7 days, 30 days, 0]. All or nothing: if even
     * a single entry is not valid the list stays as it was and false is returned
     * (with "7d, 3O d, perm" the second time must not become permanent).
     * Empty = no duration (for bans it means permanent).
     */
    public boolean setDurations(String text) {
        List<Long> parsed = new ArrayList<>();
        if (text != null) {
            for (String part : text.split("[,;]")) {
                if (part.isBlank()) {
                    continue;
                }
                long value = dev.prisma.ac.util.Durations.parse(part);
                if (value < 0L || (value > 0L && value < 60_000L)) {
                    return false;
                }
                parsed.add(value);
            }
        }
        this.durations = parsed;
        List<String> normalized = new ArrayList<>();
        for (long value : parsed) {
            normalized.add(dev.prisma.ac.util.Durations.shortForm(value));
        }
        this.durationsText = String.join(", ", normalized);
        return true;
    }

    public boolean hasInvalidDurations() {
        return invalidDurations;
    }

    /**
     * Duration to give to someone who already has {@code previous} punishments for this
     * reason. Beyond the end of the list the last entry applies.
     */
    public long durationFor(int previous) {
        if (durations.isEmpty()) {
            return 0L;
        }
        return durations.get(Math.min(previous, durations.size() - 1));
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Type getType() {
        return type;
    }

    public void setType(Type type) {
        this.type = type;
    }

    public List<Long> getDurations() {
        return durations;
    }

    public String getDurationsText() {
        return durationsText;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getIcon() {
        return icon;
    }

    public void setIcon(String icon) {
        this.icon = icon;
    }
}
