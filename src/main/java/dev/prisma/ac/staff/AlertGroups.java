package dev.prisma.ac.staff;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Grouped alerts: "Mario ha fallito speed x12 (5s)" (Mario failed speed x12) instead of twelve
 * lines.
 *
 * A player's first flag for a check arrives immediately, as before: the
 * staff sees it without delay. The ones that follow within {@code windowMs}
 * are only counted, and at the end of the window a single line goes out with the
 * total and the last detail. Whoever keeps flagging gets one line per
 * window; when they stop, the group closes and the next flag goes back to
 * going out immediately.
 *
 * Main thread only.
 */
public final class AlertGroups {

    /** A summary line to send. {@code count} includes the first flag, already shown. */
    public record Summary(UUID uuid, String name, String check, String category, int count, long spanMs,
                          String lastInfo, double vl, int ping) {
    }

    private static final class Group {
        final UUID uuid;
        final String check;
        final String category;
        String name;
        long start;
        int count;
        int pending;
        String info;
        double vl;
        int ping;

        Group(UUID uuid, String check, String category) {
            this.uuid = uuid;
            this.check = check;
            this.category = category;
        }
    }

    private final Map<String, Group> groups = new HashMap<>();

    /**
     * A flag. true = must be sent immediately as a normal alert; false = counted,
     * it will go out in the summary of {@link #flush}.
     */
    public boolean onFlag(UUID uuid, String name, String check, String category, String info, double vl, int ping,
                          long now, long windowMs) {
        if (windowMs <= 0L) {
            return true;
        }
        String key = uuid + "/" + check;
        Group g = groups.get(key);
        boolean first = g == null;
        if (first) {
            g = new Group(uuid, check, category);
            g.start = now;
            groups.put(key, g);
        } else {
            g.pending++;
        }
        g.count++;
        g.name = name;
        g.info = info;
        g.vl = vl;
        g.ping = ping;
        return first;
    }

    /** The summaries of the finished windows (task every half second). */
    public List<Summary> flush(long now, long windowMs) {
        List<Summary> out = new ArrayList<>();
        Iterator<Group> it = groups.values().iterator();
        while (it.hasNext()) {
            Group g = it.next();
            if (now - g.start < windowMs) {
                continue;
            }
            if (g.pending == 0) {
                it.remove(); // window without other flags: the next one goes out immediately
                continue;
            }
            out.add(new Summary(g.uuid, g.name, g.check, g.category, g.count, now - g.start, g.info, g.vl, g.ping));
            // keeps flagging: the next window starts now, without an immediate alert
            g.start = now;
            g.count = 0;
            g.pending = 0;
        }
        return out;
    }

    public void forget(UUID uuid) {
        groups.values().removeIf(g -> g.uuid.equals(uuid));
    }

    public int size() {
        return groups.size();
    }
}
