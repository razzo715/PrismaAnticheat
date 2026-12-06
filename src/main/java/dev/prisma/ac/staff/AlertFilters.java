package dev.prisma.ac.staff;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Personal alert filters, for each staff member:
 * <ul>
 *   <li><b>mute</b> a player for a few minutes (already checked,
 *       or a check that gets it wrong on them): the other staff members keep
 *       seeing them;</li>
 *   <li><b>follow</b> a single player: only their alerts arrive, useful
 *       while watching them in vanish.</li>
 * </ul>
 * They apply to check alerts (grouped ones too), not to
 * punishment suggestions. They are lost on restart. Main thread only.
 */
public final class AlertFilters {

    private final Map<UUID, Map<UUID, Long>> mutes = new HashMap<>();
    private final Map<UUID, UUID> focus = new HashMap<>();

    public void mute(UUID viewer, UUID target, long until) {
        mutes.computeIfAbsent(viewer, k -> new HashMap<>()).put(target, until);
    }

    public boolean unmute(UUID viewer, UUID target) {
        Map<UUID, Long> map = mutes.get(viewer);
        return map != null && map.remove(target) != null;
    }

    public void focus(UUID viewer, UUID target) {
        if (target == null) {
            focus.remove(viewer);
        } else {
            focus.put(viewer, target);
        }
    }

    public UUID focusOf(UUID viewer) {
        return focus.get(viewer);
    }

    /** The viewer's still-valid muted players: player -> ms remaining. */
    public Map<UUID, Long> mutesOf(UUID viewer, long now) {
        Map<UUID, Long> out = new HashMap<>();
        Map<UUID, Long> map = mutes.get(viewer);
        if (map != null) {
            map.values().removeIf(until -> until <= now);
            map.forEach((target, until) -> out.put(target, until - now));
        }
        return out;
    }

    /** Does {@code viewer} want the alerts of {@code target} right now? */
    public boolean wants(UUID viewer, UUID target, long now) {
        UUID followed = focus.get(viewer);
        if (followed != null && !followed.equals(target)) {
            return false;
        }
        Map<UUID, Long> map = mutes.get(viewer);
        if (map == null) {
            return true;
        }
        Long until = map.get(target);
        if (until == null) {
            return true;
        }
        if (until <= now) {
            map.remove(target);
            return true;
        }
        return false;
    }

    /** The viewer has left. */
    public void forgetViewer(UUID viewer) {
        mutes.remove(viewer);
        focus.remove(viewer);
    }
}
