package dev.prisma.ac.data;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What must NOT be checked right now for a player: timed exemptions (API
 * for other plugins, {@code /prisma exempt}) and zones (worlds and regions
 * without checks).
 *
 * An entry is the name of a check ({@code reach}), a category
 * ({@code movement}) or {@code *} for all of them. Comparison is always
 * lowercase.
 *
 * The check asks for it on every packet from the Netty thread, so the
 * normal path (no exemption, no zone) is three volatile reads and no
 * allocation. Zones are written by the main thread every half second;
 * exemptions by anyone (API, command).
 *
 * When leaving a zone the checks stay off for another {@link #graceMs}: someone
 * leaving a parkour arena with the plugin's momentum must not get a
 * flag on the first step outside.
 */
public final class CheckGate {

    /** All checks. */
    public static final String ALL = "*";

    /** After leaving a zone, how long its checks stay off (ms). */
    public static volatile long graceMs = 2000L;

    private final Map<String, Long> exemptions = new ConcurrentHashMap<>();
    /** The latest expiry among the exemptions: if it has passed, there are none. */
    private volatile long exemptUntil;

    private volatile Set<String> zone = Set.of();
    private volatile String zoneLabel = "";
    private volatile Set<String> leftZone = Set.of();
    private volatile long leftZoneAt;

    /** Normalizes an entry: lowercase, "all"/"tutti" become "*". */
    public static String key(String what) {
        if (what == null) {
            return ALL;
        }
        String k = what.trim().toLowerCase(Locale.ROOT);
        return k.isEmpty() || k.equals("all") || k.equals("tutti") ? ALL : k;
    }

    // ------------------------------------------------------------------
    // Exemptions
    // ------------------------------------------------------------------

    /** Exempts from {@code what} (check, category or "*") for {@code millis} ms from {@code now}. */
    public void exempt(String what, long millis, long now) {
        if (millis <= 0L) {
            return;
        }
        long until = now + millis;
        exemptions.merge(key(what), until, Math::max);
        if (until > exemptUntil) {
            exemptUntil = until;
        }
    }

    /** Removes an exemption; "*" removes them all. */
    public void unexempt(String what) {
        String k = key(what);
        if (k.equals(ALL)) {
            exemptions.clear();
            exemptUntil = 0L;
        } else {
            exemptions.remove(k);
        }
    }

    /** The exemptions still valid: entry -> ms remaining. */
    public Map<String, Long> activeExemptions(long now) {
        Map<String, Long> active = new java.util.TreeMap<>();
        for (Map.Entry<String, Long> e : exemptions.entrySet()) {
            if (e.getValue() > now) {
                active.put(e.getKey(), e.getValue() - now);
            }
        }
        return active;
    }

    /** Removes expired exemptions (main thread, every so often). */
    public void prune(long now) {
        exemptions.values().removeIf(until -> until <= now);
    }

    // ------------------------------------------------------------------
    // Zones
    // ------------------------------------------------------------------

    /**
     * The zone the player is in right now: the disabled entries (empty = none) and the
     * name to show to staff. If it changes, the previous ones stay disabled
     * for another {@link #graceMs}.
     */
    public void setZone(Set<String> disabled, String label, long now) {
        Set<String> next = disabled == null || disabled.isEmpty() ? Set.of() : Set.copyOf(disabled);
        Set<String> current = zone;
        if (!current.equals(next)) {
            if (!current.isEmpty()) {
                leftZone = current;
                leftZoneAt = now;
            }
            zone = next;
        }
        zoneLabel = label == null ? "" : label;
    }

    public Set<String> getZone() {
        return zone;
    }

    public String getZoneLabel() {
        return zoneLabel;
    }

    // ------------------------------------------------------------------

    /**
     * true if the check {@code check} (category {@code category}) must not
     * run right now. {@code check} is already lowercase (check names always
     * are).
     */
    public boolean blocks(String check, String category, long now) {
        boolean exempt = exemptUntil > now;
        Set<String> inside = zone;
        Set<String> left = leftZone;
        boolean grace = !left.isEmpty() && now - leftZoneAt < graceMs;
        if (!exempt && inside.isEmpty() && !grace) {
            return false; // the path of all normal packets
        }
        String cat = category == null ? "" : category.toLowerCase(Locale.ROOT);
        if (exempt && (valid(ALL, now) || valid(check, now) || valid(cat, now))) {
            return true;
        }
        if (matches(inside, check, cat)) {
            return true;
        }
        return grace && matches(left, check, cat);
    }

    private boolean valid(String key, long now) {
        Long until = exemptions.get(key);
        return until != null && until > now;
    }

    private static boolean matches(Set<String> set, String check, String category) {
        return !set.isEmpty() && (set.contains(ALL) || set.contains(check) || set.contains(category));
    }
}
