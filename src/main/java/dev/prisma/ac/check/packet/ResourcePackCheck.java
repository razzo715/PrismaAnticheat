package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CHECK - Resource pack: an answer to the server's resource pack that no real client sends.
 *
 * <h3>The vanilla rule</h3>
 * The client (read in 1.21.1, 1.21.11 and 26.3, the same code) answers a pack pushed by the server with
 * ACCEPTED (ServerPackManager.acceptPack, as soon as the pack is allowed), DOWNLOADED (onDownload, when the
 * file is there: from the network or from the cache, HttpUtil.downloadFile returns the cached file and it
 * is reported the same way) and SUCCESSFULLY_LOADED (ServerPackManager$1.onSuccess, after the resource
 * reload). A pack is reloaded only once its download is DONE, and DONE comes only from onDownload, which
 * sends DOWNLOADED. So every SUCCESSFULLY_LOADED comes after a DOWNLOADED of the same pack sent after its
 * last ACCEPTED. TCP does not reorder: no lag can produce the opposite. A "resource pack spoof" module
 * answers ACCEPTED and SUCCESSFULLY_LOADED (in the same instant) and downloads nothing.
 *
 * <h3>What is flagged</h3>
 * <ul>
 *   <li>A: SUCCESSFULLY_LOADED after an ACCEPTED of the same pack without a DOWNLOADED in between. Once per
 *   ACCEPTED. Deterministic.</li>
 *   <li>B: SUCCESSFULLY_LOADED (with DOWNLOADED) less than {@code minLoadMs} after the server sent the pack.
 *   The reload screen (LoadingOverlay) waits at least 1000 ms before the success, and the network can only
 *   add time to what the server measures from its own send. But when a reload is already running (F3+T,
 *   language or pack options, the cleanup after a disconnect with an automatic reconnect), the end of that
 *   reload reports the new pack as loaded (Minecraft.reloadResourcePacks keeps the new one as pendingReload,
 *   and the running one calls DownloadedPackSource.onReloadSuccess): an honest client can then answer a few
 *   ms after DOWNLOADED. The server cannot see that, so B is off by default ({@code minLoadMs: 0}).</li>
 * </ul>
 *
 * <h3>What does NOT count</h3>
 * Clients older than 1.21 (before 1.20.3 there is no DOWNLOADED; 1.20.3-1.20.6 were not read), Bedrock
 * (Geyser answers by itself), a final answer without an ACCEPTED before it (a proxy answering for the
 * client), the answers after a final one that is not a success (the next ACCEPTED starts over). Packets of
 * the configuration phase, before this player's data exists, wait in {@link Early} and are replayed in order.
 * Does not punish by default.
 */
public final class ResourcePackCheck extends Check {

    /** The answers, in the protocol's order (ServerboundResourcePackPacket.Action since 1.20.3). */
    public static final int SUCCESSFULLY_LOADED = 0;
    public static final int DECLINED = 1;
    public static final int FAILED_DOWNLOAD = 2;
    public static final int ACCEPTED = 3;
    public static final int DOWNLOADED = 4;
    public static final int INVALID_URL = 5;
    public static final int FAILED_RELOAD = 6;
    public static final int DISCARDED = 7;
    /** Not an answer: the server sent the pack (only in {@link Early}). */
    public static final int PUSH = -1;

    /** 1.21: the oldest client whose code was read. */
    public static final int MIN_PROTOCOL = 767;
    /** Packs followed per player: a client making up ids must not grow the map. */
    public static final int MAX_PACKS = 32;
    /** The id of an answer without one (before 1.20.3). */
    public static final UUID NO_ID = new UUID(0L, 0L);

    private static final class Pack {
        /** When the server sent the pack (after the real send), -1 = not seen. */
        long pushAt = -1L;
        /** The last ACCEPTED, -1 = none since the last final answer. */
        long acceptedAt = -1L;
        /** A DOWNLOADED after that ACCEPTED. */
        boolean downloaded;
        /** Already flagged for that ACCEPTED. */
        boolean flagged;
    }

    /** By pack id, oldest first. Guarded by this. */
    private final Map<UUID, Pack> packs = new LinkedHashMap<>();

    public ResourcePackCheck(PlayerData data) {
        super(data, "Packet", "resourcepack");
    }

    /** The answer for a name of the protocol's enum (PacketEvents' Result), -1 if unknown. */
    public static int action(String name) {
        if (name == null) {
            return -1;
        }
        return switch (name) {
            case "SUCCESSFULLY_LOADED" -> SUCCESSFULLY_LOADED;
            case "DECLINED" -> DECLINED;
            case "FAILED_DOWNLOAD" -> FAILED_DOWNLOAD;
            case "ACCEPTED" -> ACCEPTED;
            case "DOWNLOADED" -> DOWNLOADED;
            case "INVALID_URL" -> INVALID_URL;
            case "FAILED_RELOAD" -> FAILED_RELOAD;
            case "DISCARDED" -> DISCARDED;
            default -> -1;
        };
    }

    /** Netty thread: the server has just sent the pack {@code id} to this player. */
    public synchronized void onPush(UUID id, long now) {
        pack(id).pushAt = now;
    }

    /** Netty thread: the client's answer about the pack {@code id}. */
    public synchronized void onAnswer(UUID id, int action, long now) {
        Pack p = pack(id);
        switch (action) {
            case ACCEPTED -> {
                p.acceptedAt = now;
                p.downloaded = false;
                p.flagged = false;
            }
            case DOWNLOADED -> {
                if (p.acceptedAt >= 0L) {
                    p.downloaded = true;
                }
            }
            case SUCCESSFULLY_LOADED -> loaded(id, p, now);
            default -> {
                // a final answer that is not a success: the next ACCEPTED starts over
                p.acceptedAt = -1L;
                p.downloaded = false;
            }
        }
    }

    private void loaded(UUID id, Pack p, long now) {
        if (p.acceptedAt < 0L || p.flagged || !judged()) {
            return;
        }
        String pack = id.toString().substring(0, 8);
        if (!p.downloaded) {
            p.flagged = true;
            fail("A: " + Lang.t("SUCCESSFULLY_LOADED senza DOWNLOADED (pack ", "SUCCESSFULLY_LOADED without DOWNLOADED (pack ")
                    + pack + ", " + (now - p.acceptedAt) + Lang.t(" ms dopo ACCEPTED): un client vero carica il pack solo dopo averlo scaricato, anche dalla cache",
                    " ms after ACCEPTED): a real client loads the pack only after downloading it, from the cache too"));
            return;
        }
        long min = (long) setting("minLoadMs", 0.0);
        if (min <= 0L || p.pushAt < 0L || p.pushAt > p.acceptedAt) {
            return; // B off, the push not seen, or sent again while this answer was on its way
        }
        long since = now - p.pushAt;
        if (since < min) {
            p.flagged = true;
            fail("B: SUCCESSFULLY_LOADED " + since + Lang.t(" ms dopo l'invio del pack (pack ", " ms after the pack was sent (pack ")
                    + pack + Lang.t("; la schermata di caricamento dura almeno 1000 ms)", "; the loading screen lasts at least 1000 ms)"));
        }
    }

    /** Only clients whose code was read, never Bedrock, never before the version is known. */
    private boolean judged() {
        int protocol = data.getClientProtocol();
        return isEnabled() && protocol >= MIN_PROTOCOL && !data.isBedrockClient();
    }

    private Pack pack(UUID id) {
        UUID key = id == null ? NO_ID : id;
        Pack p = packs.get(key);
        if (p == null) {
            if (packs.size() >= MAX_PACKS) {
                Iterator<UUID> oldest = packs.keySet().iterator();
                oldest.next();
                oldest.remove(); // its next answers are not judged (no ACCEPTED left)
            }
            p = new Pack();
            packs.put(key, p);
        }
        return p;
    }

    /**
     * The packets of the configuration phase (the server.properties pack, Paper's packs sent there), which
     * come before the player's data exists. Held per player in order and replayed into the check at the
     * first play packet that concerns it. Bounded: {@link #MAX_EVENTS} per player (beyond it everything of
     * that player is dropped, so a DOWNLOADED is never lost while its ACCEPTED stays), {@link #MAX_PLAYERS}
     * players (beyond it new players are not held: their answers are simply not judged), {@link #MAX_AGE_MS}
     * (older entries are removed). Losing the beginning of a sequence only loses its ACCEPTED: no flag.
     */
    public static final class Early {

        public static final int MAX_EVENTS = 64;
        public static final int MAX_PLAYERS = 512;
        public static final long MAX_AGE_MS = 120_000L;

        private record Event(UUID pack, int action, long at) {
        }

        private static final class Held {
            final long since;
            final ArrayDeque<Event> events = new ArrayDeque<>();
            boolean lost;

            Held(long since) {
                this.since = since;
            }
        }

        private static final Map<UUID, Held> HELD = new ConcurrentHashMap<>();

        private Early() {
        }

        /** Netty thread: a push ({@link #PUSH}) or an answer for a player without data yet. */
        public static void hold(UUID player, UUID pack, int action, long now) {
            if (player == null) {
                return;
            }
            Held h = HELD.get(player);
            if (h == null) {
                if (HELD.size() >= MAX_PLAYERS) {
                    prune(now);
                    if (HELD.size() >= MAX_PLAYERS) {
                        return;
                    }
                }
                h = HELD.computeIfAbsent(player, k -> new Held(now));
            }
            synchronized (h) {
                if (h.lost) {
                    return;
                }
                if (h.events.size() >= MAX_EVENTS) {
                    h.events.clear();
                    h.lost = true;
                    return;
                }
                h.events.add(new Event(pack, action, now));
            }
        }

        /** Replays (and forgets) what was held for this player. */
        public static void replay(UUID player, ResourcePackCheck check) {
            if (player == null || HELD.isEmpty()) {
                return;
            }
            Held h = HELD.remove(player);
            if (h == null || check == null) {
                return;
            }
            synchronized (h) {
                if (h.lost) {
                    return;
                }
                for (Event e : h.events) {
                    if (e.action() == PUSH) {
                        check.onPush(e.pack(), e.at());
                    } else {
                        check.onAnswer(e.pack(), e.action(), e.at());
                    }
                }
            }
        }

        /** The connection is closed. */
        public static void forget(UUID player) {
            if (player != null) {
                HELD.remove(player);
            }
        }

        /** Players held right now (bench). */
        public static int size() {
            return HELD.size();
        }

        /** Empties everything (bench). */
        public static void clear() {
            HELD.clear();
        }

        static void prune(long now) {
            HELD.entrySet().removeIf(e -> now - e.getValue().since > MAX_AGE_MS);
        }
    }
}
