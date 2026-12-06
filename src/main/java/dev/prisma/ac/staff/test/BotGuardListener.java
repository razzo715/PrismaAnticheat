package dev.prisma.ac.staff.test;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12.1: the safety net for the bot with a borrowed identity (see BotTest, {@code copyName: 3}).
 *
 * The bot can use the UUID, name and skin of a real player who is FAR AWAY, whom the client under test already
 * knows from the player list but has never seen nearby: to LiquidBounce's AntiBot it is a real player in every
 * respect (in the list, with real game mode and ping, no duplicate name). Two cases break it, and they are handled
 * here BEFORE the client notices:
 * <ul>
 *   <li>the real player comes nearby (walks, teleports): the server sends the SPAWN of their entity
 *       with the same UUID. The client would reject the second entity with that UUID and would not see the real
 *       player. The bot is removed just before the real SPAWN (see below);</li>
 *   <li>the real player quits (or goes into vanish): their list entry disappears. The bot is removed.</li>
 * </ul>
 * In both cases the test is cancelled (BotTest reads the reason on the next tick). Priority LOWEST: it runs
 * first. The real SPAWN is NOT stopped: a DESTROY of the bot is written immediately (a write made inside
 * the listener goes out before the packet in progress), then the SPAWN proceeds and all the other
 * listeners see it (entity replication, anti-ESP, other plugins).
 *
 * {@link InfoTracker} keeps the player list of EVERY client (the entries added and removed by the server, at the
 * end of the chain and only if the packet actually goes out): the client creates a player only if it already has
 * its entry, so an identity is borrowed only if the client under test really knows it (with plugins that
 * hide the list per world, often it does not).
 */
public final class BotGuardListener extends PacketListenerAbstract {

    /** For each client (UUID of the receiver): the UUIDs in its player list. */
    private static final Map<UUID, Set<UUID>> KNOWN = new ConcurrentHashMap<>();

    public BotGuardListener() {
        super(PacketListenerPriority.LOWEST);
    }

    /** true if the client of {@code receiver} has the entry of {@code player} in its player list. */
    public static boolean knows(UUID receiver, UUID player) {
        Set<UUID> set = receiver == null ? null : KNOWN.get(receiver);
        return set != null && set.contains(player);
    }

    /** When the player quits: their list is dropped. */
    public static void forget(UUID receiver) {
        if (receiver != null) {
            KNOWN.remove(receiver);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.SPAWN_ENTITY
                && event.getPacketType() != PacketType.Play.Server.PLAYER_INFO_REMOVE) {
            return;
        }
        UUID receiver = event.getUser() == null ? null : event.getUser().getUUID();
        if (receiver == null) {
            return;
        }
        AuraBot bot = AuraBot.of(receiver);
        if (bot == null || !bot.borrowed()) {
            return;
        }
        User user = event.getUser();
        if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity spawn = new WrapperPlayServerSpawnEntity(event);
            Optional<UUID> id = spawn.getUUID();
            if (!id.isPresent() || !id.get().equals(bot.uuid()) || spawn.getEntityId() == bot.entityId()) {
                return;
            }
            // the real player is about to appear: the bot's DESTROY goes out immediately, before this SPAWN
            user.sendPacketSilently(new WrapperPlayServerDestroyEntities(bot.entityId()));
            bot.conflict(dev.prisma.ac.gui.Lang.t("il giocatore di cui aveva l'identita' e' arrivato vicino", "the player whose identity it was using came close"));
            return;
        }
        List<UUID> removed = new WrapperPlayServerPlayerInfoRemove(event).getProfileIds();
        if (removed != null && removed.contains(bot.uuid())) {
            event.getTasksAfterSend().add(() -> {
                try {
                    user.sendPacketSilently(new WrapperPlayServerDestroyEntities(bot.entityId()));
                } catch (Throwable ignored) {
                    // already disconnected
                }
            });
            bot.conflict(dev.prisma.ac.gui.Lang.t("il giocatore di cui aveva l'identita' e' uscito", "the player whose identity it was using left"));
        }
    }

    /**
     * The player list of each client, at the end of the chain (MONITOR) and only for packets that actually go
     * out: if another listener stops an ADD_PLAYER, the client does not have that entry.
     */
    public static final class InfoTracker extends PacketListenerAbstract {

        public InfoTracker() {
            super(PacketListenerPriority.MONITOR);
        }

        @Override
        public void onPacketSend(PacketSendEvent event) {
            if (event.isCancelled() || event.getUser() == null || event.getUser().getUUID() == null) {
                return;
            }
            UUID receiver = event.getUser().getUUID();
            if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO_UPDATE) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate update =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate(event);
                if (update.getActions().contains(com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER)) {
                    Set<UUID> set = KNOWN.computeIfAbsent(receiver, k -> ConcurrentHashMap.newKeySet());
                    for (com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate.PlayerInfo info
                            : update.getEntries()) {
                        if (info.getProfileId() != null) {
                            set.add(info.getProfileId());
                        }
                    }
                }
            } else if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO_REMOVE) {
                List<UUID> gone = new WrapperPlayServerPlayerInfoRemove(event).getProfileIds();
                Set<UUID> set = KNOWN.get(receiver);
                if (set != null && gone != null) {
                    set.removeAll(gone);
                }
            }
        }
    }
}
