package dev.prisma.ac.vanish;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.prisma.ac.PrismaPlugin;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.TranslatableComponent;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff vanish: the staffer disappears for anyone without prisma.vanish.see.
 *
 * <h3>Three levels, from the "gentlest" to the hardest</h3>
 * <ol>
 *   <li><b>Bukkit</b>: {@code hidePlayer} removes the entity from the other players'
 *       clients. It is the base, and on its own it leaves holes: other plugins (tab,
 *       NPC, scoreboard) can put the player back into the tab list.</li>
 *   <li><b>Removal packet</b>: right after vanishing, PLAYER_INFO_REMOVE is sent manually
 *       to every player who must not see them. Bukkit sends it only if the
 *       client had already received the tab entry; here it is always sent,
 *       so the entry disappears even from a client that had received it
 *       from another plugin.</li>
 *   <li><b>Outgoing filter</b> (PacketEvents): while they are vanished, every
 *       PLAYER_INFO_UPDATE that contains them is stripped of their entry and
 *       every SPAWN of their entity is cancelled, for anyone who is not
 *       staff. Whatever plugin tries to put them back in the tab or make them appear,
 *       the packet does not arrive.</li>
 * </ol>
 *
 * <h3>Other leaks closed</h3>
 * Join/quit and death messages, player list in the server ping
 * (and the count), mobs targeting them, picked-up items, pressure
 * plates, collisions, sleeping. All configurable in {@code vanish:}.
 *
 * <h3>Anti-ESP</h3>
 * The anti-ESP also uses hidePlayer/showPlayer with the same plugin, so
 * without coordination it WOULD SHOW the staffer AGAIN as soon as they come into line of sight.
 * {@link #isHiddenFrom} is the question the anti-ESP asks before showing.
 *
 * THREADING: the sets are concurrent because the packet filter runs
 * on the Netty threads. Everything else (hide/show, events) is main thread.
 */
public final class VanishService {

    public static final String SEE_PERMISSION = "prisma.vanish.see";

    private final PrismaPlugin plugin;
    private final File file;

    /** UUIDs in vanish (also offline, if persist is on). */
    private final Set<UUID> vanished = ConcurrentHashMap.newKeySet();
    /**
     * Entity ids of the ONLINE vanished players: the spawn filter works on ids.
     * Every second it is rebuilt from scratch and the reference is REPLACED:
     * clearing and refilling it would leave an instant in which the filter, on the
     * Netty thread, sees it empty.
     */
    private volatile Map<Integer, UUID> vanishedEntities = new ConcurrentHashMap<>();
    /** Who can see vanished players (permission read on the main thread). */
    private final Set<UUID> seers = ConcurrentHashMap.newKeySet();

    // options (volatile: also read by the events and by the filter)
    private volatile boolean fakeMessages = true;
    private volatile boolean persist = true;
    private volatile boolean invulnerable = true;
    private volatile boolean noPickup = true;
    private volatile boolean noMobTarget = true;
    private volatile boolean noPhysical = true;
    private volatile boolean hideFromServerList = true;
    private volatile boolean actionBar = true;
    private volatile boolean packetFilter = true;

    private int tickCounter;

    public VanishService(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "vanish.yml");
    }

    public void load(FileConfiguration config) {
        this.fakeMessages = config.getBoolean("vanish.fakeMessages", true);
        this.persist = config.getBoolean("vanish.persist", true);
        this.invulnerable = config.getBoolean("vanish.invulnerable", true);
        this.noPickup = config.getBoolean("vanish.noPickup", true);
        this.noMobTarget = config.getBoolean("vanish.noMobTarget", true);
        this.noPhysical = config.getBoolean("vanish.noPhysical", true);
        this.hideFromServerList = config.getBoolean("vanish.hideFromServerList", true);
        this.actionBar = config.getBoolean("vanish.actionBar", true);
        this.packetFilter = config.getBoolean("vanish.packetFilter", true);
    }

    // =====================================================================
    //  startup and shutdown
    // =====================================================================

    /** On startup: re-reads who was in vanish and hides them again (also after /reload). */
    public void enable() {
        if (persist && file.exists()) {
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
            for (String raw : yaml.getStringList("vanished")) {
                try {
                    vanished.add(UUID.fromString(raw));
                } catch (IllegalArgumentException ignored) {
                    // line corrupted by hand: skipped
                }
            }
        }
        PacketEvents.getAPI().getEventManager().registerListener(new PacketFilter());
        refreshSeers();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (vanished.contains(player.getUniqueId())) {
                apply(player);
            }
        }
    }

    /**
     * When the plugin shuts down everyone is shown again: nobody must stay
     * invisible if the plugin is removed. With persist on, on the next
     * startup the vanishes come back on their own.
     */
    public void disable() {
        save();
        // The filter must be turned off BEFORE showing again: showPlayer resends the
        // tab entry, and without an entry the client does not draw the player.
        packetFilter = false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (vanished.contains(player.getUniqueId())) {
                for (Player viewer : Bukkit.getOnlinePlayers()) {
                    if (viewer != player) {
                        viewer.showPlayer(plugin, player);
                    }
                }
                player.setCollidable(true);
                player.setSleepingIgnored(false);
            }
        }
        vanishedEntities.clear();
    }

    // =====================================================================
    //  API
    // =====================================================================

    public boolean isVanished(UUID uuid) {
        return vanished.contains(uuid);
    }

    public boolean isVanished(Player player) {
        return player != null && vanished.contains(player.getUniqueId());
    }

    /** true if {@code target} is in vanish and {@code viewer} cannot see them. */
    public boolean isHiddenFrom(Player viewer, Player target) {
        return viewer != target && isVanished(target) && !canSee(viewer);
    }

    public boolean canSee(Player viewer) {
        return viewer.hasPermission(SEE_PERMISSION);
    }

    /** Names of the online vanished players. */
    public List<String> onlineVanishedNames() {
        List<String> names = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (vanished.contains(player.getUniqueId())) {
                names.add(player.getName());
            }
        }
        return names;
    }

    /** Toggles on/off. @return true if now in vanish. */
    public boolean toggle(Player player) {
        if (isVanished(player)) {
            unvanish(player, true);
            return false;
        }
        vanish(player, true);
        return true;
    }

    public void vanish(Player player, boolean announce) {
        if (!vanished.add(player.getUniqueId())) {
            return;
        }
        apply(player);
        save();
        if (announce) {
            if (fakeMessages) {
                broadcastFake(player, "multiplayer.player.left");
            }
            notifyStaff(player, "&7" + player.getName() + dev.prisma.ac.gui.Lang.t(" &bora e' in vanish", " &bis now in vanish"));
        }
    }

    public void unvanish(Player player, boolean announce) {
        if (!vanished.remove(player.getUniqueId())) {
            return;
        }
        // First remove from the sets, THEN show again: showPlayer resends the
        // tab entry and the spawn, and the filter must no longer block them.
        vanishedEntities.remove(player.getEntityId());
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer != player) {
                viewer.showPlayer(plugin, player);
            }
        }
        player.setCollidable(true);
        player.setSleepingIgnored(false);
        save();
        if (announce) {
            if (fakeMessages) {
                broadcastFake(player, "multiplayer.player.joined");
            }
            notifyStaff(player, "&7" + player.getName() + dev.prisma.ac.gui.Lang.t(" &cnon e' piu' in vanish", " &cis no longer in vanish"));
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR, new TextComponent(""));
        }
    }

    /** Actually hides: entity, tab entry, collisions. */
    private void apply(Player player) {
        vanishedEntities.put(player.getEntityId(), player.getUniqueId());
        List<UUID> removal = java.util.Collections.singletonList(player.getUniqueId());
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer == player || canSee(viewer)) {
                continue;
            }
            viewer.hidePlayer(plugin, player);
            // The tab removal packet, always: see javadoc.
            sendInfoRemove(viewer, removal);
            if (plugin.getVisibility() != null) {
                // the direction the anti-ESP was sending leaves the locator bar too
                plugin.getVisibility().vanished(viewer, player);
            }
        }
        player.setCollidable(false);
        player.setSleepingIgnored(true);
    }

    private void sendInfoRemove(Player viewer, List<UUID> uuids) {
        try {
            PacketEvents.getAPI().getPlayerManager().sendPacket(viewer,
                    new WrapperPlayServerPlayerInfoRemove(new ArrayList<>(uuids)));
        } catch (Throwable error) {
            // channel closed between one check and the next: hidePlayer has already done the bulk of it
        }
    }

    /** The vanilla join/quit message, translated by the receiving player's client. */
    private void broadcastFake(Player player, String key) {
        TranslatableComponent message = new TranslatableComponent(key, player.getDisplayName());
        message.setColor(ChatColor.YELLOW);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer != player && !canSee(viewer)) {
                viewer.spigot().sendMessage(message);
            }
        }
    }

    private void notifyStaff(Player about, String text) {
        String message = org.bukkit.ChatColor.translateAlternateColorCodes('&', "&8[&bVanish&8] " + text);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (canSee(viewer) || viewer == about) {
                viewer.sendMessage(message);
            }
        }
    }

    // =====================================================================
    //  events (called by VanishListener, main thread)
    // =====================================================================

    /** A player joins: hide the vanished players from them, and hide them if they are in vanish. */
    public void onJoin(Player joined) {
        boolean seer = canSee(joined);
        if (seer) {
            seers.add(joined.getUniqueId());
        } else {
            seers.remove(joined.getUniqueId());
        }
        if (!seer) {
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (other != joined && isVanished(other)) {
                    joined.hidePlayer(plugin, other);
                }
            }
        }
        if (isVanished(joined)) {
            apply(joined);
        }
    }

    /**
     * One tick after joining: for staff the view of vanished players is refreshed.
     * If the filter had discarded their entry before the permission was
     * read, hide + show resend it complete.
     */
    public void afterJoin(Player joined) {
        if (!joined.isOnline() || !canSee(joined)) {
            return;
        }
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (other != joined && isVanished(other)) {
                joined.hidePlayer(plugin, other);
                joined.showPlayer(plugin, other);
            }
        }
    }

    public void onQuit(Player player) {
        seers.remove(player.getUniqueId());
        vanishedEntities.remove(player.getEntityId());
        if (!persist) {
            vanished.remove(player.getUniqueId());
        }
    }

    /** Every tick: action bar every 2 seconds, permissions and ids every second. */
    public void tick() {
        tickCounter++;
        if (tickCounter % 20 == 0) {
            refreshSeers();
            // The entity id can change (death, world change on some servers).
            Map<Integer, UUID> fresh = new ConcurrentHashMap<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (vanished.contains(player.getUniqueId())) {
                    fresh.put(player.getEntityId(), player.getUniqueId());
                }
            }
            vanishedEntities = fresh;
        }
        if (actionBar && tickCounter % 40 == 0) {
            TextComponent bar = new TextComponent(org.bukkit.ChatColor.translateAlternateColorCodes('&',
                    dev.prisma.ac.gui.Lang.t("&b&lVANISH &7- nessuno ti vede &8(/", "&b&lVANISH &7- nobody can see you &8(/") + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + dev.prisma.ac.gui.Lang.t(" per uscire)", " to leave)")));
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (vanished.contains(player.getUniqueId())) {
                    player.spigot().sendMessage(ChatMessageType.ACTION_BAR, bar);
                }
            }
        }
    }

    /**
     * Recomputes who can see vanished players. If a staffer loses the permission
     * (or gains it) the view settles within one second.
     */
    private void refreshSeers() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            boolean now = canSee(viewer);
            boolean before = seers.contains(viewer.getUniqueId());
            if (now == before) {
                continue;
            }
            if (now) {
                seers.add(viewer.getUniqueId());
            } else {
                seers.remove(viewer.getUniqueId());
            }
            for (Player target : Bukkit.getOnlinePlayers()) {
                if (target == viewer || !isVanished(target)) {
                    continue;
                }
                if (now) {
                    viewer.showPlayer(plugin, target);
                } else {
                    viewer.hidePlayer(plugin, target);
                    sendInfoRemove(viewer, java.util.Collections.singletonList(target.getUniqueId()));
                }
            }
        }
    }

    public void save() {
        if (!persist) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        List<String> list = new ArrayList<>();
        for (UUID uuid : vanished) {
            list.add(uuid.toString());
        }
        yaml.set("vanished", list);
        try {
            yaml.save(file);
        } catch (IOException error) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a salvare vanish.yml: ", "Could not save vanish.yml: ") + error.getMessage());
        }
    }

    // options read by the listener
    public boolean isFakeMessages() {
        return fakeMessages;
    }

    public boolean isInvulnerable() {
        return invulnerable;
    }

    public boolean isNoPickup() {
        return noPickup;
    }

    public boolean isNoMobTarget() {
        return noMobTarget;
    }

    public boolean isNoPhysical() {
        return noPhysical;
    }

    public boolean isHideFromServerList() {
        return hideFromServerList;
    }

    // =====================================================================
    //  outgoing packet filter (Netty thread)
    // =====================================================================

    private final class PacketFilter extends PacketListenerAbstract {

        PacketFilter() {
            // HIGH: after the normal plugins (which might have added entries),
            // before the MONITORs that want to see what actually goes out.
            super(PacketListenerPriority.HIGH);
        }

        @Override
        public void onPacketSend(PacketSendEvent event) {
            if (!packetFilter || vanished.isEmpty() || event.getUser() == null) {
                return;
            }
            UUID viewer = event.getUser().getUUID();
            if (viewer == null || seers.contains(viewer)) {
                return;
            }
            PacketTypeCommon type = event.getPacketType();
            if (type == PacketType.Play.Server.PLAYER_INFO_UPDATE) {
                filterInfo(event, viewer);
            } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
                Map<Integer, UUID> entities = vanishedEntities;
                if (entities.isEmpty()) {
                    return;
                }
                WrapperPlayServerSpawnEntity spawn = new WrapperPlayServerSpawnEntity(event);
                UUID owner = entities.get(spawn.getEntityId());
                if (owner != null && !owner.equals(viewer)) {
                    event.setCancelled(true);
                }
            } else if (type == PacketType.Play.Server.SPAWN_PLAYER) {
                // Old clients only (via ViaVersion the modern server uses SPAWN_ENTITY).
                Map<Integer, UUID> entities = vanishedEntities;
                if (entities.isEmpty()) {
                    return;
                }
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer spawn =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer(event);
                UUID owner = entities.get(spawn.getEntityId());
                if (owner != null && !owner.equals(viewer)) {
                    event.setCancelled(true);
                }
            }
        }

        private void filterInfo(PacketSendEvent event, UUID viewer) {
            WrapperPlayServerPlayerInfoUpdate info = new WrapperPlayServerPlayerInfoUpdate(event);
            List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> original = info.getEntries();
            if (original == null || original.isEmpty()) {
                return;
            }
            // Copy: the wrapper's list might not be modifiable.
            List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = new ArrayList<>(original);
            boolean changed = false;
            Iterator<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> it = entries.iterator();
            while (it.hasNext()) {
                UUID id = it.next().getProfileId();
                if (id != null && !id.equals(viewer) && vanished.contains(id)) {
                    it.remove();
                    changed = true;
                }
            }
            if (!changed) {
                return;
            }
            if (entries.isEmpty()) {
                event.setCancelled(true);
                return;
            }
            info.setEntries(entries);
            event.markForReEncode(true);
        }
    }
}
