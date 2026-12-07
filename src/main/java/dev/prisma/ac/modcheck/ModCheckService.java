package dev.prisma.ac.modcheck;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUpdateSign;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenSignEditor;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v10: MODCHECK - the sign trap, built with PacketEvents (works on Spigot).
 *
 * A few seconds after joining, when the player has no screens open and no
 * containers open, in one go:
 * <ol>
 *   <li>a fake sign at the top of the world, above their head (nobody sees
 *       it: it lasts one frame);</li>
 *   <li>its data: three cheat keys and one vanilla key (see {@link SignProbe});</li>
 *   <li>the sign editor opens and closes again immediately: the client
 *       sends back the resolved text;</li>
 *   <li>the real block goes back in its place.</li>
 * </ol>
 * The response is intercepted and cancelled (the server does not see it).
 * With more keys, more signs are made, one at a time (0.12.1: nine
 * keys per sign, three per line; previously three).
 *
 * Outcomes: translated key = client found (flag, and optionally the
 * config command); raw key = translations blocked (a warning, only
 * once); no response after the attempts = mod that blocks signs,
 * lag or Bedrock client (debug only, or a warning if requested). Never
 * automatic kicks by default.
 *
 * <h3>0.12: why it "did not work"</h3>
 * <ul>
 *   <li><b>26.x clients skipped.</b> The check discarded every client above
 *       1.21.11 ("Mojang closed it in 26.1"). The bytecode of 26.1.2
 *       and 26.2 says otherwise: same editor, same response. Now every
 *       client from 1.20 up is probed, including those newer than
 *       PacketEvents.</li>
 *   <li><b>Probe that never started.</b> It started only if the mouse had
 *       moved in the 200 ms before a check run every 500 ms: anyone standing
 *       still (the typical "join and type /prisma info" test) stayed
 *       "in attesa" (waiting) forever. Now the check runs every 2 ticks, a
 *       pressed movement key also counts (client 1.21.2+: with a screen open
 *       the keys are released) and, if enabled, after
 *       {@code maxWaitSeconds} it probes anyway (never during the End
 *       credits).</li>
 *   <li><b>Confusing outcomes.</b> A sign that came back empty (the client did
 *       not apply the data: format, version, ViaVersion) ended up as
 *       "nessuna risposta, mod che blocca i cartelli" (no response, mod that
 *       blocks signs); the JSON sent back unchanged ended up as
 *       "traduzioni bloccate" (translations blocked) for everyone. Now they are
 *       separate outcomes, also written once to the console with the versions.</li>
 *   <li>Each response is matched to its sign by the marker (list
 *       {@link Sent}): those arriving after the timeout are evaluated
 *       (previously they were thrown away), each only once, a client is flagged
 *       once and the command runs once. {@code /prisma modcheck <player>} redoes
 *       the check immediately.</li>
 * </ul>
 *
 * Threads: tick() and the sending on the main thread, the response on the network thread.
 * Every state change of a player happens under the lock of its State.
 */
public final class ModCheckService implements Listener {

    private static final long RETRY_DELAY_MS = 30_000L;
    /** 0.12.1: keys per sign (previously 3: with 50 keys that was 17 signs at every join). */
    private static final int KEYS_PER_SIGN = SignProbe.MAX_KEYS;
    private static final long NEXT_BATCH_MS = 1_500L;
    /** How soon after the last mouse rotation a probe can be sent. */
    private static final long LOOK_WINDOW_MS = 200L;
    /** Late responses to one of our signs are cancelled for this long. */
    private static final long STALE_MS = 60_000L;
    /** Anyone who leaves within this time after the sending is written to the console. */
    private static final long QUIT_WINDOW_MS = 5_000L;
    /** 1.20: the first client with the front/back sign editor. */
    private static final int PROTOCOL_1_20 = 763;
    /** 1.21.5: in block data the sign text becomes NBT. */
    private static final int PROTOCOL_1_21_5 = 770;

    private final PrismaPlugin plugin;
    private final DataManager dataManager;
    private final SecureRandom random = new SecureRandom();
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    /** Console diagnostics: once per type and per server start. */
    private final AtomicBoolean loggedEmpty = new AtomicBoolean();
    private final AtomicBoolean loggedFormat = new AtomicBoolean();
    private final AtomicBoolean loggedTimeout = new AtomicBoolean();

    private volatile List<SignProbe.Key> keys = Collections.emptyList();
    private volatile String command = "";
    /**
     * 0.12.1: for the automatic action (kick/ban): client found -> distinct players and when, in the last hour.
     * The same mod on too many distinct players almost always means a server resource pack that translates its
     * key: the automatic action for that mod stops.
     */
    private final ActionGuard guard = new ActionGuard();
    private final Map<String, Long> suspendedNoticeAt = new ConcurrentHashMap<>();

    /**
     * 0.12.1: the safety catch of the automatic action (pure logic). For each mod, the distinct players found in
     * the last hour: beyond {@code max} the action for that mod stops.
     */
    public static final class ActionGuard {
        private final Map<String, Map<UUID, Long>> found = new ConcurrentHashMap<>();

        /** Counts the player; how many distinct players have this mod in the last hour (them included). */
        public int note(String client, UUID player, long now) {
            Map<UUID, Long> seen = found.computeIfAbsent(client, k -> new ConcurrentHashMap<>());
            seen.values().removeIf(at -> now - at > 3_600_000L);
            seen.put(player, now);
            return seen.size();
        }

        /** true if the automatic action can run for this mod ({@code max} 0 = no safety catch). */
        public boolean allows(String client, UUID player, long now, int max) {
            return max <= 0 || note(client, player, now) <= max;
        }
    }
    /** Sign id in the server's format (main thread only). */
    private int signState = -1;

    /**
     * 0.12: a probe that was sent. The latest ones are kept: the response is
     * matched to the right one by the marker (even late, even after a
     * /prisma modcheck with a probe still in flight) and is judged only
     * once.
     */
    private static final class Sent {
        final SignProbe probe;
        final Vector3i pos;
        final long until;
        final int batch;
        boolean evaluated;

        Sent(SignProbe probe, Vector3i pos, long until, int batch) {
            this.probe = probe;
            this.pos = pos;
            this.until = until;
            this.batch = batch;
        }
    }

    /** State of a player's check (fields guarded by the object's lock). */
    private static final class State {
        final long joinedAt;
        int batch;
        int attempts;
        int empties;
        long nextAt;
        boolean finished;
        /** 0.12: /prisma modcheck, probe immediately without waiting */
        boolean force;
        SignProbe probe;
        Vector3i probePos;
        long sentAt;
        /** 0.12: the latest probes sent, most recent first */
        final java.util.ArrayDeque<Sent> sent = new java.util.ArrayDeque<>(4);
        /** 0.12: clients already flagged (only once, even across different signs) */
        final java.util.Set<String> reported = new java.util.HashSet<>();
        boolean commandRan;
        /** 0.12: End credits on screen: no signs */
        volatile boolean credits;
        String found;
        /** 0.12.1: protections found ("notice:" keys, e.g. OpSec): they are not cheats */
        String protection;
        boolean blocked;
        boolean blockedNotified;
        /** 0.12: response without the probe's marker (AutoSign) */
        boolean incoherent;
        boolean incoherentNotified;
        String clientName = "?";
        volatile String summary = dev.prisma.ac.gui.Lang.t("in attesa", "waiting");

        State(long now) {
            this.joinedAt = now;
        }
    }

    public ModCheckService(PrismaPlugin plugin, DataManager dataManager) {
        this.plugin = plugin;
        this.dataManager = dataManager;
        // 0.12: the End credits. The sign would replace the
        // screen and CloseWindow would close it without the respawn
        // request: the player would stay stuck until rejoining.
        try {
            PacketEvents.getAPI().getEventManager().registerListener(new CreditsWatch());
        } catch (Throwable noPacketEvents) {
            // bench, or PacketEvents not ready yet
        }
    }

    /** Network thread: WIN_GAME (credits) turns it on, RESPAWN and JOIN_GAME turn it off. */
    private final class CreditsWatch extends com.github.retrooper.packetevents.event.PacketListenerAbstract {
        CreditsWatch() {
            super(com.github.retrooper.packetevents.event.PacketListenerPriority.MONITOR);
        }

        @Override
        public void onPacketSend(com.github.retrooper.packetevents.event.PacketSendEvent event) {
            if (event.getUser() == null || event.getUser().getUUID() == null) {
                return;
            }
            com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon type = event.getPacketType();
            if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.CHANGE_GAME_STATE) {
                com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState w =
                        new com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState(event);
                if (w.getReason() == com.github.retrooper.packetevents.wrapper.play.server
                        .WrapperPlayServerChangeGameState.Reason.WIN_GAME && w.getValue() > 0.5f) {
                    setCredits(event.getUser().getUUID(), true);
                }
            } else if (type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.RESPAWN
                    || type == com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server.JOIN_GAME) {
                setCredits(event.getUser().getUUID(), false);
            }
        }
    }

    private void setCredits(UUID uuid, boolean on) {
        State s = states.get(uuid);
        if (s != null) {
            s.credits = on;
        }
    }

    public void load(FileConfiguration config) {
        List<SignProbe.Key> parsed = new ArrayList<>();
        for (String line : config.getStringList("checks.modcheck.keys")) {
            SignProbe.Key key = SignProbe.Key.parse(line);
            if (key != null) {
                parsed.add(key);
            }
        }
        this.keys = parsed;
        this.command = config.getString("checks.modcheck.command", "");
    }

    /** For hot reload: anyone already online is checked as if they had just joined. */
    public void trackOnline() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            states.putIfAbsent(p.getUniqueId(), new State(now));
        }
    }

    /**
     * 0.12: redoes a player's check immediately (no join delay,
     * no waiting for the mouse). For people testing the plugin.
     */
    public void recheck(UUID uuid) {
        State s = new State(System.currentTimeMillis());
        s.force = true;
        s.summary = dev.prisma.ac.gui.Lang.t("in attesa: ricontrollo richiesto", "waiting: recheck requested");
        State old = states.get(uuid);
        if (old != null) {
            synchronized (old) {
                // the probes still in flight: their response must be recognized
                // (and cancelled), not mistaken for an AutoSign
                s.sent.addAll(old.sent);
                s.credits = old.credits;
            }
        }
        states.put(uuid, s);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        states.put(event.getPlayer().getUniqueId(), new State(System.currentTimeMillis()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        State s = states.remove(event.getPlayer().getUniqueId());
        if (s == null) {
            return;
        }
        synchronized (s) {
            // Left with the sign just sent: if this happens often the
            // client cannot digest the probe (version or ViaVersion). It is
            // written to the console; previously no trace was left anywhere.
            if (s.probe != null && System.currentTimeMillis() - s.sentAt < QUIT_WINDOW_MS) {
                plugin.getLogger().warning("[modcheck] " + event.getPlayer().getName()
                        + dev.prisma.ac.gui.Lang.t(" e' uscito subito dopo il cartello di controllo (client ", " left right after the check sign (client ") + s.clientName
                        + ", server " + serverVersionName() + dev.prisma.ac.gui.Lang.t("). Se capita spesso, spegni ", "). If this happens often, turn off ")
                        + dev.prisma.ac.gui.Lang.t("checks.modcheck e segnalalo.", "checks.modcheck and report it."));
            }
        }
    }

    /** Readable state for /prisma info. */
    public String describe(UUID uuid) {
        State s = states.get(uuid);
        return s == null ? "-" : s.summary;
    }

    /**
     * 0.12.1: the outcome for cross-checking with brand and channels: null until the check has finished (or if
     * the player is not tracked).
     */
    public dev.prisma.ac.client.SpoofRules.ModcheckView outcome(UUID uuid) {
        State s = states.get(uuid);
        if (s == null) {
            return null;
        }
        synchronized (s) {
            if (!s.finished) {
                return null;
            }
            String found = s.found == null ? null : s.found.replace(dev.prisma.ac.gui.Lang.t("client trovato: ", "client found: "), "");
            return new dev.prisma.ac.client.SpoofRules.ModcheckView(found, s.protection, s.blocked, s.incoherent);
        }
    }

    /** Main thread, every 2 ticks. */
    public void tick() {
        List<SignProbe.Key> all = keys;
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            State s = states.get(player.getUniqueId());
            if (s == null) {
                continue;
            }
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            synchronized (s) {
                if (s.finished) {
                    continue;
                }
                ModCheck check = data.getModCheck();
                if (!check.enabled()) {
                    s.summary = dev.prisma.ac.gui.Lang.t("spento (check disattivato o giocatore esente)", "off (check disabled or player exempt)");
                    continue;
                }
                if (all.isEmpty()) {
                    s.summary = dev.prisma.ac.gui.Lang.t("spento (nessuna chiave in checks.modcheck.keys)", "off (no keys in checks.modcheck.keys)");
                    continue;
                }
                if (s.credits && s.probe == null) {
                    s.summary = dev.prisma.ac.gui.Lang.t("in attesa: titoli di coda dell'End", "waiting: End credits");
                    continue;
                }
                if (s.probe != null) {
                    long timeout = (long) (check.value("timeoutSeconds", 4.0) * 1000.0)
                            + 2L * Math.max(0, data.getTransactionPing());
                    if (now - s.sentAt > timeout) {
                        s.probe = null;
                        noAnswer(s, data, check, now, false);
                    }
                    continue;
                }
                long readyAt = Math.max(s.joinedAt + (long) (check.value("delaySeconds", 8.0) * 1000.0), s.nextAt);
                if (!s.force && now < readyAt) {
                    continue;
                }
                // silent mode: no interaction with the client
                if (check.value("challenge", 1.0) < 0.5) {
                    s.summary = dev.prisma.ac.gui.Lang.t("spento (modalita' silenziosa: silent: true)", "off (silent mode: silent: true)");
                    continue;
                }
                if (player.hasPermission("prisma.bypass") || player.getUniqueId().getMostSignificantBits() == 0L) {
                    // staff, or Bedrock client via Floodgate (it has no Java editor)
                    finish(s, dev.prisma.ac.gui.Lang.t("saltato (bypass o Bedrock)", "skipped (bypass or Bedrock)"));
                    continue;
                }
                User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
                if (user == null) {
                    s.summary = dev.prisma.ac.gui.Lang.t("in attesa: connessione non ancora pronta", "waiting: connection not ready yet");
                    continue;
                }
                int protocol = clientProtocol(data, user);
                s.clientName = clientName(protocol);
                if (protocol > 0 && protocol < PROTOCOL_1_20) {
                    // before 1.20 the editor does not open on server signs
                    finish(s, dev.prisma.ac.gui.Lang.t("saltato (client ", "skipped (client ") + s.clientName + dev.prisma.ac.gui.Lang.t(", serve la 1.20 o successivo)", ", needs 1.20 or later)"));
                    continue;
                }
                // No server container: the editor would close it only
                // on the client and the server would think it is still open.
                if (player.isDead() || !noContainer(player)) {
                    s.summary = dev.prisma.ac.gui.Lang.t("in attesa: ", "waiting: ") + (player.isDead() ? dev.prisma.ac.gui.Lang.t("morto", "dead") : dev.prisma.ac.gui.Lang.t("contenitore aperto", "container open"));
                    continue;
                }
                // No screen open on the client: the mouse moved
                // recently (with chat, inventory or menus no rotations arrive)
                // or a movement key is pressed (with a screen open
                // the client releases them). With maxWaitSeconds > 0, after that
                // time it probes anyway: the screen open on the client is closed
                // (chat, pause, an UNSAVED book). Default 0.
                long maxWait = (long) (check.value("maxWaitSeconds", 0.0) * 1000.0);
                boolean active = data.sinceLastLook() <= LOOK_WINDOW_MS || movementKeysDown(data);
                boolean overdue = maxWait > 0L && now - readyAt > maxWait;
                if (!active && !overdue && !s.force) {
                    s.summary = dev.prisma.ac.gui.Lang.t("in attesa: mouse e tasti fermi (schermata aperta o AFK)", "waiting: mouse and keys idle (screen open or AFK)");
                    continue;
                }
                int from = s.batch * KEYS_PER_SIGN;
                if (from >= all.size()) {
                    finish(s, conclusion(s));
                    continue;
                }
                List<SignProbe.Key> part = all.subList(from, Math.min(all.size(), from + KEYS_PER_SIGN));
                s.force = false;
                send(player, user, s, new SignProbe(new ArrayList<>(part), token(), nonce()), now);
            }
        }
    }

    /**
     * The client version: the real one read by the plugin (with ViaVersion
     * it can differ from the server's), otherwise PacketEvents' one. Protocol
     * numbers, not constants: a client newer than PacketEvents
     * (HIGHER_THAN_SUPPORTED_VERSIONS) stays probeable, and an older
     * PacketEvents does not break the check with NoSuchFieldError.
     */
    private static int clientProtocol(PlayerData data, User user) {
        int protocol = data.getClientProtocol();
        if (protocol > 0) {
            return protocol;
        }
        ClientVersion cv = user.getClientVersion();
        return cv == null ? -1 : cv.getProtocolVersion();
    }

    private static String clientName(int protocol) {
        if (protocol <= 0) {
            return "?";
        }
        try {
            ClientVersion cv = ClientVersion.getById(protocol);
            if (cv != null && cv != ClientVersion.UNKNOWN) {
                // newer than the latest version known to PacketEvents: "26.1+"
                return cv.getReleaseName() + (protocol > cv.getProtocolVersion() ? "+" : "");
            }
        } catch (Throwable ignored) {
            // version unknown to this PacketEvents
        }
        return dev.prisma.ac.gui.Lang.t("protocollo ", "protocol ") + protocol;
    }

    private static String serverVersionName() {
        try {
            return PacketEvents.getAPI().getServerManager().getVersion().getReleaseName();
        } catch (Throwable error) {
            return "?";
        }
    }

    /** Client 1.21.2+: a pressed movement key = no screen open. */
    private static boolean movementKeysDown(PlayerData data) {
        MovementContext c = data.getContext();
        return c.inputKnown && (c.inputForward != 0f || c.inputSideways != 0f || c.inputJump);
    }

    private static boolean noContainer(Player player) {
        try {
            InventoryType top = player.getOpenInventory().getTopInventory().getType();
            return top == InventoryType.CRAFTING || top == InventoryType.CREATIVE;
        } catch (Throwable error) {
            return false;
        }
    }

    private static final String ALPHABET = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private String token() {
        StringBuilder sb = new StringBuilder(SignProbe.TOKEN_PREFIX);
        for (int i = 0; i < 8; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** 0.12: the marker at the end of each line (see SignProbe.Result.incoherent). */
    private String nonce() {
        StringBuilder sb = new StringBuilder("~");
        for (int i = 0; i < 6; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** Main thread, under the lock of s. */
    private void send(Player player, User user, State s, SignProbe probe, long now) {
        World world = player.getWorld();
        Location feet = player.getLocation();
        // At the top of the world, above the head; if there is a block there (sign,
        // banner...) it goes down until it finds air: the restore sends back
        // the block state but not its data, so a real sign would be left
        // with the probe's text.
        int y = world.getMaxHeight() - 1;
        for (int i = 0; i < 16 && y - 1 > feet.getBlockY() + 4; i++) {
            if (world.getBlockAt(feet.getBlockX(), y, feet.getBlockZ()).getType().isAir()) {
                break;
            }
            y--;
        }
        Location at = new Location(world, feet.getBlockX(), y, feet.getBlockZ());
        BlockData real = at.getBlock().getBlockData();
        Vector3i pos = new Vector3i(at.getBlockX(), at.getBlockY(), at.getBlockZ());

        ServerVersion server = PacketEvents.getAPI().getServerManager().getVersion();
        // The format is the server's: if the client differs,
        // ViaVersion converts it (the probes go through its encoder).
        boolean nbtText = server.getProtocolVersion() >= PROTOCOL_1_21_5;

        s.probe = probe;
        s.probePos = pos;
        s.sentAt = now;
        s.sent.addFirst(new Sent(probe, pos, now + STALE_MS, s.batch));
        while (s.sent.size() > 4) {
            s.sent.removeLast();
        }
        s.summary = dev.prisma.ac.gui.Lang.t("controllo in corso", "check in progress");
        try {
            if (signState < 0) {
                signState = WrappedBlockState.getDefaultState(server.toClientVersion(), StateTypes.OAK_SIGN).getGlobalId();
            }
            // The fake packets are sent "silently" (the anti-xray does not see them);
            // the restore goes through Bukkit, hence also through the anti-xray filter.
            // Same thread, same channel: they arrive in this order.
            user.sendPacketSilently(new WrapperPlayServerBlockChange(pos, signState));
            user.sendPacketSilently(new WrapperPlayServerBlockEntityData(pos, BlockEntityTypes.SIGN, probe.nbt(nbtText)));
            user.sendPacketSilently(new WrapperPlayServerOpenSignEditor(pos, true));
            user.sendPacketSilently(new WrapperPlayServerCloseWindow(0));
        } catch (Throwable error) {
            // Never leave the player with the fake sign or the check loop
            // stalled: close it here and write why.
            finish(s, dev.prisma.ac.gui.Lang.t("errore nell'invio del cartello (vedi console)", "error sending the sign (see console)"));
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[modcheck] invio del cartello a ", "[modcheck] sending the sign to ") + player.getName()
                    + dev.prisma.ac.gui.Lang.t(" fallito: ", " failed: ") + error);
        } finally {
            player.sendBlockChange(at, real);
        }
    }

    /** Under the lock of s. */
    private void noAnswer(State s, PlayerData data, ModCheck check, long now, boolean empty) {
        s.attempts++;
        if (empty) {
            s.empties++;
        }
        if (s.attempts > (int) check.value("retries", 1.0)) {
            String what = s.empties > 0 ? dev.prisma.ac.gui.Lang.t("cartello vuoto", "empty sign") : dev.prisma.ac.gui.Lang.t("nessuna risposta", "no response");
            finish(s, s.found != null || s.blocked ? conclusion(s) : what);
            String info = s.empties > 0
                    ? dev.prisma.ac.gui.Lang.t("il client ha aperto il cartello ma senza testo: non ha applicato i dati del cartello ", "the client opened the sign but without text: it did not apply the sign data ")
                    + dev.prisma.ac.gui.Lang.t("(formato, versione o ViaVersion), oppure una mod svuota i cartelli", "(format, version or ViaVersion), or a mod empties signs")
                    : dev.prisma.ac.gui.Lang.t("nessuna risposta al controllo del client (mod che blocca i cartelli, lag o client Bedrock)", "no response to the client check (mod blocking signs, lag or Bedrock client)");
            if (check.value("alertNoResponse", 0.0) >= 0.5) {
                plugin.sendNotice(data, "Client modcheck", info);
            } else {
                data.debug("&7modcheck: " + info);
            }
            logOnce(s.empties > 0 ? loggedEmpty : loggedTimeout, data, s, info);
        } else {
            s.nextAt = now + RETRY_DELAY_MS;
            s.summary = dev.prisma.ac.gui.Lang.t("in attesa: nuovo tentativo tra ", "waiting: retrying in ") + (RETRY_DELAY_MS / 1000L) + " s ("
                    + (empty ? dev.prisma.ac.gui.Lang.t("cartello tornato vuoto", "sign came back empty") : dev.prisma.ac.gui.Lang.t("nessuna risposta", "no response")) + ")";
        }
    }

    /** The first time per start: the full diagnostics in the console. */
    private void logOnce(AtomicBoolean flag, PlayerData data, State s, String info) {
        if (flag.compareAndSet(false, true)) {
            plugin.getLogger().info("[modcheck] " + data.getName() + ": " + info + " | client " + s.clientName
                    + ", server " + serverVersionName() + dev.prisma.ac.gui.Lang.t(". (Scritto solo la prima volta; il dettaglio ", ". (Written only the first time; the detail ")
                    + dev.prisma.ac.gui.Lang.t("per giocatore e' in /prisma info.)", "per player is in /prisma info.)"));
        }
    }

    private static String conclusion(State s) {
        String main = s.found != null ? s.found
                : s.protection != null ? dev.prisma.ac.gui.Lang.t("protezione trovata: ", "protection found: ") + s.protection + dev.prisma.ac.gui.Lang.t(" (non e' un cheat)", " (not a cheat)")
                : s.blocked ? dev.prisma.ac.gui.Lang.t("traduzioni bloccate", "translations blocked")
                : s.incoherent ? dev.prisma.ac.gui.Lang.t("risposta riciclata (AutoSign?)", "recycled response (AutoSign?)") : dev.prisma.ac.gui.Lang.t("pulito (nessuna mod che si tradisce)", "clean (no mod gave itself away)");
        return s.found != null && s.protection != null ? main + dev.prisma.ac.gui.Lang.t("; protezione: ", "; protection: ") + s.protection : main;
    }

    private static void finish(State s, String summary) {
        s.finished = true;
        s.force = false;
        s.probe = null;
        s.summary = summary;
    }

    /**
     * Network thread: the client's response. true if it was ours (and then the
     * packet must be cancelled).
     */
    public boolean onUpdateSign(PacketReceiveEvent event, PlayerData data) {
        State s = states.get(data.getUuid());
        if (s == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        ModCheck check = data.getModCheck();
        WrapperPlayClientUpdateSign w;
        try {
            w = new WrapperPlayClientUpdateSign(event);
        } catch (Throwable tooLong) {
            // 0.12: a line over 384 characters cannot be read, and without
            // cancelling it the server would kick the player. With one
            // of our probes around it is our response: the vanilla fallback
            // is 22 characters, so it is a mod's (long) translation.
            String names;
            List<String> clients;
            synchronized (s) {
                Sent last = s.sent.peekFirst();
                if (last == null || now > last.until || last.evaluated) {
                    return last != null && now <= last.until;
                }
                last.evaluated = true;
                names = dev.prisma.ac.gui.Lang.t("uno fra ", "one of ") + last.probe.clientNames() + dev.prisma.ac.gui.Lang.t(" (riga del cartello oltre 384 caratteri)", " (sign line over 384 characters)");
                clients = splitNames(last.probe.clientNames());
                s.reported.add(names);
                s.found = s.found == null ? dev.prisma.ac.gui.Lang.t("client trovato: ", "client found: ") + names : s.found + ", " + names;
                if (s.probe == last.probe) {
                    s.batch++;
                    s.attempts = 0;
                    s.nextAt = now + NEXT_BATCH_MS;
                    if (s.batch * KEYS_PER_SIGN >= keys.size()) {
                        finish(s, conclusion(s));
                    } else {
                        s.summary = dev.prisma.ac.gui.Lang.t("controllo in corso", "check in progress");
                        s.probe = null;
                    }
                } else if (s.finished) {
                    s.summary = conclusion(s);
                }
            }
            report(s, data, check, dev.prisma.ac.gui.Lang.t("client trovato: ", "client found: ") + names, clients);
            return true;
        }
        Vector3i at = w.getBlockPosition();
        String[] lines = w.getTextLines();
        String report = null;
        List<String> reportClients = new ArrayList<>();
        String notice = null;
        boolean notifyBlocked = false;
        boolean notifyIncoherent = false;
        synchronized (s) {
            // The probe for this response: the most recent one at that position
            // whose marker matches. None with the right marker =
            // recycled text, judged against the most recent one.
            Sent chosen = null;
            SignProbe.Result r = null;
            Sent newest = null;
            for (Sent x : s.sent) {
                if (!x.pos.equals(at) || now > x.until) {
                    continue;
                }
                if (newest == null) {
                    newest = x;
                }
                SignProbe.Result rr = x.probe.evaluate(lines);
                if (!rr.incoherent) {
                    chosen = x;
                    r = rr;
                    break;
                }
            }
            if (newest == null) {
                return false; // not one of our signs
            }
            if (chosen == null) {
                chosen = newest;
                r = newest.probe.evaluate(lines);
            }
            if (chosen.evaluated) {
                return true; // already judged: just cancel it
            }
            chosen.evaluated = true;
            boolean current = s.probe != null && chosen.probe == s.probe;
            if (!current && (r.empty || r.formatError)) {
                return true; // late and with nothing to say
            }
            if (current && r.empty) {
                // the sign did not load: retry, but it is a separate outcome
                s.probe = null;
                noAnswer(s, data, check, now, true);
                return true;
            }
            if (current && r.formatError) {
                finish(s, dev.prisma.ac.gui.Lang.t("formato del cartello non adatto al client (vedi console)", "sign format not suited to the client (see console)"));
                logOnce(loggedFormat, data, s, dev.prisma.ac.gui.Lang.t("il client ha rimandato il testo del cartello come JSON grezzo: ", "the client sent the sign text back as raw JSON: ")
                        + dev.prisma.ac.gui.Lang.t("formato sbagliato per la sua versione (manca la conversione di ViaVersion?)", "wrong format for its version (missing ViaVersion conversion?)"));
                return true;
            }
            if (r.incoherent) {
                s.incoherent = true;
                notifyIncoherent = !s.incoherentNotified;
                s.incoherentNotified = true;
            } else if (!r.detected.isEmpty()) {
                List<String> fresh = new ArrayList<>();
                for (String d : r.detected) {
                    if (s.reported.add(d)) {
                        fresh.add(d);
                    }
                }
                if (!fresh.isEmpty()) {
                    String names = String.join(", ", fresh);
                    s.found = s.found == null ? dev.prisma.ac.gui.Lang.t("client trovato: ", "client found: ") + names : s.found + ", " + names;
                    report = dev.prisma.ac.gui.Lang.t("client trovato", "client found") + (current ? "" : dev.prisma.ac.gui.Lang.t(" (risposta in ritardo)", " (late response)")) + ": " + names;
                    for (String d : fresh) {
                        int cut = d.indexOf(" (");
                        reportClients.add(cut > 0 ? d.substring(0, cut) : d);
                    }
                }
            } else if (r.blocked) {
                s.blocked = true;
                notifyBlocked = !s.blockedNotified;
                s.blockedNotified = true;
            }
            if (!r.incoherent && !r.notices.isEmpty()) {
                // 0.12.1: a protection (OpSec): a warning, never a violation
                List<String> fresh = new ArrayList<>();
                for (String d : r.notices) {
                    if (s.reported.add(d)) {
                        fresh.add(d);
                    }
                }
                if (!fresh.isEmpty()) {
                    String names = String.join(", ", fresh);
                    s.protection = s.protection == null ? names : s.protection + ", " + names;
                    notice = dev.prisma.ac.gui.Lang.t("protezione trovata: ", "protection found: ") + names + dev.prisma.ac.gui.Lang.t(" (nasconde le mod: non e' un cheat, non e' una prova)", " (hides mods: not a cheat, not proof)");
                }
            }
            if (current || (!s.finished && s.probe == null && chosen.batch == s.batch)) {
                // the response counts for the current sign (or for the
                // expired one waiting for the retry): move on. First
                // advance, then free the probe: tick() must not resend it.
                s.batch++;
                s.attempts = 0;
                s.nextAt = now + NEXT_BATCH_MS;
                if (s.batch * KEYS_PER_SIGN >= keys.size()) {
                    finish(s, conclusion(s));
                } else {
                    s.summary = dev.prisma.ac.gui.Lang.t("controllo in corso", "check in progress");
                    s.probe = null;
                }
            } else if (s.finished) {
                // arrived after the attempts: worth more than "nessuna risposta" (no response)
                s.summary = conclusion(s);
            }
        }
        if (notice != null) {
            if (check.value("alertProtection", 1.0) >= 0.5) {
                plugin.sendNotice(data, "Client modcheck", notice);
            } else {
                data.debug("&7modcheck: " + notice);
            }
        }
        if (report != null) {
            report(s, data, check, report, reportClients);
        } else if (notifyIncoherent) {
            String info = dev.prisma.ac.gui.Lang.t("risposta al cartello riciclata: AutoSign o pacchetto inventato ", "recycled sign response: AutoSign or forged packet ")
                    + dev.prisma.ac.gui.Lang.t("(client modificato, ma non dice quale: non e' una prova)", "(modified client, but it does not say which: not proof)");
            if (check.value("alertProtection", 1.0) >= 0.5) {
                plugin.sendNotice(data, "Client modcheck", info);
            } else {
                data.debug("&7modcheck: " + info);
            }
        } else if (notifyBlocked) {
            String info = dev.prisma.ac.gui.Lang.t("traduzioni bloccate: mod anti-rilevamento o protezione di un cheat (non e' una prova)", "translations blocked: anti-detection mod or a cheat's protection (not proof)");
            if (check.value("alertProtection", 1.0) >= 0.5) {
                plugin.sendNotice(data, "Client modcheck", info);
            } else {
                data.debug("&7modcheck: " + info);
            }
        } else if (notice == null) {
            data.debug(dev.prisma.ac.gui.Lang.t("&7modcheck: cartello pulito", "&7modcheck: clean sign"));
        }
        return true;
    }

    /** The flag and (only once per player) the config command and the automatic action. */
    private void report(State s, PlayerData data, ModCheck check, String info, List<String> clients) {
        check.report(info);
        boolean run;
        synchronized (s) {
            run = !s.commandRan;
            s.commandRan = true;
        }
        if (run) {
            runCommand(data);
            runAction(data, check, clients);
        }
    }

    private static List<String> splitNames(String joined) {
        List<String> out = new ArrayList<>();
        for (String part : joined.split(", ")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    /**
     * 0.12.1: the automatic action when the sign finds a cheat client ({@code action}: 0 warning only,
     * 1 kick, 2 ban with reason {@code punishReason}, default "client"). Only for a FOUND client: never for
     * protections, blocked translations, AutoSign or no response. Respects the punishments dry run, the
     * banwave and prisma.bypass / prisma.immune.
     *
     * The safety catch: if the same mod shows up on more than {@code actionMaxPerHour} distinct players in an
     * hour, the action for that mod stops (it is almost always a server resource pack that translates its key:
     * everyone would be banned) and the staff is notified. The flags remain.
     */
    private void runAction(PlayerData data, ModCheck check, List<String> clients) {
        int action = (int) Math.round(check.value("action", 0.0));
        if (action <= 0 || clients.isEmpty() || !plugin.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        int max = (int) Math.round(check.value("actionMaxPerHour", 3.0));
        for (String client : clients) {
            if (!guard.allows(client, data.getUuid(), now, max)) {
                Long last = suspendedNoticeAt.get(client);
                if (last == null || now - last > 3_600_000L) {
                    suspendedNoticeAt.put(client, now);
                    plugin.sendNotice(data, "Client modcheck", dev.prisma.ac.gui.Lang.t("azione automatica SOSPESA per ", "automatic action SUSPENDED for ") + client + dev.prisma.ac.gui.Lang.t(": trovato su ", ": found on ")
                            + dev.prisma.ac.gui.Lang.t("piu' di ", "more than ") + max + dev.prisma.ac.gui.Lang.t(" giocatori diversi in un'ora. Quasi sempre e' un resource pack che ", " different players in an hour. It is almost always a resource pack that ")
                            + dev.prisma.ac.gui.Lang.t("traduce la sua chiave: controlla e togli la chiave da checks.modcheck.keys", "translates its key: check it and remove the key from checks.modcheck.keys"));
                }
                return;
            }
        }
        String what = String.join(", ", clients);
        String reasonId = plugin.getConfig().getString("checks.modcheck.punishReason", "client");
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = Bukkit.getPlayer(data.getUuid());
            if (player == null || player.hasPermission("prisma.bypass") || plugin.getStaff() == null) {
                return;
            }
            dev.prisma.ac.staff.StaffPunishments punish = plugin.getStaff().getPunishments();
            String label = action == 1 ? "kick" : "ban";
            String line = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern(
                    "yyyy-MM-dd HH:mm:ss")) + " | " + player.getName() + " | Client modcheck | " + what + " | " + label
                    + (plugin.getPunishments().isDryRun() ? dev.prisma.ac.gui.Lang.t(" | PROVA A VUOTO", " | DRY RUN") : dev.prisma.ac.gui.Lang.t(" | ESEGUITA", " | EXECUTED"));
            plugin.getPunishments().log(line);
            if (plugin.getPunishments().isDryRun()) {
                plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[prova a vuoto] modcheck: avrei applicato ", "[dry run] modcheck: would have applied ") + label + dev.prisma.ac.gui.Lang.t(" a ", " to ") + player.getName()
                        + " (" + what + ")");
                return;
            }
            String error;
            if (action == 1) {
                error = punish.kick(player.getName(), dev.prisma.ac.gui.Lang.t("Client non consentito: ", "Client not allowed: ") + what, "PrismaAC", "modcheck");
            } else {
                dev.prisma.ac.staff.PunishReason reason = punish.getReason(reasonId);
                dev.prisma.ac.staff.Banwave wave = plugin.getStaff().getBanwave();
                if (reason != null && wave.isEnabled() && reason.getType() == dev.prisma.ac.staff.PunishReason.Type.BAN) {
                    wave.offerReason(player.getUniqueId(), player.getName(), reason, "modcheck, " + what);
                    return;
                }
                error = reason != null ? punish.apply(player.getName(), reason, "PrismaAC")
                        // reason "client" missing (punishments.yml of an older build): 30 days
                        : punish.ban(player.getName(), dev.prisma.ac.gui.Lang.t("Client di cheat: ", "Cheat client: ") + what, 30L * 24 * 3_600_000L, "PrismaAC",
                        "client");
            }
            if (error != null) {
                plugin.getLogger().warning("[modcheck] " + label + dev.prisma.ac.gui.Lang.t(" di ", " of ") + player.getName() + dev.prisma.ac.gui.Lang.t(" non applicato: ", " not applied: ") + error);
            }
        });
    }

    private void runCommand(PlayerData data) {
        String cmd = command;
        if (cmd == null || cmd.trim().isEmpty() || !plugin.isEnabled()) {
            return;
        }
        // 0.12.1 (security): a name like "@a" does not go into a console command
        String line = dev.prisma.ac.util.ConsoleCommands.withPlayer(cmd, data.getName(), plugin.getLogger(), "modcheck");
        if (line == null) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), line));
    }
}
