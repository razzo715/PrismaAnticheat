package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * v9: the outgoing packets for the anti-ESP (network thread): chunks and blocks
 * for the anti-xray, fake health and armor, and the TAB list that stays intact
 * when a player is hidden behind a wall. The locator bar's waypoints of the
 * hidden players (only the direction the hiding sends itself reaches the client).
 */
public final class EspPacketListener extends PacketListenerAbstract {

    private final DataManager dataManager;
    private final AntiXrayCore<?> antiXray;
    private final FakeStatsFilter stats;
    private final TabGuard visibility;
    /** the shields the player sees go up (autoweapon A) */
    private final ShieldWatch shields = new ShieldWatch();

    /**
     * The players the entity hiding takes out of the client's world by itself (Bukkit's hidePlayer also removes
     * them from the TAB list): their TAB entry stays.
     */
    public interface TabGuard {
        boolean isEnabled();

        /** @return true if this removal comes from the hiding and must not reach the client */
        boolean consumeTabRemove(UUID viewer, UUID target);

        /**
         * An entity is about to appear on the viewer's client and the server cannot decide before sending it
         * (Spigot): @return true to hold the spawn back until the hiding decides whether it can be seen.
         */
        default boolean holdSpawn(PacketSendEvent event, UUID viewer, PlayerData data) {
            return false;
        }

        /** the hidden pairs whose server waypoints are dropped, or null when nobody is hidden this way. */
        default LocatorBarDirection.Filter waypoints() {
            return null;
        }
    }

    /** @param visibility null when the hiding never touches the TAB list */
    public EspPacketListener(DataManager dataManager, AntiXrayCore<?> antiXray, FakeStatsFilter stats,
                             TabGuard visibility) {
        // High priority: we work on the packet after the other "normal"
        // plugins, so what gets sent is what we have filtered.
        super(PacketListenerPriority.HIGH);
        this.dataManager = dataManager;
        this.antiXray = antiXray;
        this.stats = stats;
        this.visibility = visibility;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled() || event.getUser() == null) {
            return;
        }
        UUID uuid = event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        antiXray.onPacketSend(event, uuid);
        if (event.isCancelled()) {
            return;
        }
        PlayerData data = dataManager.get(uuid);
        if (visibility != null && event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            try {
                if (visibility.holdSpawn(event, uuid, data)) {
                    event.setCancelled(true);
                    return;
                }
            } catch (Throwable ignored) {
                // unexpected format: the spawn goes out, the normal pass hides it
            }
        }
        int self = data != null ? data.getEntityId() : event.getUser().getEntityId();
        try {
            stats.onPacketSend(event, uuid, self, () -> data == null ? -1 : data.getContext().vehicleId);
        } catch (Throwable ignored) {
            // unexpected format: the packet goes out as it is
        }
        try {
            shields.onPacketSend(event, uuid, data);
        } catch (Throwable ignored) {
            // unexpected format: no shield attempt, the packet goes out as it is
        }
        if (event.getPacketType() == PacketType.Play.Server.WAYPOINT && visibility != null) {
            try {
                LocatorBarDirection.Filter waypoints = visibility.waypoints();
                if (waypoints != null) {
                    LocatorBarDirection.Filter.Verdict verdict =
                            waypoint(new WrapperPlayServerWaypoint(event), uuid, waypoints);
                    if (verdict == LocatorBarDirection.Filter.Verdict.DROP) {
                        event.setCancelled(true);
                        return;
                    }
                    if (verdict == LocatorBarDirection.Filter.Verdict.AS_TRACK) {
                        event.markForReEncode(true);
                    }
                }
            } catch (Throwable ignored) {
                // unexpected format: the packet goes out as it is (Paper and Spigot never send a hidden player's)
            }
        }
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO_REMOVE && visibility != null
                && visibility.isEnabled()) {
            WrapperPlayServerPlayerInfoRemove w = new WrapperPlayServerPlayerInfoRemove(event);
            List<UUID> ids = w.getProfileIds();
            List<UUID> keep = new ArrayList<>(ids.size());
            for (UUID id : ids) {
                if (!visibility.consumeTabRemove(uuid, id)) {
                    keep.add(id);
                }
            }
            if (keep.size() != ids.size()) {
                if (keep.isEmpty()) {
                    event.setCancelled(true);
                } else {
                    w.setProfileIds(keep);
                    event.markForReEncode(true);
                }
            }
        }
    }

    /**
     * a locator bar waypoint the server is about to send to {@code viewer}. First the hidden pairs: for a
     * player hidden from this viewer it is dropped, whatever its kind (a block, a chunk, a direction or the removal
     * that would erase ours). Then the handover: for a pair just shown again the first one takes over the client's
     * entry, an UPDATE becoming a TRACK with nothing else changed (same id, icon, kind and data). The icon of every
     * vanilla track is remembered for ours.
     *
     * @return DROP (cancel the packet), AS_TRACK (its operation changed: encode it again) or PASS
     */
    public static LocatorBarDirection.Filter.Verdict waypoint(WrapperPlayServerWaypoint w, UUID viewer,
                                                              LocatorBarDirection.Filter waypoints) {
        TrackedWaypoint point = w.getWaypoint();
        if (point == null || point.getIdentifier() == null || !point.getIdentifier().isLeft()) {
            return LocatorBarDirection.Filter.Verdict.PASS; // a named waypoint, not a player's
        }
        UUID target = point.getIdentifier().getLeft();
        WrapperPlayServerWaypoint.Operation operation = w.getOperation();
        LocatorBarDirection.Op op = operation == WrapperPlayServerWaypoint.Operation.TRACK ? LocatorBarDirection.Op.TRACK
                : operation == WrapperPlayServerWaypoint.Operation.UPDATE ? LocatorBarDirection.Op.UPDATE
                : LocatorBarDirection.Op.UNTRACK;
        LocatorBarDirection.Filter.Verdict verdict = waypoints.onServer(viewer, target, op);
        if (verdict == LocatorBarDirection.Filter.Verdict.AS_TRACK) {
            w.setOperation(WrapperPlayServerWaypoint.Operation.TRACK);
            op = LocatorBarDirection.Op.TRACK;
        }
        if (verdict != LocatorBarDirection.Filter.Verdict.DROP && op == LocatorBarDirection.Op.TRACK
                && point.getIcon() != null) {
            waypoints.icon(target, point.getIcon());
        }
        return verdict;
    }
}
